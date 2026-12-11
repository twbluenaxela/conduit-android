package app.conduit.android.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Which GitHub releases this phone looks at (Settings > App updates). */
enum class UpdateChannel(val key: String, private val titleEn: String) {
    STABLE("stable", "Stable"),
    PRE_RELEASE("pre-release", "Pre-release");

    val title: String get() = tr(titleEn)

    companion object {
        fun fromKey(key: String?): UpdateChannel = entries.firstOrNull { it.key == key } ?: STABLE
    }
}

/** One downloadable file on a GitHub release. */
data class UpdateAsset(val name: String, val downloadUrl: String, val sizeBytes: Long = 0L)

/** A GitHub release, reduced to what an update needs. */
data class GithubRelease(
    val tag: String,
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    val publishedAt: String? = null,
    val assets: List<UpdateAsset> = emptyList(),
)

/** A newer release this phone can install: its version and its APK. */
data class UpdateCandidate(
    val version: String,
    val tag: String,
    val assetName: String,
    val downloadUrl: String,
    val sizeBytes: Long = 0L,
    val prerelease: Boolean = false,
)

@Serializable
private data class GithubAssetDto(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0L,
)

@Serializable
private data class GithubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    @SerialName("published_at") val publishedAt: String? = null,
    val assets: List<GithubAssetDto> = emptyList(),
)

/** The wire shape of `GET /repos/{owner}/{repo}/releases`, and how releases are picked from it. */
object GithubReleases {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(body: String): List<GithubRelease> =
        json.decodeFromString(ListSerializer(GithubReleaseDto.serializer()), body).map { dto ->
            GithubRelease(
                tag = dto.tagName,
                prerelease = dto.prerelease,
                draft = dto.draft,
                publishedAt = dto.publishedAt,
                assets = dto.assets.map { UpdateAsset(it.name, it.browserDownloadUrl, it.size) },
            )
        }

    /**
     * The release to offer: the newest version above [currentVersion] on [channel]
     * that carries an installable APK. Stable skips prereleases and drafts; the
     * pre-release channel takes the newest of everything but drafts. Releases are
     * ranked by parsed version, then by publication time, never by list order
     * alone. Null when nothing newer (or nothing parseable) is on offer.
     */
    fun selectCandidate(
        releases: List<GithubRelease>,
        channel: UpdateChannel,
        currentVersion: String,
    ): UpdateCandidate? {
        val eligible = releases.filter { release ->
            !release.draft &&
                (channel == UpdateChannel.PRE_RELEASE || !release.prerelease) &&
                UpdateVersions.isNewer(release.tag, currentVersion)
        }
        val ranked = eligible.sortedWith { a, b ->
            val byVersion = UpdateVersions.compare(b.tag, a.tag) ?: 0
            if (byVersion != 0) byVersion else b.publishedAt.orEmpty().compareTo(a.publishedAt.orEmpty())
        }
        for (release in ranked) {
            val asset = pickAsset(release.assets) ?: continue
            return UpdateCandidate(
                version = UpdateVersions.displayVersion(release.tag),
                tag = release.tag,
                assetName = asset.name,
                downloadUrl = asset.downloadUrl,
                sizeBytes = asset.sizeBytes,
                prerelease = release.prerelease,
            )
        }
        return null
    }

    /**
     * The APK asset of a release: `conduit-android-*.apk` when there is one (never
     * the `.aab`, which is not installable), else the first `.apk`. Only HTTPS
     * download URLs qualify, so a tampered listing cannot aim the phone at plain
     * HTTP.
     */
    fun pickAsset(assets: List<UpdateAsset>): UpdateAsset? {
        val apks = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) &&
                it.downloadUrl.startsWith("https://", ignoreCase = true)
        }
        return apks.firstOrNull { it.name.startsWith("conduit-android-", ignoreCase = true) }
            ?: apks.firstOrNull()
    }
}

/** Semver-ish numeric versions: `v1.2.3`, `1.2`, `0.2.9-beta.1` parse; anything else does not. */
object UpdateVersions {
    /** The numeric core of [raw] (`v0.1.2` -> [0, 1, 2]), trimmed at any `-`/`+` suffix; null when unparsable. */
    fun parse(raw: String?): List<Long>? {
        val core = raw?.trim()
            ?.removePrefix("v")
            ?.removePrefix("V")
            ?.substringBefore('-')
            ?.substringBefore('+')
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val parts = core.split('.').map { part ->
            val digits = part.takeWhile { it.isDigit() }
            if (digits.isEmpty()) return null
            digits.toLongOrNull() ?: return null
        }
        return parts.takeIf { it.isNotEmpty() }
    }

    /** [candidate] against [current], zero-padded: negative, zero or positive; null when either does not parse. */
    fun compare(candidate: String?, current: String?): Int? {
        val a = parse(candidate) ?: return null
        val b = parse(current) ?: return null
        val length = maxOf(a.size, b.size)
        for (i in 0 until length) {
            val diff = (a.getOrElse(i) { 0L } - b.getOrElse(i) { 0L }).coerceIn(-1L, 1L)
            if (diff != 0L) return diff.toInt()
        }
        return 0
    }

    fun isNewer(candidate: String?, current: String?): Boolean = (compare(candidate, current) ?: -1) > 0

    /** A tag as shown to the person: the leading `v` dropped, the rest as published. */
    fun displayVersion(tag: String?): String =
        tag?.trim()?.removePrefix("v")?.removePrefix("V")?.takeIf { it.isNotEmpty() } ?: tag?.trim().orEmpty()
}

/** The update network policy, in one place so it can be tested without a phone. */
object UpdatePolicy {
    const val CHECK_THROTTLE_MS = 24L * 60L * 60L * 1000L

    /** Whether a background check is due: never checked, or at least the throttle ago. A future stamp (clock moved) is not due. */
    fun isCheckDue(lastCheckMillis: Long, nowMillis: Long, throttleMillis: Long = CHECK_THROTTLE_MS): Boolean =
        lastCheckMillis <= 0L || nowMillis - lastCheckMillis >= throttleMillis

    /**
     * Whether an automatic download may start: auto-update on, no restricted
     * network (Data Saver), and — when Wi-Fi only is on — an unmetered network.
     * Manual downloads are the person's own tap and never consult this.
     */
    fun shouldAutoDownload(
        autoUpdateEnabled: Boolean,
        wifiOnly: Boolean,
        unmetered: Boolean,
        restrictedNetwork: Boolean,
    ): Boolean {
        if (!autoUpdateEnabled || restrictedNetwork) return false
        return !wifiOnly || unmetered
    }
}

/** A tiny string store, so the preferences below run on the JVM without Android. */
interface UpdatePrefStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

class SharedPreferencesUpdatePrefStore(private val prefs: SharedPreferences) : UpdatePrefStore {
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
}

class MemoryUpdatePrefStore : UpdatePrefStore {
    private val map = HashMap<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

/**
 * This phone's update settings and the version it last saw (Settings > App
 * updates). Plain preferences: none is a secret, and each applies to this
 * device only. The seen candidate is kept so the Settings banner can show
 * without a network round trip.
 */
class UpdatePrefs(private val store: UpdatePrefStore) {

    constructor(context: Context) : this(
        SharedPreferencesUpdatePrefStore(
            context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE),
        ),
    )

    /** Download new versions in the background when the network policy allows (on by default). */
    var autoUpdateEnabled: Boolean
        get() = store.get(KEY_AUTO) != "0"
        set(value) = store.put(KEY_AUTO, if (value) null else "0")

    /** Automatic downloads only on unmetered networks (on by default). */
    var wifiOnly: Boolean
        get() = store.get(KEY_WIFI_ONLY) != "0"
        set(value) = store.put(KEY_WIFI_ONLY, if (value) null else "0")

    /** Stable releases only, until the person chooses pre-releases. */
    var channel: UpdateChannel
        get() = UpdateChannel.fromKey(store.get(KEY_CHANNEL))
        set(value) = store.put(KEY_CHANNEL, value.key)

    /** When releases were last fetched, epoch millis; 0 is never. */
    var lastCheckMillis: Long
        get() = store.get(KEY_LAST_CHECK)?.toLongOrNull() ?: 0L
        set(value) = store.put(KEY_LAST_CHECK, value.toString())

    /** The downloaded APK's file name inside the updates cache folder, when one waits to install. */
    var downloadedFileName: String?
        get() = store.get(KEY_DOWNLOADED)?.takeIf { it.isNotBlank() }
        set(value) = store.put(KEY_DOWNLOADED, value)

    /** The candidate the last successful check saw, or null when up to date. */
    var seenCandidate: UpdateCandidate?
        get() {
            val version = store.get(KEY_SEEN_VERSION)?.takeIf { it.isNotBlank() } ?: return null
            val url = store.get(KEY_SEEN_URL)?.takeIf { it.isNotBlank() } ?: return null
            return UpdateCandidate(
                version = version,
                tag = store.get(KEY_SEEN_TAG)?.takeIf { it.isNotBlank() } ?: version,
                assetName = store.get(KEY_SEEN_ASSET).orEmpty(),
                downloadUrl = url,
                sizeBytes = store.get(KEY_SEEN_SIZE)?.toLongOrNull() ?: 0L,
                prerelease = store.get(KEY_SEEN_PRERELEASE) == "1",
            )
        }
        set(value) {
            if (value == null) {
                listOf(
                    KEY_SEEN_VERSION, KEY_SEEN_TAG, KEY_SEEN_URL,
                    KEY_SEEN_ASSET, KEY_SEEN_SIZE, KEY_SEEN_PRERELEASE,
                ).forEach { store.put(it, null) }
            } else {
                store.put(KEY_SEEN_VERSION, value.version)
                store.put(KEY_SEEN_TAG, value.tag)
                store.put(KEY_SEEN_URL, value.downloadUrl)
                store.put(KEY_SEEN_ASSET, value.assetName)
                store.put(KEY_SEEN_SIZE, value.sizeBytes.toString())
                store.put(KEY_SEEN_PRERELEASE, if (value.prerelease) "1" else null)
            }
        }

    companion object {
        const val FILE = "conduit_updates"
        private const val KEY_AUTO = "autoUpdateEnabled"
        private const val KEY_WIFI_ONLY = "wifiOnly"
        private const val KEY_CHANNEL = "channel"
        private const val KEY_LAST_CHECK = "lastCheckMillis"
        private const val KEY_DOWNLOADED = "downloadedFileName"
        private const val KEY_SEEN_VERSION = "seen.version"
        private const val KEY_SEEN_TAG = "seen.tag"
        private const val KEY_SEEN_URL = "seen.downloadUrl"
        private const val KEY_SEEN_ASSET = "seen.assetName"
        private const val KEY_SEEN_SIZE = "seen.sizeBytes"
        private const val KEY_SEEN_PRERELEASE = "seen.prerelease"
    }
}

/** What the update checker is doing, for Settings to draw. */
enum class UpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    DOWNLOADED,
    FAILED_CHECK,
    FAILED_DOWNLOAD,
}

/** The checker state Settings draws: settings, the seen candidate and any download in flight. */
data class UpdateUiState(
    val autoUpdateEnabled: Boolean = true,
    val wifiOnly: Boolean = true,
    val channel: UpdateChannel = UpdateChannel.STABLE,
    val lastCheckMillis: Long = 0L,
    val candidate: UpdateCandidate? = null,
    val downloadedFileName: String? = null,
    val status: UpdateStatus = UpdateStatus.IDLE,
    val currentVersion: String = "",
    /** 0..1 while downloading; -1 while the size is unknown. */
    val downloadFraction: Float = -1f,
) {
    val checking: Boolean get() = status == UpdateStatus.CHECKING
    val downloading: Boolean get() = status == UpdateStatus.DOWNLOADING
}

/**
 * Checks GitHub Releases for a newer Conduit, downloads its APK in the
 * background when the policy allows, and hands it to the system installer.
 *
 * A dedicated OkHttp client on purpose: the app's shared client carries the
 * dashboard's Cloudflare Access interceptor, which must never send this
 * phone's dashboard headers to GitHub, and its zero read-timeout suits the
 * socket, not a file download. Nothing here needs auth. HTTPS only, and the
 * install itself is fenced by Android's same-signature rule: a build signed
 * with another key simply will not install over this one.
 */
class UpdateChecker(
    context: Context,
    val prefs: UpdatePrefs = UpdatePrefs(context),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO),
) {
    private val appContext = context.applicationContext

    private val _state = MutableStateFlow(
        UpdateUiState(
            autoUpdateEnabled = prefs.autoUpdateEnabled,
            wifiOnly = prefs.wifiOnly,
            channel = prefs.channel,
            lastCheckMillis = prefs.lastCheckMillis,
            candidate = prefs.seenCandidate?.takeIf { candidate ->
                UpdateVersions.isNewer(candidate.tag, currentVersion())
            },
            downloadedFileName = prefs.seenCandidate?.takeIf { candidate ->
                UpdateVersions.isNewer(candidate.tag, currentVersion())
            }?.let { prefs.downloadedFileName },
            currentVersion = currentVersion(),
        ),
    )
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private val busy = AtomicBoolean(false)

    /** The running app's version (`PackageInfo.versionName`), or "" when the package manager cannot say. */
    fun currentVersion(): String = try {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName.orEmpty()
    } catch (t: Throwable) {
        ""
    }

    // -- Settings -----------------------------------------------------------

    fun setAutoUpdateEnabled(enabled: Boolean) {
        prefs.autoUpdateEnabled = enabled
        _state.update { it.copy(autoUpdateEnabled = enabled) }
        if (enabled) maybeAutoDownloadNow()
    }

    fun setWifiOnly(wifiOnly: Boolean) {
        prefs.wifiOnly = wifiOnly
        _state.update { it.copy(wifiOnly = wifiOnly) }
    }

    fun setChannel(channel: UpdateChannel) {
        prefs.channel = channel
        _state.update { it.copy(channel = channel) }
    }

    // -- Checking -----------------------------------------------------------

    /** App-open entry point, launched on a long-lived scope: a throttled check, then maybe a download. */
    fun checkOnOpen(scope: CoroutineScope) {
        scope.launch { check(force = false) }
    }

    /** Channel changes and re-enabling auto-update try the download straight away (policy still applies). */
    fun maybeAutoDownloadNow() {
        val candidate = _state.value.candidate ?: return
        if (downloadedPath(candidate) != null) return
        if (!networkAllowsAutoDownload()) return
        downloadNow(candidate)
    }

    /**
     * Fetch the releases and store what was seen. A manual check (the Settings
     * button) bypasses the 24h throttle; an app-open check respects it. The
     * metadata fetch itself is tiny and runs even on a metered network — only
     * the APK download is gated by the network policy. A successful check that
     * finds nothing newer clears the banner; a failed one leaves the last seen
     * candidate and timestamp untouched so the next open retries.
     */
    suspend fun check(force: Boolean) {
        if (!busy.compareAndSet(false, true)) return
        try {
            if (!force && !UpdatePolicy.isCheckDue(prefs.lastCheckMillis, nowMillis())) {
                publishIdleFromPrefs()
                return
            }
            _state.update { it.copy(status = UpdateStatus.CHECKING) }
            val releases = withContext(Dispatchers.IO) { fetchReleases() }
            val candidate = GithubReleases.selectCandidate(releases, prefs.channel, currentVersion())
            prefs.lastCheckMillis = nowMillis()
            prefs.seenCandidate = candidate
            if (candidate == null) {
                // Up to date on this channel: a kept APK can no longer be for this install.
                prefs.downloadedFileName = null
                _state.update {
                    it.copy(
                        lastCheckMillis = prefs.lastCheckMillis,
                        candidate = null,
                        currentVersion = currentVersion(),
                        downloadedFileName = null,
                        status = UpdateStatus.UP_TO_DATE,
                    )
                }
                return
            }
            if (prefs.downloadedFileName != null && downloadedPath(candidate) == null) {
                // The kept APK is for some other version now.
                prefs.downloadedFileName = null
            }
            _state.update {
                it.copy(
                    lastCheckMillis = prefs.lastCheckMillis,
                    candidate = candidate,
                    currentVersion = currentVersion(),
                    downloadedFileName = prefs.downloadedFileName,
                    status = when {
                        candidate == null -> UpdateStatus.UP_TO_DATE
                        downloadedPath(candidate) != null -> UpdateStatus.DOWNLOADED
                        else -> UpdateStatus.UPDATE_AVAILABLE
                    },
                )
            }
            if (candidate != null && downloadedPath(candidate) == null && networkAllowsAutoDownload()) {
                downloadLocked(candidate)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            _state.update { it.copy(status = UpdateStatus.FAILED_CHECK) }
        } finally {
            busy.set(false)
        }
    }

    /** Re-reads the downloaded-APK fact from disk (the cache can have been reclaimed). */
    fun refreshDownloaded() {
        val candidate = _state.value.candidate
        if (candidate == null) {
            _state.update { it.copy(downloadedFileName = null) }
            return
        }
        val name = downloadedPath(candidate)?.name
        _state.update {
            it.copy(
                downloadedFileName = name,
                status = when {
                    name != null -> UpdateStatus.DOWNLOADED
                    it.status == UpdateStatus.DOWNLOADED -> UpdateStatus.UPDATE_AVAILABLE
                    else -> it.status
                },
            )
        }
    }

    private fun publishIdleFromPrefs() {
        _state.update {
            it.copy(
                autoUpdateEnabled = prefs.autoUpdateEnabled,
                wifiOnly = prefs.wifiOnly,
                channel = prefs.channel,
                lastCheckMillis = prefs.lastCheckMillis,
                candidate = prefs.seenCandidate?.takeIf { candidate ->
                    UpdateVersions.isNewer(candidate.tag, currentVersion())
                },
                downloadedFileName = prefs.downloadedFileName,
                status = when {
                    prefs.seenCandidate == null -> it.status
                    prefs.downloadedFileName != null -> UpdateStatus.DOWNLOADED
                    else -> UpdateStatus.UPDATE_AVAILABLE
                },
            )
        }
    }

    private fun fetchReleases(): List<GithubRelease> {
        val request = Request.Builder()
            .url(RELEASES_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Conduit-Android")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            require(response.isSuccessful) { "GitHub answered HTTP ${response.code}" }
            val body = response.body?.string() ?: error("GitHub answered with no body")
            return GithubReleases.parse(body)
        }
    }

    // -- Downloading --------------------------------------------------------

    /** Manual download (the person's tap): always allowed, whatever the network policy says. */
    fun downloadNow(candidate: UpdateCandidate) {
        launchDownload(candidate)
    }

    /** The downloaded APK waiting to install, when its file is still on disk. */
    fun downloadedFile(): File? {
        val name = _state.value.downloadedFileName ?: return null
        val file = File(updatesDir(), name)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    /** Installs the downloaded APK (or asks for the install permission first). */
    fun promptInstallDownloaded(): Boolean = downloadedFile()?.let { promptInstall(it) } ?: false

    /** The APK [candidate] names, when its download already finished. */
    fun downloadedPath(candidate: UpdateCandidate): File? {
        val name = prefs.downloadedFileName ?: return null
        val file = File(updatesDir(), name)
        return file.takeIf { it.isFile && it.length() > 0L && it.name == safeFileName(candidate.assetName) }
    }

    private fun launchDownload(candidate: UpdateCandidate) {
        if (!busy.compareAndSet(false, true)) return
        scope.launch {
            try {
                downloadLocked(candidate)
            } finally {
                busy.set(false)
            }
        }
    }

    /**
     * Download [candidate]'s APK to `cacheDir/updates`, posting progress and a
     * completion notification whose tap installs. The caller must hold [busy].
     */
    private suspend fun downloadLocked(candidate: UpdateCandidate) {
        if (downloadedPath(candidate) != null) {
            _state.update { it.copy(status = UpdateStatus.DOWNLOADED, downloadedFileName = prefs.downloadedFileName) }
            return
        }
        _state.update { it.copy(status = UpdateStatus.DOWNLOADING, downloadFraction = -1f) }
        val dir = updatesDir()
        val target = File(dir, safeFileName(candidate.assetName))
        val partial = File(dir, target.name + ".part")
        try {
            val downloaded = withContext(Dispatchers.IO) {
                partial.delete()
                val request = Request.Builder()
                    .url(candidate.downloadUrl)
                    .header("User-Agent", "Conduit-Android")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    require(response.isSuccessful) { "Download answered HTTP ${response.code}" }
                    val body = response.body ?: error("Download answered with no body")
                    val total = body.contentLength().takeIf { it > 0L } ?: candidate.sizeBytes
                    var done = 0L
                    var lastNotified = -1
                    body.byteStream().use { input ->
                        partial.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                done += read
                                val percent = if (total > 0L) (done * 100L / total).toInt() else -1
                                if (percent != lastNotified && percent >= 0) {
                                    lastNotified = percent
                                    _state.update {
                                        it.copy(downloadFraction = if (total > 0L) done.toFloat() / total else -1f)
                                    }
                                    showProgressNotification(candidate, percent)
                                }
                            }
                        }
                    }
                }
                if (!partial.renameTo(target)) {
                    partial.copyTo(target, overwrite = true)
                    partial.delete()
                }
                target
            }
            require(downloaded.isFile && downloaded.length() > 0L) { "Download produced no file" }
            prefs.downloadedFileName = downloaded.name
            _state.update {
                it.copy(
                    status = UpdateStatus.DOWNLOADED,
                    downloadedFileName = downloaded.name,
                    downloadFraction = 1f,
                )
            }
            showCompleteNotification(candidate, downloaded)
        } catch (e: CancellationException) {
            withContext(Dispatchers.IO) { runCatching { partial.delete() } }
            throw e
        } catch (t: Throwable) {
            withContext(Dispatchers.IO) {
                runCatching { partial.delete() }
                runCatching { NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID) }
            }
            _state.update { it.copy(status = UpdateStatus.FAILED_DOWNLOAD, downloadFraction = -1f) }
        }
    }

    private fun updatesDir(): File = File(appContext.cacheDir, "updates").apply { mkdirs() }

    private fun safeFileName(assetName: String): String {
        val cleaned = File(assetName).name.replace(UNSAFE_FILENAME_CHARS, "_")
        val named = cleaned.takeIf { it.isNotBlank() } ?: "conduit-update.apk"
        return if (named.endsWith(".apk", ignoreCase = true)) named else "$named.apk"
    }

    // -- Network policy -----------------------------------------------------

    /** The phone side of [UpdatePolicy.shouldAutoDownload]: Data Saver and the active network's metering. */
    private fun networkAllowsAutoDownload(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val restricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            cm.restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED
        return UpdatePolicy.shouldAutoDownload(
            autoUpdateEnabled = prefs.autoUpdateEnabled,
            wifiOnly = prefs.wifiOnly,
            unmetered = unmetered,
            restrictedNetwork = restricted,
        )
    }

    // -- Installing ---------------------------------------------------------

    /** Whether the system will let this app install the APK it downloaded (Android 8+ asks first). */
    fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || appContext.packageManager.canRequestPackageInstalls()

    /** The system screen where the person allows this app to install apps; null below Android 8. */
    fun installPermissionIntent(): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            .setData(Uri.fromParts("package", appContext.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** The installer's intent for a downloaded APK, over the app's existing FileProvider. */
    fun installIntent(file: File): Intent {
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /**
     * Ask the system installer to install [file]. Without the install
     * permission the person is sent to allow it first, and false comes back so
     * the caller can say so.
     */
    fun promptInstall(file: File): Boolean {
        if (!canInstall()) {
            installPermissionIntent()?.let { runCatching { appContext.startActivity(it) } }
            _state.update { it.copy(status = UpdateStatus.DOWNLOADED) }
            return false
        }
        runCatching { appContext.startActivity(installIntent(file)) }
        return true
    }

    // -- Notifications ------------------------------------------------------

    private fun ensureUpdateChannel() {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_UPDATES) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_UPDATES, tr("App updates"), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = tr("A downloaded app update is ready to install.")
                },
            )
        }
    }

    private fun showProgressNotification(candidate: UpdateCandidate, percent: Int) {
        ensureUpdateChannel()
        val builder = NotificationCompat.Builder(appContext, CHANNEL_UPDATES)
            .setSmallIcon(app.conduit.android.R.drawable.ic_stat_conduit)
            .setContentTitle(trf("Downloading version %s", candidate.version))
            .setContentText(tr("Conduit is downloading its update."))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent, percent < 0)
            .setWhen(System.currentTimeMillis())
        runCatching { NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, builder.build()) }
    }

    private fun showCompleteNotification(candidate: UpdateCandidate, file: File) {
        ensureUpdateChannel()
        val pending = PendingIntent.getActivity(
            appContext,
            NOTIFICATION_ID,
            installIntent(file),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(appContext, CHANNEL_UPDATES)
            .setSmallIcon(app.conduit.android.R.drawable.ic_stat_conduit)
            .setContentTitle(trf("Version %s is ready to install", candidate.version))
            .setContentText(tr("Tap to install the update."))
            .setStyle(NotificationCompat.BigTextStyle().bigText(tr("Tap to install the update.")))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setProgress(0, 0, false)
            .setWhen(System.currentTimeMillis())
        runCatching { NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, builder.build()) }
    }

    companion object {
        const val RELEASES_URL =
            "https://api.github.com/repos/twbluenaxela/conduit-android/releases?per_page=20"
        private const val CHANNEL_UPDATES = "app_updates"
        private const val NOTIFICATION_ID = 610116
        private val UNSAFE_FILENAME_CHARS = Regex("[^A-Za-z0-9._-]")

        /** GitHub only, with timeouts: never the shared client (see the class note). */
        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }
}
