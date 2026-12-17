package com.example

import android.content.Context
import android.os.Trace
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.example.data.firebase.CloudSyncRepository
import com.example.data.indexers.IndexerAggregatorRepository
import com.example.data.local.LegacyDataMigrator
import com.example.data.local.LocalPrefsStore
import com.example.data.local.VaultLocalRepository
import com.example.data.local.db.BookmarkEntity
import com.example.data.local.db.BookmarkWithCollections
import com.example.data.local.db.CollectionBookmarkCrossRef
import com.example.data.local.db.CollectionEntity
import com.example.data.local.db.MagnetVaultDatabase
import com.example.data.local.db.ScopeConstants
import com.example.data.network.CustomAppDns
import com.example.data.network.DnsPacketParseResult
import com.example.data.network.HttpResponseData
import com.example.data.network.HttpTransport
import com.example.data.sync.FirestoreSyncEngine
import com.example.data.sync.SyncRuntimeRegistry
import com.example.domain.magnet.CanonicalIdentityKey
import com.example.domain.magnet.TorrentHashFamily
import com.example.model.CanonicalReleaseGroup
import com.example.model.CustomDnsConfig
import com.example.model.CustomDnsPreset
import com.example.model.IndexerSource
import com.example.model.MagnetResolutionState
import com.example.model.MirrorConfig
import com.example.model.ProviderListing
import com.example.model.QualityAndHealthParser
import com.example.model.QualityTag
import com.example.model.SearchFilterState
import com.example.model.SortOption
import com.example.model.SwarmHealth
import com.example.model.TorrentCategory
import com.example.model.TorrentResult
import com.example.viewmodel.SearchViewModel
import com.example.viewmodel.UiState
import com.example.viewmodel.VaultSortOption
import com.example.viewmodel.VaultViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PerformanceBenchmarkTest {

    private lateinit var context: Context
    private var inMemoryDb: MagnetVaultDatabase? = null

    private data class TimingStats(
        val iterations: Int,
        val minMs: Double,
        val medianMs: Double,
        val p95Ms: Double,
        val maxMs: Double
    ) {
        override fun toString(): String =
            "n=$iterations min=${"%.2f".format(minMs)}ms median=${"%.2f".format(medianMs)}ms p95=${"%.2f".format(p95Ms)}ms max=${"%.2f".format(maxMs)}ms"
    }

    private fun measureNsStats(warmup: Int = 3, iterations: Int = 15, block: (Int) -> Unit): TimingStats {
        repeat(warmup) { i -> block(i) }
        val samplesMs = DoubleArray(iterations)
        for (i in 0 until iterations) {
            val t0 = System.nanoTime()
            block(i)
            val t1 = System.nanoTime()
            samplesMs[i] = (t1 - t0) / 1_000_000.0
        }
        val sorted = samplesMs.sorted()
        val median = if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2]
        } else {
            (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
        }
        val p95Index = (ceil(0.95 * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return TimingStats(
            iterations = iterations,
            minMs = sorted.first(),
            medianMs = median,
            p95Ms = sorted[p95Index],
            maxMs = sorted.last()
        )
    }

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        CustomAppDns.resetForTesting()
        SyncRuntimeRegistry.resetForTesting()
        MagnetVaultDatabase.resetForTesting(context)
        LocalPrefsStore(context).clearAllForTesting()
    }

    @After
    fun tearDown() = runBlocking {
        CustomAppDns.resetForTesting()
        inMemoryDb?.close()
        inMemoryDb = null
        LocalPrefsStore(context).clearAllForTesting()
        SyncRuntimeRegistry.resetForTesting()
        MagnetVaultDatabase.resetForTesting(context)
    }

    private fun buildSyntheticGroups(count: Int): List<CanonicalReleaseGroup> {
        val sources = IndexerSource.entries
        return List(count) { idx ->
            val hex = "%040x".format(idx + 1)
            val src = sources[idx % sources.size]
            val title = buildString {
                append("Release Item ")
                append(idx)
                when (idx % 4) {
                    0 -> append(" 2160p 4K HDR HEVC")
                    1 -> append(" 1080p BluRay")
                    2 -> append(" 720p WEB")
                    else -> append(" REMUX 1080p")
                }
            }
            val result = TorrentResult(
                id = "id_$idx",
                title = title,
                source = src,
                category = TorrentCategory.MOVIES,
                sizeLabel = "2.40 GB",
                sizeBytes = 2_576_980_377L + idx * 1024L,
                seeders = (count - idx) % 500 + 1,
                leechers = idx % 80,
                uploadDateLabel = "Today",
                uploadEpochSeconds = 1_700_000_000L + idx,
                magnetUri = "magnet:?xt=urn:btih:$hex&dn=Release+$idx",
                infoHash = hex,
                detailPageUrl = "https://example.invalid/t/$idx",
                listingId = "l_$idx",
                knownSizeBytes = 2_576_980_377L + idx * 1024L,
                knownSeeders = (count - idx) % 500 + 1,
                knownLeechers = idx % 80,
                knownUploadEpochSeconds = 1_700_000_000L + idx,
                canonicalHashHex = hex,
                canonicalHashFamily = TorrentHashFamily.BTIH
            )
            val listing = ProviderListing.fromTorrentResult(result)
            CanonicalReleaseGroup.fromListings(
                groupKey = listing.canonicalIdentity.storageKey,
                identity = listing.canonicalIdentity,
                listings = listOf(listing)
            )
        }
    }

    @Test
    fun benchmarkSearchAndDnsAndVaultAndStartup() = runBlocking {
        // 1. Search raw filter/sort timing (500 and 1,500 canonical groups)
        val groups500 = buildSyntheticGroups(500)
        val groups1500 = buildSyntheticGroups(1500)
        val filters = SearchFilterState(
            category = TorrentCategory.ALL,
            sort = SortOption.SEEDERS,
            qualities = setOf(QualityTag.FHD_1080P),
            selectedSources = emptySet()
        )

        fun rawFilterAndSort(groups: List<CanonicalReleaseGroup>, f: SearchFilterState): List<CanonicalReleaseGroup> {
            val filtered = groups.filter { group ->
                val categoryOk = f.category == TorrentCategory.ALL ||
                    group.listings.any { it.category == f.category || it.category == TorrentCategory.OTHER }
                val qualityOk = f.qualities.isEmpty() ||
                    f.qualities.any { it in group.qualityTags }
                val sourceOk = f.selectedSources.isEmpty() ||
                    group.sources.any { it in f.selectedSources }
                categoryOk && qualityOk && sourceOk
            }
            val comparator = Comparator<CanonicalReleaseGroup> { a, b ->
                val primaryCmp = when (f.sort) {
                    SortOption.SEEDERS -> CanonicalReleaseGroup.compareNullableDesc(a.knownSeeders, b.knownSeeders)
                    SortOption.LEECHERS -> CanonicalReleaseGroup.compareNullableDesc(a.knownLeechers, b.knownLeechers)
                    SortOption.UPLOAD_DATE -> CanonicalReleaseGroup.compareNullableDesc(a.knownUploadEpochSeconds, b.knownUploadEpochSeconds)
                    SortOption.SIZE -> CanonicalReleaseGroup.compareNullableDesc(a.knownSizeBytes, b.knownSizeBytes)
                }
                if (primaryCmp != 0) return@Comparator primaryCmp
                val seedTie = CanonicalReleaseGroup.compareNullableDesc(a.knownSeeders, b.knownSeeders)
                if (seedTie != 0) return@Comparator seedTie
                a.groupKey.compareTo(b.groupKey)
            }
            return filtered.sortedWith(comparator)
        }

        val search500Stats = measureNsStats { rawFilterAndSort(groups500, filters) }
        val search1500Stats = measureNsStats { rawFilterAndSort(groups1500, filters) }
        println("[PERF] Search filter+sort 500 groups: $search500Stats")
        println("[PERF] Search filter+sort 1500 groups: $search1500Stats")

        // 1b. Measure displayedGroups emissions on typing 10 chars, selection change, and status-only update
        val prefs = LocalPrefsStore(context)
        val db = MagnetVaultDatabase.createInMemory(context).also { inMemoryDb = it }
        val localRepo = VaultLocalRepository(db, LegacyDataMigrator(db, prefs))
        val engine = FirestoreSyncEngine(db, localRepo, prefs, gateway = null, currentAuthUidProvider = { null })
        val cloud = CloudSyncRepository(context, prefs, isCloudMode = false, localRepoOverride = localRepo, syncEngineOverride = engine)
        IndexerSource.entries.forEach { src ->
            cloud.saveMirrorConfig(MirrorConfig(src, enabled = src == IndexerSource.TPB)).getOrThrow()
        }
        val tpbJson = (1..20).joinToString(prefix = "[", postfix = "]") { idx ->
            """{"id":"$idx","name":"Linux ISO $idx 1080p","info_hash":"${"%040x".format(idx)}","seeders":"${100 - idx}","leechers":"5","size":"1073741824","added":"1700000000","category":"201"}"""
        }
        val transport = object : HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, maxResponseBytes: Long): String = tpbJson
            override suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, maxResponseBytes: Long): String = ""
            override suspend fun probe(url: String, postJsonBody: String?, maxResponseBytes: Long): HttpResponseData = HttpResponseData(200, "ok")
        }
        val indexerRepo = IndexerAggregatorRepository(transport = transport, ioDispatcher = Dispatchers.Default)
        val svm = SearchViewModel(indexerRepo, cloud)
        val displayedEmissions = AtomicInteger(0)
        val collectJob = launch(Dispatchers.Default) {
            svm.displayedGroups.collect { displayedEmissions.incrementAndGet() }
        }
        val mirrorJob = launch(Dispatchers.Default) {
            svm.mirrorConfigs.collect { }
        }
        var mGuard = 0
        while (svm.mirrorConfigs.value[IndexerSource.TPB]?.enabled != true && mGuard++ < 100) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(15)
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        svm.executeSearch("linux", recordHistory = false)
        var guard = 0
        while ((svm.displayedGroups.value.size < 20 || svm.uiState.value.isSearching) && guard++ < 150) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(25)
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        kotlinx.coroutines.delay(50)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val beforeInteractions = displayedEmissions.get()
        val sortRunsBeforeInteractions = svm.filterAndSortExecutionCount.get()
        for (c in "ubuntu-iso") {
            svm.updateQuery(svm.uiState.value.query + c)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
        val afterTyping = displayedEmissions.get()
        val sortRunsAfterTyping = svm.filterAndSortExecutionCount.get()
        svm.displayedGroups.value.firstOrNull()?.let { svm.selectGroup(it) }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        kotlinx.coroutines.delay(30)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val afterSelect = displayedEmissions.get()
        val sortRunsAfterSelect = svm.filterAndSortExecutionCount.get()
        collectJob.cancel()
        mirrorJob.cancel()
        println("[PERF] Search typing(10) displayedEmissions=${afterTyping - beforeInteractions} sortExecutions=${sortRunsAfterTyping - sortRunsBeforeInteractions}; selection displayedEmissions=${afterSelect - afterTyping} sortExecutions=${sortRunsAfterSelect - sortRunsAfterTyping}; resultCount=${svm.displayedGroups.value.size}")

        // 2. DNS Cache churn benchmark (500 warm + 501st host + re-query 100 warm hosts)
        val wireCalls = AtomicInteger(0)
        CustomAppDns.configure(CustomDnsConfig(preset = CustomDnsPreset.ADGUARD))
        CustomAppDns.wireQueryOverride = { host, _ ->
            wireCalls.incrementAndGet()
            DnsPacketParseResult(
                rcode = 0,
                addresses = listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))),
                isSinkholed = false
            )
        }
        for (i in 0 until 500) {
            CustomAppDns.isHostBlockedByCustomDns("host$i.example.com")
        }
        val callsAfterFill = wireCalls.get()
        // Add 501st entry (evicts only eldest host0 under LRU, vs wiping all 500 under old cache.clear())
        CustomAppDns.isHostBlockedByCustomDns("host500.example.com")
        val callsBeforeRequery = wireCalls.get()
        // Re-query 100 warm recent hosts (400..499)
        for (i in 400 until 500) {
            CustomAppDns.isHostBlockedByCustomDns("host$i.example.com")
        }
        val extraWireCallsOn100WarmHosts = wireCalls.get() - callsBeforeRequery
        println("[PERF] DNS 500 fill wireCalls=$callsAfterFill; re-query 100 warm hosts (400..499) after 501st insert wireCalls=$extraWireCallsOn100WarmHosts cacheSize=${CustomAppDns.currentCacheSize()} lruEvictions=${CustomAppDns.cacheLruEvictionCount.get()}")

        // Cold vs Warm WebView intercept DNS latency with controlled 12ms upstream delay
        CustomAppDns.resetForTesting()
        CustomAppDns.configure(CustomDnsConfig(preset = CustomDnsPreset.ADGUARD))
        CustomAppDns.wireQueryOverride = { _, _ ->
            Thread.sleep(12L)
            DnsPacketParseResult(
                rcode = 0,
                addresses = listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))),
                isSinkholed = false
            )
        }
        val coldDnsStats = measureNsStats(warmup = 1, iterations = 15) { i ->
            CustomAppDns.isHostBlockedByCustomDns("coldhost$i.example.com")
        }
        val warmDnsStats = measureNsStats(warmup = 1, iterations = 15) { i ->
            CustomAppDns.isHostBlockedByCustomDns("coldhost$i.example.com")
        }
        println("[PERF] WebView DNS cold miss: $coldDnsStats")
        println("[PERF] WebView DNS warm hit: $warmDnsStats")

        // 3. Vault seeded 1,000 bookmarks + EXPLAIN QUERY PLAN
        val collectionId = "col_bench"
        db.collectionDao().upsertCollection(
            CollectionEntity(
                collectionId = collectionId,
                name = "Linux",
                normalizedName = "linux",
                createdAtEpochMs = 1_000L,
                updatedAtEpochMs = 1_000L
            )
        )
        for (i in 0 until 1000) {
            val hex = "%040x".format(i + 1)
            val id = "bm_bench_$i"
            db.bookmarkDao().upsertBookmark(
                BookmarkEntity(
                    localId = id,
                    originScope = ScopeConstants.SCOPE_DEVICE,
                    canonicalKey = "btih:$hex",
                    canonicalHashHex = hex,
                    title = if (i % 5 == 0) "Ubuntu 24.04 Server $i 1080p" else "Debian Archive Release $i 720p",
                    source = IndexerSource.entries[i % IndexerSource.entries.size].name,
                    category = TorrentCategory.APPS.name,
                    sizeLabel = "1.5 GB",
                    sizeBytes = 1_500_000_000L + i * 4096L,
                    seeders = (1000 - i) % 300,
                    leechers = i % 50,
                    uploadDateLabel = "Today",
                    createdAtEpochMs = 1_700_000_000_000L + i,
                    updatedAtEpochMs = 1_700_000_000_000L + i
                )
            )
            if (i % 4 == 0) {
                db.collectionDao().addBookmarkToCollection(
                    CollectionBookmarkCrossRef(collectionId, id, 1_000L)
                )
            }
        }
        val explainCursor = db.openHelper.readableDatabase.query(
            SimpleSQLiteQuery(
                "EXPLAIN QUERY PLAN SELECT * FROM bookmarks WHERE is_deleted = 0 AND (origin_scope = 'DEVICE' OR (? IS NOT NULL AND origin_scope = ?)) ORDER BY updated_at_ms DESC",
                arrayOf<Any?>("ACCOUNT:u1", "ACCOUNT:u1")
            )
        )
        val planLines = buildList {
            explainCursor.use { c ->
                val detailIdx = c.getColumnIndex("detail")
                while (c.moveToNext()) {
                    add(if (detailIdx >= 0) c.getString(detailIdx) else c.getString(c.columnCount - 1))
                }
            }
        }
        println("[PERF] SQLite EXPLAIN QUERY PLAN bookmarks: ${planLines.joinToString(" | ")}")

        val roomLoadStats = measureNsStats {
            runBlocking { db.bookmarkDao().getActiveBookmarksWithCollectionsOnce(null) }
        }
        val seeded1000 = db.bookmarkDao().getActiveBookmarksWithCollectionsOnce(null)
        val vaultFilterStats = measureNsStats {
            val q = "ubuntu"
            seeded1000
                .filter { item ->
                    item.bookmark.title.contains(q, ignoreCase = true) ||
                        item.bookmark.source.contains(q, ignoreCase = true) ||
                        item.bookmark.canonicalHashHex.contains(q, ignoreCase = true)
                }
                .sortedByDescending { it.bookmark.seeders }
        }
        println("[PERF] Vault Room load 1000 bookmarks: $roomLoadStats")
        println("[PERF] Vault filter+sort 1000 bookmarks: $vaultFilterStats")

        // 4. Startup container creation timing
        val startupStats = measureNsStats(warmup = 1, iterations = 8) {
            SyncRuntimeRegistry.resetForTesting()
            MagnetVaultDatabase.resetForTesting(context)
            val c = SyncRuntimeRegistry.getContainer(context)
            runBlocking { c.localRepo.ensureMigrated() }
        }
        val warmContainer = SyncRuntimeRegistry.getContainer(context)
        runBlocking { warmContainer.localRepo.ensureMigrated() }
        val repeatEnsureMigratedStats = measureNsStats(warmup = 3, iterations = 15) {
            runBlocking { warmContainer.localRepo.ensureMigrated() }
        }
        println("[PERF] Startup SyncRuntimeRegistry + ensureMigrated (cold reset): $startupStats")
        println("[PERF] Startup warm ensureMigrated cached call: $repeatEnsureMigratedStats")
        assertTrue(seeded1000.size == 1000)
    }
}
