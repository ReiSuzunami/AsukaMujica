package mygo_core

import java.io.File
import java.nio.file.Files
import mygo_core.runtime.ArtworkCachePaths
import mygo_core.runtime.ArtworkResolver
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.HeadersStay
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** BridgeCoordinator: artwork paths, per-generation cache directories, clients, sizes and the path memo. */
class BridgeArtworkTest : BridgeTestSupport() {
    @Before
    fun setUp() = substituteTheEnvironment()

    @After
    fun tearDown() = restoreTheEnvironment()

    // ---- resolveArtwork's local path whitelist ----

    @Test
    fun artworkInsidePluginDirIsAllowed() {
        val root = tempDir()
        val plugins = File(root, "plugins").apply { mkdirs() }
        val plugin = File(plugins, "p/v1").apply { mkdirs() }
        val cover = File(plugin, "img/cover.png").apply { parentFile!!.mkdirs(); writeText("png") }
        val caches = listOf(File(root, "cache/artwork"))
        assertEquals(cover.canonicalPath, BridgeCoordinator.artworkLocalPath("img/cover.png", plugin, caches, plugins))
        assertEquals(cover.canonicalPath, BridgeCoordinator.artworkLocalPath(cover.absolutePath, plugin, caches, plugins))
        assertEquals(cover.canonicalPath, BridgeCoordinator.artworkLocalPath("file://" + cover.absolutePath, plugin, caches, plugins))
        root.deleteRecursively()
    }

    @Test
    fun artworkTraversalAndForeignPathsAreRejected() {
        val root = tempDir()
        val plugins = File(root, "plugins").apply { mkdirs() }
        val plugin = File(plugins, "p/v1").apply { mkdirs() }
        val other = File(plugins, "q/v1/secret.png").apply { parentFile!!.mkdirs(); writeText("x") }
        val outside = File(root, "data/cookies.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val caches = listOf(File(root, "cache/artwork"))
        assertEquals("", BridgeCoordinator.artworkLocalPath("../../q/v1/secret.png", plugin, caches, plugins))
        assertEquals("", BridgeCoordinator.artworkLocalPath(other.absolutePath, plugin, caches, plugins))
        assertEquals("", BridgeCoordinator.artworkLocalPath(outside.absolutePath, plugin, caches, plugins))
        assertEquals("", BridgeCoordinator.artworkLocalPath("file://" + outside.absolutePath, plugin, caches, plugins))
        assertEquals("", BridgeCoordinator.artworkLocalPath("/etc/hosts", plugin, caches, plugins))
        // The plugin directory itself, a missing file, other schemes, no known plugin.
        assertEquals("", BridgeCoordinator.artworkLocalPath(plugin.absolutePath, plugin, caches, plugins))
        assertEquals("", BridgeCoordinator.artworkLocalPath("missing.png", plugin, caches, plugins))
        assertEquals("", BridgeCoordinator.artworkLocalPath("content://media/external/1", plugin, caches, plugins))
        assertEquals("", BridgeCoordinator.artworkLocalPath("img.png", null, caches, plugins))
        // A plugin dir outside the plugins root is not trusted.
        val rogue = File(root, "rogue").apply { mkdirs() }
        File(rogue, "a.png").writeText("x")
        assertEquals("", BridgeCoordinator.artworkLocalPath("a.png", rogue, caches, plugins))
        root.deleteRecursively()
    }

    @Test
    fun artworkSymlinkOutOfPluginDirIsRejected() {
        val root = tempDir()
        val plugins = File(root, "plugins").apply { mkdirs() }
        val plugin = File(plugins, "p/v1").apply { mkdirs() }
        val outside = File(root, "data/secret.txt").apply { parentFile!!.mkdirs(); writeText("s") }
        Files.createSymbolicLink(File(plugin, "link.png").toPath(), outside.toPath())
        assertEquals("", BridgeCoordinator.artworkLocalPath("link.png", plugin, emptyList(), plugins))
        root.deleteRecursively()
    }

    @Test
    fun artworkCacheFilesAreAllowed() {
        val root = tempDir()
        val cache = File(root, "cache/artwork").apply { mkdirs() }
        val f = File(cache, "abc").apply { writeText("png") }
        assertEquals(f.canonicalPath, BridgeCoordinator.artworkLocalPath(f.absolutePath, null, listOf(cache)))
        // A sibling directory sharing the cache's name prefix is not inside it.
        val sibling = File(root, "cache/artwork-evil").apply { mkdirs() }
        val g = File(sibling, "x").apply { writeText("x") }
        assertEquals("", BridgeCoordinator.artworkLocalPath(g.absolutePath, null, listOf(cache)))
        root.deleteRecursively()
    }

    // ---- artwork: per-plugin, per-generation cache directories ----

    @Test
    fun artworkCacheIsScopedToThePluginsCurrentGeneration() {
        val root = tempDir()
        val cache = File(root, "cache/artwork-cache")
        val roots = listOf(cache)
        val current = BridgeCoordinator.artworkGenDir(cache, "p", 3).apply { mkdirs() }
        val old = BridgeCoordinator.artworkGenDir(cache, "p", 2).apply { mkdirs() }
        val other = BridgeCoordinator.artworkGenDir(cache, "q", 3).apply { mkdirs() }
        val mine = File(current, "a").apply { writeText("png") }
        val stale = File(old, "a").apply { writeText("png") }
        val foreign = File(other, "a").apply { writeText("png") }

        assertEquals(mine.canonicalPath, BridgeCoordinator.artworkLocalPathFor(mine.absolutePath, "p", 3, roots, null, null))
        // A previous generation's cover, another plugin's, or the plugin dir root itself: never.
        assertEquals("", BridgeCoordinator.artworkLocalPathFor(stale.absolutePath, "p", 3, roots, null, null))
        assertEquals("", BridgeCoordinator.artworkLocalPathFor(foreign.absolutePath, "p", 3, roots, null, null))
        assertEquals("", BridgeCoordinator.artworkLocalPathFor(foreign.absolutePath, "p", 2, roots, null, null))
        assertEquals("", BridgeCoordinator.artworkLocalPathFor("file://" + stale.absolutePath, "p", 3, roots, null, null))
        // Traversal from the current generation into the previous one.
        val sneaky = current.absolutePath + "/../gen_2/a"
        assertEquals("", BridgeCoordinator.artworkLocalPathFor(sneaky, "p", 3, roots, null, null))
        // Plugin ids never share (or escape) a directory.
        assertFalse(BridgeCoordinator.safePluginDirName("p") == BridgeCoordinator.safePluginDirName("q"))
        assertFalse(BridgeCoordinator.safePluginDirName("../x").contains("/"))

        // Purging deletes strictly older generations only (never current or newer).
        val newer = BridgeCoordinator.artworkGenDir(cache, "p", 4).apply { mkdirs() }
        val freshNew = File(newer, "c").apply { writeText("png") }
        BridgeCoordinator.purgeOtherGens(cache, "p", 3)
        assertFalse(stale.exists())
        assertTrue(mine.exists())
        assertTrue(freshNew.exists())
        assertTrue(foreign.exists())
        root.deleteRecursively()
    }

    @Test
    fun artworkDownscalePlanCapsOversizedCoversAndPreservesAspect() {
        assertEquals(null, ArtworkCachePaths.computeDownscalePlan(96, 96, 96))
        assertEquals(null, ArtworkCachePaths.computeDownscalePlan(64, 48, 96))
        assertEquals(null, ArtworkCachePaths.computeDownscalePlan(0, 100, 96))
        assertEquals(null, ArtworkCachePaths.computeDownscalePlan(100, 100, 0))

        // 3000x3000 thumbnail -> sample=16 (decoded 187px), scaled 96x96
        assertEquals(
            ArtworkCachePaths.DownscalePlan(inSampleSize = 16, dstWidth = 96, dstHeight = 96),
            ArtworkCachePaths.computeDownscalePlan(3000, 3000, 96),
        )
        // 1080x1080 NowPlaying cover -> sample=2 (decoded 540px), scaled 480x480
        assertEquals(
            ArtworkCachePaths.DownscalePlan(inSampleSize = 2, dstWidth = 480, dstHeight = 480),
            ArtworkCachePaths.computeDownscalePlan(1080, 1080, 480),
        )
        // Wide landscape banner 1600x800 -> sample=8 (decoded 200x100 exact), scaled 200x100
        assertEquals(
            ArtworkCachePaths.DownscalePlan(inSampleSize = 8, dstWidth = 200, dstHeight = 100),
            ArtworkCachePaths.computeDownscalePlan(1600, 800, 200),
        )
        // Tall portrait 600x1200 -> sample=4 (decoded 150x300 exact), scaled 150x300
        assertEquals(
            ArtworkCachePaths.DownscalePlan(inSampleSize = 4, dstWidth = 150, dstHeight = 300),
            ArtworkCachePaths.computeDownscalePlan(600, 1200, 300),
        )
    }

    // ---- marketplace avatars vs plugin artwork ----

    @Test
    fun marketplaceArtworkUsesHttpsClientAndRejectsPlainHttp() {
        for (ok in listOf(
            "https://avatars.githubusercontent.com/u/1",
            "https://edgeone.gh-proxy.org/https://avatars.githubusercontent.com/u/1",
            "https://cdn.gh-proxy.com/avatar.png",
        )) {
            assertSame(ok, HeadersStay.marketplaceArtworkClient, ArtworkResolver.artworkClientFor("", ok.toHttpUrl()))
        }
        for (bad in listOf(
            "http://avatars.githubusercontent.com/u/1",
            "http://edgeone.gh-proxy.org/https://avatars.githubusercontent.com/u/1",
        )) {
            assertNull(bad, ArtworkResolver.artworkClientFor("", bad.toHttpUrl()))
        }
    }

    @Test
    fun pluginArtworkIsNotRestricted() {
        prefs.values["githubMirror"] = "https://edgeone.gh-proxy.org/"
        for (u in listOf(
            "http://192.168.1.1/cover.jpg",
            "https://evil.example/a.png",
            "http://music.example.com/cover.jpg",
            "https://avatars.githubusercontent.com/u/1",
        )) {
            assertSame(u, HeadersStay.client, ArtworkResolver.artworkClientFor("p", u.toHttpUrl()))
        }
    }

    @Test
    fun rememberedCoverThatVanishedIsForgotten() {
        val f = cover("art-p", 0)
        BridgeCoordinator.rememberArtwork("art-p", "k1", f.absolutePath)
        assertEquals(f.absolutePath, BridgeCoordinator.cachedArtwork("art-p", "k1"))
        // Android's "Clear cache": the file is gone, the memo must not answer it.
        assertTrue(f.delete())
        assertNull(BridgeCoordinator.cachedArtwork("art-p", "k1"))
        assertNull(BridgeCoordinator.rememberedArtwork("art-p", "k1"))
        // An empty file is no cover either.
        val empty = File(f.parentFile, "empty").apply { writeText("") }
        BridgeCoordinator.rememberArtwork("art-p", "k2", empty.absolutePath)
        assertNull(BridgeCoordinator.cachedArtwork("art-p", "k2"))
        assertNull(BridgeCoordinator.cachedArtwork("art-p", "missing"))
    }

    // ---- adaptive limits, artwork sizes and the in-memory path map ----

    @Test
    fun adaptiveMemoryLimitFollowsDeviceRam() {
        val mib = 1024L * 1024L
        val gib = 1024L * mib
        assertEquals(64L * mib, BridgeCoordinator.adaptiveMemoryLimitBytes(0L))
        assertEquals(64L * mib, BridgeCoordinator.adaptiveMemoryLimitBytes(2L * gib))
        assertEquals(64L * mib, BridgeCoordinator.adaptiveMemoryLimitBytes(3L * gib - 1L))
        assertEquals(128L * mib, BridgeCoordinator.adaptiveMemoryLimitBytes(3L * gib))
        assertEquals(128L * mib, BridgeCoordinator.adaptiveMemoryLimitBytes(6L * gib - 1L))
        assertEquals(256L * mib, BridgeCoordinator.adaptiveMemoryLimitBytes(6L * gib))
        assertEquals(256L * mib, BridgeCoordinator.adaptiveMemoryLimitBytes(16L * gib))
    }

    @Test
    fun adaptiveArtworkSizeAndBuckets() {
        assertEquals(480, BridgeCoordinator.adaptiveArtworkMaxPx(isLowRam = true, sdkInt = 36))
        assertEquals(480, BridgeCoordinator.adaptiveArtworkMaxPx(isLowRam = false, sdkInt = 24))
        assertEquals(480, BridgeCoordinator.adaptiveArtworkMaxPx(isLowRam = false, sdkInt = 27))
        assertEquals(1200, BridgeCoordinator.adaptiveArtworkMaxPx(isLowRam = false, sdkInt = 28))

        val b = BridgeCoordinator::artworkBucketPx
        assertEquals(1200, b(0L, 1200))
        assertEquals(1200, b(-5L, 1200))
        assertEquals(128, b(1L, 1200))
        assertEquals(128, b(128L, 1200))
        // Near-identical row sizes share one bucket (one cached cover).
        assertEquals(256, b(150L, 1200))
        assertEquals(256, b(240L, 1200))
        assertEquals(384, b(300L, 1200))
        assertEquals(512, b(512L, 1200))
        assertEquals(768, b(600L, 1200))
        assertEquals(1200, b(900L, 1200))
        assertEquals(1200, b(4096L, 1200))
        // Capped by the device's maximum.
        assertEquals(480, b(600L, 480))
        assertEquals(480, b(0L, 480))
        assertEquals(384, b(300L, 480))
    }

    @Test
    fun artworkPathMapIsPerPluginCappedAndForgottenOnIdentityChange() {
        BridgeCoordinator.forgetArtwork("memo-p")
        BridgeCoordinator.forgetArtwork("memo-q")
        BridgeCoordinator.rememberArtwork("memo-p", "1|256|https://a/x.jpg", "/cache/p1")
        BridgeCoordinator.rememberArtwork("memo-q", "1|256|https://a/x.jpg", "/cache/q1")
        assertEquals("/cache/p1", BridgeCoordinator.rememberedArtwork("memo-p", "1|256|https://a/x.jpg"))
        assertNull(BridgeCoordinator.rememberedArtwork("memo-p", "2|256|https://a/x.jpg"))
        assertNull(BridgeCoordinator.rememberedArtwork("memo-p", "1|512|https://a/x.jpg"))
        // An identity change forgets only that plugin's covers.
        BridgeCoordinator.forgetArtwork("memo-p")
        assertNull(BridgeCoordinator.rememberedArtwork("memo-p", "1|256|https://a/x.jpg"))
        assertEquals("/cache/q1", BridgeCoordinator.rememberedArtwork("memo-q", "1|256|https://a/x.jpg"))
        // Bounded: past 512 entries the map starts over.
        for (i in 0 until 512) BridgeCoordinator.rememberArtwork("memo-p", "1|256|u$i", "/c/$i")
        assertEquals("/c/0", BridgeCoordinator.rememberedArtwork("memo-p", "1|256|u0"))
        BridgeCoordinator.rememberArtwork("memo-p", "1|256|u512", "/c/512")
        assertNull(BridgeCoordinator.rememberedArtwork("memo-p", "1|256|u0"))
        assertEquals("/c/512", BridgeCoordinator.rememberedArtwork("memo-p", "1|256|u512"))
        BridgeCoordinator.forgetArtwork("memo-p")
        BridgeCoordinator.forgetArtwork("memo-q")
    }
}
