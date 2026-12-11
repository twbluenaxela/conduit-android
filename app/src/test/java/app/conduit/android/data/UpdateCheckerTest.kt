package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    // -- Version compare ----------------------------------------------------

    @Test
    fun `equal versions compare equal, with or without the v`() {
        assertEquals(0, UpdateVersions.compare("0.1.2", "0.1.2"))
        assertEquals(0, UpdateVersions.compare("v0.1.2", "0.1.2"))
        assertEquals(0, UpdateVersions.compare("V0.1.2", "0.1.2"))
        assertEquals(0, UpdateVersions.compare("0.1", "0.1.0"))
        assertEquals(0, UpdateVersions.compare("v0.2.0-beta.1", "0.2.0"))
    }

    @Test
    fun `newer and older versions order numerically, not lexically`() {
        assertTrue(UpdateVersions.isNewer("0.1.3", "0.1.2"))
        assertTrue(UpdateVersions.isNewer("v0.10.0", "0.9.9"))
        assertTrue(UpdateVersions.isNewer("1.0", "0.9.9"))
        assertFalse(UpdateVersions.isNewer("0.1.2", "0.1.3"))
        assertFalse(UpdateVersions.isNewer("0.1.2", "0.1.2"))
        assertTrue(UpdateVersions.compare("0.2.0", "0.1.9")!! > 0)
        assertTrue(UpdateVersions.compare("0.1.9", "0.2.0")!! < 0)
    }

    @Test
    fun `unparsable versions never compare and are never newer`() {
        for (raw in listOf("", " ", "v", "abc", "0..1", ".1", "x.y.z")) {
            assertNull("parse($raw)", UpdateVersions.parse(raw))
            assertNull("compare($raw)", UpdateVersions.compare(raw, "0.1.2"))
            assertNull("compare(reversed)", UpdateVersions.compare("0.1.2", raw))
            assertFalse(UpdateVersions.isNewer(raw, "0.1.2"))
            assertFalse(UpdateVersions.isNewer("0.1.2", raw))
        }
        assertNull(UpdateVersions.parse(null))
        assertFalse(UpdateVersions.isNewer(null, "0.1.2"))
    }

    @Test
    fun `a suffixed core still parses at its numeric core`() {
        assertEquals(listOf(0L, 2L, 0L), UpdateVersions.parse("v0.2.0-beta.1"))
        assertEquals(listOf(1L, 0L, 0L), UpdateVersions.parse("1.0.0+build5"))
        assertEquals("0.2.0-beta.1", UpdateVersions.displayVersion("v0.2.0-beta.1"))
        assertEquals("0.1.2", UpdateVersions.displayVersion("0.1.2"))
    }

    // -- Release selection ----------------------------------------------------

    private fun release(
        tag: String,
        prerelease: Boolean = false,
        draft: Boolean = false,
        publishedAt: String? = null,
        assets: List<UpdateAsset> = listOf(
            UpdateAsset("conduit-android-$tag.apk", "https://example.com/$tag.apk", 42L),
        ),
    ) = GithubRelease(tag = tag, prerelease = prerelease, draft = draft, publishedAt = publishedAt, assets = assets)

    @Test
    fun `stable takes the newest stable release, skipping a newer prerelease`() {
        val candidate = GithubReleases.selectCandidate(
            releases = listOf(
                release("v0.3.0", prerelease = true),
                release("v0.2.0"),
                release("v0.1.5"),
            ),
            channel = UpdateChannel.STABLE,
            currentVersion = "0.1.2",
        )
        assertEquals("0.2.0", candidate?.version)
        assertEquals(false, candidate?.prerelease)
    }

    @Test
    fun `pre-release takes the newest release including prereleases`() {
        val candidate = GithubReleases.selectCandidate(
            releases = listOf(
                release("v0.2.0"),
                release("v0.3.0", prerelease = true),
                release("v0.1.5"),
            ),
            channel = UpdateChannel.PRE_RELEASE,
            currentVersion = "0.1.2",
        )
        assertEquals("0.3.0", candidate?.version)
        assertEquals(true, candidate?.prerelease)
    }

    @Test
    fun `drafts never count, on either channel`() {
        val releases = listOf(release("v9.9.9", draft = true), release("v0.2.0"))
        assertEquals(
            "0.2.0",
            GithubReleases.selectCandidate(releases, UpdateChannel.PRE_RELEASE, "0.1.2")?.version,
        )
        assertNull(
            GithubReleases.selectCandidate(
                listOf(release("v9.9.9", draft = true)),
                UpdateChannel.PRE_RELEASE,
                "0.1.2",
            ),
        )
    }

    @Test
    fun `nothing newer, equal, older or unparsable is offered`() {
        val releases = listOf(release("v0.1.2"), release("v0.1.1"), release("not-a-version"))
        assertNull(GithubReleases.selectCandidate(releases, UpdateChannel.STABLE, "0.1.2"))
        assertNull(GithubReleases.selectCandidate(releases, UpdateChannel.PRE_RELEASE, "0.1.2"))
        assertNull(GithubReleases.selectCandidate(emptyList(), UpdateChannel.STABLE, "0.1.2"))
    }

    @Test
    fun `list order does not decide, the version does`() {
        val candidate = GithubReleases.selectCandidate(
            releases = listOf(release("v0.1.5"), release("v0.2.0"), release("v0.1.9")),
            channel = UpdateChannel.STABLE,
            currentVersion = "0.1.2",
        )
        assertEquals("0.2.0", candidate?.version)
    }

    @Test
    fun `the conduit-android apk wins over any other apk, and the aab never does`() {
        val assets = listOf(
            UpdateAsset("other.apk", "https://example.com/other.apk"),
            UpdateAsset("conduit-android-v0.2.0.aab", "https://example.com/app.aab"),
            UpdateAsset("conduit-android-v0.2.0.apk", "https://example.com/conduit.apk"),
        )
        assertEquals("conduit-android-v0.2.0.apk", GithubReleases.pickAsset(assets)?.name)

        val candidate = GithubReleases.selectCandidate(
            releases = listOf(release("v0.2.0", assets = assets)),
            channel = UpdateChannel.STABLE,
            currentVersion = "0.1.2",
        )
        assertEquals("conduit-android-v0.2.0.apk", candidate?.assetName)
    }

    @Test
    fun `without a conduit-android apk the first apk is used, and an aab-only release is skipped`() {
        val fallback = GithubReleases.pickAsset(
            listOf(
                UpdateAsset("notes.txt", "https://example.com/notes.txt"),
                UpdateAsset("app-release.apk", "https://example.com/app.apk"),
            ),
        )
        assertEquals("app-release.apk", fallback?.name)

        val candidate = GithubReleases.selectCandidate(
            releases = listOf(
                release("v0.3.0", assets = listOf(UpdateAsset("app.aab", "https://example.com/app.aab"))),
                release("v0.2.0"),
            ),
            channel = UpdateChannel.STABLE,
            currentVersion = "0.1.2",
        )
        assertEquals("0.2.0", candidate?.version)
    }

    @Test
    fun `plain http and empty download urls never qualify`() {
        assertNull(
            GithubReleases.pickAsset(
                listOf(UpdateAsset("conduit-android.apk", "http://example.com/app.apk")),
            ),
        )
        assertNull(GithubReleases.pickAsset(listOf(UpdateAsset("conduit-android.apk", ""))))
    }

    @Test
    fun `release JSON parses and feeds selection`() {
        val body = """
            [
              {
                "tag_name": "v0.3.0",
                "prerelease": true,
                "draft": false,
                "published_at": "2026-01-03T00:00:00Z",
                "assets": [
                  {"name": "conduit-android-v0.3.0.aab", "browser_download_url": "https://example.com/app.aab", "size": 10},
                  {"name": "conduit-android-v0.3.0.apk", "browser_download_url": "https://example.com/app.apk", "size": 99}
                ],
                "totally_unknown": {"nested": true}
              },
              {
                "tag_name": "v0.2.0",
                "assets": [
                  {"name": "conduit-android-v0.2.0.apk", "browser_download_url": "https://example.com/old.apk"}
                ]
              }
            ]
        """.trimIndent()

        val releases = GithubReleases.parse(body)
        assertEquals(2, releases.size)
        assertEquals(true, releases[0].prerelease)
        assertEquals(false, releases[1].prerelease)
        assertEquals(99L, releases[0].assets[1].sizeBytes)

        val stable = GithubReleases.selectCandidate(releases, UpdateChannel.STABLE, "0.1.2")
        assertEquals("0.2.0", stable?.version)
        assertEquals("https://example.com/old.apk", stable?.downloadUrl)

        val preview = GithubReleases.selectCandidate(releases, UpdateChannel.PRE_RELEASE, "0.1.2")
        assertEquals("0.3.0", preview?.version)
        assertEquals(99L, preview?.sizeBytes)
    }

    // -- Throttle -------------------------------------------------------------

    @Test
    fun `a check is due when never checked, and again after the throttle, not before`() {
        val now = 1_700_000_000_000L
        assertTrue(UpdatePolicy.isCheckDue(0L, now))
        assertFalse(UpdatePolicy.isCheckDue(now, now))
        assertFalse(UpdatePolicy.isCheckDue(now - UpdatePolicy.CHECK_THROTTLE_MS + 1, now))
        assertTrue(UpdatePolicy.isCheckDue(now - UpdatePolicy.CHECK_THROTTLE_MS, now))
        assertTrue(UpdatePolicy.isCheckDue(now - UpdatePolicy.CHECK_THROTTLE_MS - 1, now))
        // A clock that moved backwards: not due, rather than a check storm.
        assertFalse(UpdatePolicy.isCheckDue(now + 60_000L, now))
    }

    // -- Network policy ---------------------------------------------------------

    @Test
    fun `auto download needs auto-update on, an unrestricted network, and unmetered when Wi-Fi only`() {
        // Everything permissive.
        assertTrue(UpdatePolicy.shouldAutoDownload(true, true, unmetered = true, restrictedNetwork = false))
        assertTrue(UpdatePolicy.shouldAutoDownload(true, false, unmetered = true, restrictedNetwork = false))
        assertTrue(UpdatePolicy.shouldAutoDownload(true, false, unmetered = false, restrictedNetwork = false))
        // Auto-update off.
        assertFalse(UpdatePolicy.shouldAutoDownload(false, true, unmetered = true, restrictedNetwork = false))
        assertFalse(UpdatePolicy.shouldAutoDownload(false, false, unmetered = true, restrictedNetwork = false))
        // Wi-Fi only on a metered network.
        assertFalse(UpdatePolicy.shouldAutoDownload(true, true, unmetered = false, restrictedNetwork = false))
        // Data Saver holding the app back wins over everything else.
        assertFalse(UpdatePolicy.shouldAutoDownload(true, true, unmetered = true, restrictedNetwork = true))
        assertFalse(UpdatePolicy.shouldAutoDownload(true, false, unmetered = true, restrictedNetwork = true))
        assertFalse(UpdatePolicy.shouldAutoDownload(true, false, unmetered = false, restrictedNetwork = true))
    }

    // -- Preferences --------------------------------------------------------------

    @Test
    fun `defaults are auto-update on, Wi-Fi only on, and the stable channel`() {
        val prefs = UpdatePrefs(MemoryUpdatePrefStore())
        assertTrue(prefs.autoUpdateEnabled)
        assertTrue(prefs.wifiOnly)
        assertEquals(UpdateChannel.STABLE, prefs.channel)
        assertEquals(0L, prefs.lastCheckMillis)
        assertNull(prefs.seenCandidate)
        assertNull(prefs.downloadedFileName)
    }

    @Test
    fun `settings round-trip through the store`() {
        val store = MemoryUpdatePrefStore()
        val prefs = UpdatePrefs(store)
        prefs.autoUpdateEnabled = false
        prefs.wifiOnly = false
        prefs.channel = UpdateChannel.PRE_RELEASE
        prefs.lastCheckMillis = 123_456L
        prefs.downloadedFileName = "conduit-android-v0.2.0.apk"

        val reread = UpdatePrefs(store)
        assertFalse(reread.autoUpdateEnabled)
        assertFalse(reread.wifiOnly)
        assertEquals(UpdateChannel.PRE_RELEASE, reread.channel)
        assertEquals(123_456L, reread.lastCheckMillis)
        assertEquals("conduit-android-v0.2.0.apk", reread.downloadedFileName)

        assertEquals(UpdateChannel.STABLE, UpdateChannel.fromKey("nope"))
        assertEquals(UpdateChannel.STABLE, UpdateChannel.fromKey(null))
    }

    @Test
    fun `the seen candidate round-trips and clears`() {
        val store = MemoryUpdatePrefStore()
        val prefs = UpdatePrefs(store)
        val candidate = UpdateCandidate(
            version = "0.3.0",
            tag = "v0.3.0",
            assetName = "conduit-android-v0.3.0.apk",
            downloadUrl = "https://example.com/app.apk",
            sizeBytes = 777L,
            prerelease = true,
        )
        prefs.seenCandidate = candidate
        assertEquals(candidate, UpdatePrefs(store).seenCandidate)

        prefs.seenCandidate = null
        assertNull(UpdatePrefs(store).seenCandidate)
    }
}
