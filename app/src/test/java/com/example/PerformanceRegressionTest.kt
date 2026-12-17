package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.core.app.ApplicationProvider
import com.example.data.firebase.CloudSyncRepository
import com.example.data.indexers.IndexerAggregatorRepository
import com.example.data.local.LegacyDataMigrator
import com.example.data.local.LocalPrefsStore
import com.example.data.local.VaultLocalRepository
import com.example.data.local.db.BookmarkEntity
import com.example.data.local.db.MagnetVaultDatabase
import com.example.data.local.db.ScopeConstants
import com.example.data.network.CustomAppDns
import com.example.data.network.DnsPacketParseResult
import com.example.data.network.HttpResponseData
import com.example.data.network.HttpStatusException
import com.example.data.network.HttpTransport
import com.example.data.network.SearchNetworkLimits
import com.example.data.sync.FirestoreSyncEngine
import com.example.data.sync.SyncRuntimeRegistry
import com.example.model.AppAppearanceMode
import com.example.model.CustomDnsConfig
import com.example.model.CustomDnsPreset
import com.example.model.IndexerSource
import com.example.model.MirrorConfig
import com.example.model.ProviderTerminalState
import com.example.model.SearchContentPhase
import com.example.model.SortOption
import com.example.model.TorrentCategory
import com.example.model.WebsiteOpenMode
import com.example.ui.search.SearchScreen
import com.example.ui.theme.MagnetVaultTheme
import com.example.viewmodel.SearchViewModel
import com.example.viewmodel.VaultSortOption
import com.example.viewmodel.VaultViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PerformanceRegressionTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private var inMemoryDb: MagnetVaultDatabase? = null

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

    private fun createCloudRepo(): Pair<VaultLocalRepository, CloudSyncRepository> {
        val prefs = LocalPrefsStore(context)
        val db = MagnetVaultDatabase.createInMemory(context).also { inMemoryDb = it }
        val localRepo = VaultLocalRepository(db, LegacyDataMigrator(db, prefs))
        val engine = FirestoreSyncEngine(db, localRepo, prefs, gateway = null, currentAuthUidProvider = { null })
        val cloud = CloudSyncRepository(context, prefs, isCloudMode = false, localRepoOverride = localRepo, syncEngineOverride = engine)
        return localRepo to cloud
    }

    private fun idleUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(20L, TimeUnit.MILLISECONDS)
            Thread.sleep(15L)
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertTrue("Timed out waiting for condition", predicate())
    }

    private fun waitUntilCompose(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        composeRule.waitUntil(timeoutMs) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            predicate()
        }
    }

    @Test
    fun `search viewmodel avoids redundant sorts on typing selection retry failure and magnet failure`() {
        val (_, cloud) = createCloudRepo()
        runBlocking {
            IndexerSource.entries.forEach { src ->
                val enabled = src == IndexerSource.X1337 || src == IndexerSource.YTS
                val mirrors = if (src == IndexerSource.X1337) listOf("https://x1337x.cc") else src.defaultMirrors.take(1)
                cloud.saveMirrorConfig(
                    MirrorConfig(
                        provider = src,
                        enabled = enabled,
                        mirrors = mirrors,
                        activeMirrorUrl = mirrors.first()
                    )
                ).getOrThrow()
            }
        }

        val x1337Html = """
            <table class="table-list"><tbody>
              <tr>
                <td class="coll-1 name"><a href="/torrent/777111/Ubuntu-Unresolved/">Ubuntu Unresolved 1080p</a></td>
                <td class="coll-2 seeds">120</td>
                <td class="coll-3 leeches">4</td>
                <td class="coll-date">Today</td>
                <td class="coll-4 size">1.20 GB</td>
              </tr>
              <tr>
                <td class="coll-1 name"><a href="/torrent/777222/Debian-Unresolved/">Debian Unresolved 720p</a></td>
                <td class="coll-2 seeds">45</td>
                <td class="coll-3 leeches">2</td>
                <td class="coll-date">Today</td>
                <td class="coll-4 size">2.40 GB</td>
              </tr>
            </tbody></table>
        """.trimIndent()

        val transport = object : HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, maxResponseBytes: Long): String {
                return when {
                    url.contains("/torrent/777111/") -> throw HttpStatusException(502, "x1337")
                    url.contains("/search/") -> x1337Html
                    else -> throw HttpStatusException(503, "yts")
                }
            }

            override suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, maxResponseBytes: Long): String =
                throw HttpStatusException(503, "unused")

            override suspend fun probe(url: String, postJsonBody: String?, maxResponseBytes: Long): HttpResponseData =
                HttpResponseData(200, "ok")
        }

        val indexerRepo = IndexerAggregatorRepository(
            transport = transport,
            limits = SearchNetworkLimits(fastFailoverAttemptTimeoutMs = 2_000L, magnetResolveTimeoutMs = 2_000L),
            ioDispatcher = Dispatchers.Default
        )
        val vm = SearchViewModel(indexerRepo, cloud)

        // Start collecting derived flows inside compose or loop via StateFlows
        composeRule.setContent {
            MagnetVaultTheme(appearanceMode = AppAppearanceMode.OBSIDIAN) {
                SearchScreen(
                    viewModel = vm,
                    websiteOpenMode = WebsiteOpenMode.IN_APP,
                    torrentBoxOpenMode = WebsiteOpenMode.IN_APP,
                    onReadClipboard = { "" },
                    onOpenSettings = {},
                    onOpenLocalClient = { _, _ -> },
                    onCopyMagnet = { _, _ -> },
                    onOpenSeedr = { _, _ -> },
                    onOpenTorBox = { _, _ -> },
                    onShareMagnet = { _, _ -> },
                    onOpenSourcePage = {},
                    onShowMessage = {}
                )
            }
        }

        waitUntilCompose {
            vm.mirrorConfigs.value[IndexerSource.X1337]?.enabled == true &&
                vm.mirrorConfigs.value[IndexerSource.TPB]?.enabled == false
        }

        vm.executeSearch("ubuntu", recordHistory = false)
        waitUntilCompose {
            vm.displayedGroups.value.size == 2 &&
                vm.uiState.value.contentPhase == SearchContentPhase.PARTIAL_SUCCESS
        }
        val countAfterSearch = vm.filterAndSortExecutionCount.get()
        assertTrue(countAfterSearch >= 1)

        // 1. Typing before submitting a new search must NOT trigger filterAndSortGroups
        for (ch in " next query") {
            vm.updateQuery(vm.uiState.value.query + ch)
            composeRule.waitForIdle()
        }
        assertEquals(countAfterSearch, vm.filterAndSortExecutionCount.get())

        // 2. Selecting an unresolved result whose magnet resolution transitions Resolving -> Failed
        // must NOT trigger filterAndSortGroups
        val first = vm.displayedGroups.value.first()
        vm.selectGroup(first)
        waitUntilCompose {
            vm.selectedGroup.value?.magnetState is com.example.model.MagnetResolutionState.Failed
        }
        assertEquals(countAfterSearch, vm.filterAndSortExecutionCount.get())
        vm.dismissTorrentDetail()
        composeRule.waitForIdle()

        // 3. Retrying a failed provider that fails again (0 listings) must NOT trigger filterAndSortGroups
        vm.retryProvider(IndexerSource.YTS)
        waitUntilCompose {
            vm.uiState.value.providerStatuses.firstOrNull { it.source == IndexerSource.YTS }
                ?.terminalState?.isFailure == true && !vm.uiState.value.isSearching
        }
        assertEquals(countAfterSearch, vm.filterAndSortExecutionCount.get())

        // 4. Changing Sort MUST rerun filterAndSortGroups once
        vm.selectSort(SortOption.SIZE)
        composeRule.waitForIdle()
        assertEquals(countAfterSearch + 1, vm.filterAndSortExecutionCount.get())
        assertEquals("Debian Unresolved 720p", vm.displayedGroups.value.first().title)
    }

    @Test
    fun `superseded large search session never publishes stale results over newer session`() {
        val (_, cloud) = createCloudRepo()
        runBlocking {
            IndexerSource.entries.forEach { src ->
                cloud.saveMirrorConfig(MirrorConfig(src, enabled = src == IndexerSource.TPB)).getOrThrow()
            }
        }

        val largeTpbJson = (1..1500).joinToString(prefix = "[", postfix = "]") { idx ->
            """{"id":"$idx","name":"Stale Session Item $idx","info_hash":"${"%040x".format(idx)}","seeders":"${2000 - idx}","leechers":"5","size":"1073741824","added":"1700000000","category":"201"}"""
        }
        val freshTpbJson = (1..3).joinToString(prefix = "[", postfix = "]") { idx ->
            """{"id":"f$idx","name":"Fresh Session Item $idx","info_hash":"${"%040x".format(90000 + idx)}","seeders":"${500 - idx}","leechers":"5","size":"1073741824","added":"1700000000","category":"201"}"""
        }

        val transport = object : HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, maxResponseBytes: Long): String {
                return if (url.contains("firstquery")) {
                    delay(40L)
                    largeTpbJson
                } else {
                    freshTpbJson
                }
            }

            override suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, maxResponseBytes: Long): String = ""
            override suspend fun probe(url: String, postJsonBody: String?, maxResponseBytes: Long): HttpResponseData =
                HttpResponseData(200, "ok")
        }

        val indexerRepo = IndexerAggregatorRepository(transport = transport, ioDispatcher = Dispatchers.Default)
        val vm = SearchViewModel(indexerRepo, cloud)

        composeRule.setContent {
            MagnetVaultTheme(appearanceMode = AppAppearanceMode.OBSIDIAN) {
                SearchScreen(
                    viewModel = vm,
                    websiteOpenMode = WebsiteOpenMode.IN_APP,
                    torrentBoxOpenMode = WebsiteOpenMode.IN_APP,
                    onReadClipboard = { "" },
                    onOpenSettings = {},
                    onOpenLocalClient = { _, _ -> },
                    onCopyMagnet = { _, _ -> },
                    onOpenSeedr = { _, _ -> },
                    onOpenTorBox = { _, _ -> },
                    onShareMagnet = { _, _ -> },
                    onOpenSourcePage = {},
                    onShowMessage = {}
                )
            }
        }

        waitUntilCompose { vm.mirrorConfigs.value[IndexerSource.TPB]?.enabled == true }

        // Start session 1 with 1500 items, then quickly supersede with session 2 (3 items)
        vm.executeSearch("firstquery", recordHistory = false)
        Thread.sleep(10L)
        vm.executeSearch("secondquery", recordHistory = false)

        waitUntilCompose {
            !vm.uiState.value.isSearching &&
                vm.displayedGroups.value.size == 3 &&
                vm.displayedGroups.value.all { it.title.startsWith("Fresh Session Item") }
        }
        // Hold briefly to ensure cancelled large session cannot overwrite fresh session
        Thread.sleep(80L)
        composeRule.waitForIdle()
        assertEquals(3, vm.displayedGroups.value.size)
        assertTrue(vm.displayedGroups.value.none { it.title.startsWith("Stale Session Item") })
    }

    @Test
    fun `scrolled search preserves anchor and stages New results pill when slow provider inserts higher ranked item`() {
        val (_, cloud) = createCloudRepo()
        runBlocking {
            IndexerSource.entries.forEach { src ->
                val enabled = src == IndexerSource.TPB || src == IndexerSource.X1337
                val mirrors = when (src) {
                    IndexerSource.X1337 -> listOf("https://x1337x.cc")
                    else -> src.defaultMirrors.take(1)
                }
                cloud.saveMirrorConfig(
                    MirrorConfig(
                        provider = src,
                        enabled = enabled,
                        mirrors = mirrors,
                        activeMirrorUrl = mirrors.first()
                    )
                ).getOrThrow()
            }
        }

        val fastTpbJson = (1..25).joinToString(prefix = "[", postfix = "]") { idx ->
            """{"id":"$idx","name":"Fast Release ${"%02d".format(idx)}","info_hash":"${"%040x".format(idx)}","seeders":"${200 - idx}","leechers":"2","size":"1073741824","added":"1700000000","category":"201"}"""
        }
        val slowX1337Deferred = CompletableDeferred<String>()
        val slowX1337Html = """
            <table class="table-list"><tbody>
              <tr>
                <td class="coll-1 name"><a href="/torrent/999001/Slow-Top-Ranked-ISO/">Slow Top Ranked ISO</a></td>
                <td class="coll-2 seeds">9999</td>
                <td class="coll-3 leeches">50</td>
                <td class="coll-date">Today</td>
                <td class="coll-4 size">2.00 GB</td>
              </tr>
            </tbody></table>
        """.trimIndent()

        val transport = object : HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, maxResponseBytes: Long): String {
                return if (url.contains("x1337x.cc")) {
                    slowX1337Deferred.await()
                } else {
                    fastTpbJson
                }
            }

            override suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, maxResponseBytes: Long): String =
                throw HttpStatusException(503, "unused")

            override suspend fun probe(url: String, postJsonBody: String?, maxResponseBytes: Long): HttpResponseData =
                HttpResponseData(200, "ok")
        }

        val indexerRepo = IndexerAggregatorRepository(
            transport = transport,
            limits = SearchNetworkLimits(fastFailoverAttemptTimeoutMs = 5_000L),
            ioDispatcher = Dispatchers.Default
        )
        val vm = SearchViewModel(indexerRepo, cloud)

        composeRule.setContent {
            MagnetVaultTheme(appearanceMode = AppAppearanceMode.OBSIDIAN) {
                SearchScreen(
                    viewModel = vm,
                    websiteOpenMode = WebsiteOpenMode.IN_APP,
                    torrentBoxOpenMode = WebsiteOpenMode.IN_APP,
                    onReadClipboard = { "" },
                    onOpenSettings = {},
                    onOpenLocalClient = { _, _ -> },
                    onCopyMagnet = { _, _ -> },
                    onOpenSeedr = { _, _ -> },
                    onOpenTorBox = { _, _ -> },
                    onShareMagnet = { _, _ -> },
                    onOpenSourcePage = {},
                    onShowMessage = {}
                )
            }
        }

        waitUntilCompose {
            vm.mirrorConfigs.value[IndexerSource.TPB]?.enabled == true &&
                vm.mirrorConfigs.value[IndexerSource.X1337]?.enabled == true
        }

        vm.executeSearch("linux", recordHistory = false)
        waitUntilCompose { vm.displayedGroups.value.size == 25 }
        composeRule.waitForIdle()

        // Scroll down past the top viewport
        composeRule.onNodeWithTag("search_results_list").performScrollToIndex(12)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Fast Release 13").assertIsDisplayed()

        // Complete slow provider inserting a 9999-seeder release at index 0
        slowX1337Deferred.complete(slowX1337Html)
        waitUntilCompose {
            !vm.uiState.value.isSearching &&
                vm.uiState.value.completedSourcesCount == 2 &&
                composeRule.onAllNodesWithTag("search_new_results_button").fetchSemanticsNodes().isNotEmpty()
        }

        // Viewport anchor must stay pinned ("Slow Top Ranked ISO" NOT pushed into view) & counts stay accurate (2/2)
        composeRule.onNodeWithTag("search_new_results_button").assertIsDisplayed()
        composeRule.onNodeWithText("All sources (2/2)").assertIsDisplayed()
        composeRule.onNodeWithText("Fast Release 13").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Slow Top Ranked ISO").fetchSemanticsNodes().isEmpty())

        // Tapping "New results" applies staged list cleanly and jumps to top
        composeRule.onNodeWithTag("search_new_results_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Slow Top Ranked ISO").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("search_new_results_button").fetchSemanticsNodes().isEmpty())

        // Verify explicit sort change clears staged results immediately if scrolled down
        composeRule.onNodeWithTag("search_results_list").performScrollToIndex(12)
        composeRule.waitForIdle()
        vm.selectSort(SortOption.SIZE)
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("search_new_results_button").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `CustomAppDns enforces LRU eviction TTL-first purging concurrency coalescing generation guard and WebView bounded wait`() {
        val fakeClock = AtomicLong(1_000_000L)
        val wireCalls = AtomicInteger(0)
        CustomAppDns.cacheClockMs = { fakeClock.get() }
        CustomAppDns.configure(CustomDnsConfig(preset = CustomDnsPreset.ADGUARD))
        CustomAppDns.wireQueryOverride = { _, _ ->
            wireCalls.incrementAndGet()
            DnsPacketParseResult(
                rcode = 0,
                addresses = listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))),
                isSinkholed = false
            )
        }

        // 1. Fill 500 hosts, touch host0..host99 to promote them to MRU, then insert 501st host
        for (i in 0 until CustomAppDns.MAX_CACHE_ENTRIES) {
            assertFalse(CustomAppDns.isHostBlockedByCustomDns("host$i.example.com"))
        }
        assertEquals(500, wireCalls.get())
        for (i in 0 until 100) {
            assertFalse(CustomAppDns.isHostBlockedByCustomDns("host$i.example.com"))
        }
        assertEquals(500, wireCalls.get()) // All hits

        assertFalse(CustomAppDns.isHostBlockedByCustomDns("host500.example.com"))
        assertEquals(501, wireCalls.get())
        assertEquals(CustomAppDns.MAX_CACHE_ENTRIES, CustomAppDns.currentCacheSize())
        assertEquals(1L, CustomAppDns.cacheLruEvictionCount.get())

        // host0..host99 were MRU so they stay warm (0 extra wire calls) while host100 (eldest LRU) was evicted
        val callsBeforeMruCheck = wireCalls.get()
        for (i in 0 until 100) {
            assertFalse(CustomAppDns.isHostBlockedByCustomDns("host$i.example.com"))
        }
        assertEquals(callsBeforeMruCheck, wireCalls.get())

        // 2. Expired-first eviction: advance past 5 min TTL for all existing entries, then advance only some?
        // Actually advance clock + 301s so existing 500 are expired -> inserting 1 new host purges expired entries cleanly
        val lruBeforeExpiry = CustomAppDns.cacheLruEvictionCount.get()
        fakeClock.addAndGet(5 * 60 * 1000L + 1_000L)
        assertFalse(CustomAppDns.isHostBlockedByCustomDns("fresh-after-expiry.example.com"))
        assertEquals(1, CustomAppDns.currentCacheSize())
        assertTrue(CustomAppDns.cacheExpiredEvictionCount.get() >= 1L)
        assertEquals(lruBeforeExpiry, CustomAppDns.cacheLruEvictionCount.get())

        // 3. Concurrent same-host coalescing (12 concurrent lookups -> 1 upstream call)
        CustomAppDns.resetForTesting()
        CustomAppDns.cacheClockMs = { fakeClock.get() }
        CustomAppDns.configure(CustomDnsConfig(preset = CustomDnsPreset.ADGUARD))
        val concurrentWireCalls = AtomicInteger(0)
        val enterLeader = CountDownLatch(1)
        val releaseLeader = CountDownLatch(1)
        CustomAppDns.wireQueryOverride = { _, _ ->
            concurrentWireCalls.incrementAndGet()
            enterLeader.countDown()
            releaseLeader.await(2, TimeUnit.SECONDS)
            DnsPacketParseResult(
                rcode = 0,
                addresses = listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))),
                isSinkholed = false
            )
        }

        val pool = Executors.newFixedThreadPool(8)
        val futures = (1..8).map {
            pool.submit<Boolean> { CustomAppDns.isHostBlockedByCustomDns("coalesce.example.com") }
        }
        assertTrue(enterLeader.await(2, TimeUnit.SECONDS))
        Thread.sleep(60L)
        releaseLeader.countDown()
        futures.forEach { assertFalse(it.get(3, TimeUnit.SECONDS)) }
        pool.shutdown()
        assertEquals(1, concurrentWireCalls.get())
        assertTrue(CustomAppDns.coalescedWaitCount.get() >= 1L)

        // 4. Stale config generation guard: switching config mid-flight discards old result
        CustomAppDns.resetForTesting()
        CustomAppDns.configure(CustomDnsConfig(preset = CustomDnsPreset.ADGUARD))
        val inFlightEntered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        CustomAppDns.wireQueryOverride = { _, _ ->
            inFlightEntered.countDown()
            allowFinish.await(2, TimeUnit.SECONDS)
            DnsPacketParseResult(rcode = 3, addresses = emptyList(), isSinkholed = true)
        }
        val executor = Executors.newSingleThreadExecutor()
        val staleFuture = executor.submit<Boolean> {
            CustomAppDns.isHostBlockedByCustomDns("racehost.example.com")
        }
        assertTrue(inFlightEntered.await(2, TimeUnit.SECONDS))
        CustomAppDns.configure(CustomDnsConfig(preset = CustomDnsPreset.CLOUDFLARE))
        allowFinish.countDown()
        // Old ADGUARD block decision must NOT poison the new CLOUDFLARE cache or block after config swap
        assertFalse(staleFuture.get(2, TimeUnit.SECONDS))
        assertEquals(0, CustomAppDns.currentCacheSize())
        executor.shutdown()

        // 5. Transient failure does not poison retries
        CustomAppDns.resetForTesting()
        CustomAppDns.configure(CustomDnsConfig(preset = CustomDnsPreset.ADGUARD))
        CustomAppDns.wireQueryOverride = { _, _ -> null }
        assertFalse(CustomAppDns.isHostBlockedByCustomDns("retry.example.com"))
        CustomAppDns.wireQueryOverride = { _, _ ->
            DnsPacketParseResult(rcode = 3, addresses = emptyList(), isSinkholed = true)
        }
        assertTrue(CustomAppDns.isHostBlockedByCustomDns("retry.example.com"))

        // 6. WebView waiter bounded timeout fails open cleanly (~850ms max even when leader stalls 1.5s)
        CustomAppDns.resetForTesting()
        CustomAppDns.configure(CustomDnsConfig(preset = CustomDnsPreset.ADGUARD))
        val stallEnter = CountDownLatch(1)
        val stallRelease = CountDownLatch(1)
        CustomAppDns.wireQueryOverride = { _, _ ->
            stallEnter.countDown()
            stallRelease.await(3, TimeUnit.SECONDS)
            DnsPacketParseResult(rcode = 3, addresses = emptyList(), isSinkholed = true)
        }
        val timeoutPool = Executors.newFixedThreadPool(2)
        val leaderTask = timeoutPool.submit<List<InetAddress>> { CustomAppDns.lookup("stalled-doh.example.com") }
        assertTrue(stallEnter.await(2, TimeUnit.SECONDS))
        val waiterStartMs = System.nanoTime()
        val blockedResult = CustomAppDns.isHostBlockedByCustomDns("stalled-doh.example.com")
        val waiterElapsedMs = (System.nanoTime() - waiterStartMs) / 1_000_000L
        assertFalse(blockedResult)
        assertTrue("WebView waiter should bound delay (<1500ms), took ${waiterElapsedMs}ms", waiterElapsedMs < 1500L)
        stallRelease.countDown()
        val leaderResult = runCatching { leaderTask.get(2, TimeUnit.SECONDS) }
        assertTrue(leaderResult.isFailure)
        timeoutPool.shutdown()
    }

    @Test
    fun `vault viewmodel debounces typing applies sort immediately and never resurrects deleted bookmark`() = runBlocking {
        val prefs = LocalPrefsStore(context)
        val db = MagnetVaultDatabase.createInMemory(context).also { inMemoryDb = it }
        val localRepo = VaultLocalRepository(db, LegacyDataMigrator(db, prefs))
        localRepo.ensureMigrated()

        for (i in 0 until 100) {
            val hex = "%040x".format(i + 1)
            db.bookmarkDao().upsertBookmark(
                BookmarkEntity(
                    localId = "bm_v_$i",
                    originScope = ScopeConstants.SCOPE_DEVICE,
                    canonicalKey = "btih:$hex",
                    canonicalHashHex = hex,
                    title = if (i < 5) "Ubuntu Release $i" else "Debian Package ${"%03d".format(100 - i)}",
                    source = IndexerSource.TPB.name,
                    category = TorrentCategory.APPS.name,
                    sizeLabel = "1.0 GB",
                    sizeBytes = 1_000_000L + i,
                    seeders = i,
                    leechers = 1,
                    uploadDateLabel = "Today",
                    createdAtEpochMs = 1_700_000_000_000L + i,
                    updatedAtEpochMs = 1_700_000_000_000L + i
                )
            )
        }

        val engine = FirestoreSyncEngine(db, localRepo, prefs, gateway = null, currentAuthUidProvider = { null })
        val cloud = CloudSyncRepository(context, prefs, isCloudMode = false, localRepoOverride = localRepo, syncEngineOverride = engine)
        val vm = VaultViewModel(cloud, prefs, IndexerAggregatorRepository(ioDispatcher = Dispatchers.Default))

        val collector = launch(Dispatchers.Default) {
            vm.filteredBookmarks.collect { }
        }
        try {
            idleUntil { vm.filteredBookmarks.value.size == 100 }
            val baselineCount = vm.filterAndSortExecutionCount.get()

            // Rapidly type 6 characters ("u", "ub", ..., "ubuntu")
            for (len in 1..6) {
                vm.updateSavedQuery("ubuntu".take(len))
                delay(15L)
            }
            // Wait for single 140ms debounce to fire
            idleUntil { vm.filteredBookmarks.value.size == 5 }
            assertEquals(baselineCount + 1, vm.filterAndSortExecutionCount.get())

            // Delete a matching bookmark while typing / changing query -> must NEVER resurrect!
            vm.updateSavedQuery("ubun")
            vm.removeBookmark("bm_v_0", "Ubuntu Release 0")
            idleUntil {
                vm.filteredBookmarks.value.size == 4 &&
                    vm.filteredBookmarks.value.none { it.bookmark.localId == "bm_v_0" }
            }

            // Clearing query bypasses debounce (immediate reset)
            vm.updateSavedQuery("")
            idleUntil(1_500L) { vm.filteredBookmarks.value.size == 99 }

            // Sort option change applies immediately
            vm.selectSortOption(VaultSortOption.TITLE)
            idleUntil(1_500L) {
                vm.filteredBookmarks.value.firstOrNull()?.bookmark?.title?.startsWith("Debian Package 001") == true
            }
        } finally {
            collector.cancel()
        }
    }
}
