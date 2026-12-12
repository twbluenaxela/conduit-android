package app.conduit.android

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.ChatCache
import app.conduit.android.data.Connection
import app.conduit.android.data.AppLock
import app.conduit.android.data.CredentialStore
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.data.CronPins
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.EncryptedCredentialStore
import app.conduit.android.data.EncryptedRegistryStorage
import app.conduit.android.data.RegistryCredentialStore
import app.conduit.android.data.InstallationId
import app.conduit.android.data.PinnedReplies
import app.conduit.android.data.ReplySpeedSetting
import app.conduit.android.net.CloudflareAccessHolder
import app.conduit.android.net.CloudflareAccessInterceptor
import app.conduit.android.push.DashboardRequest
import app.conduit.android.push.DirectHostPushWatcher
import app.conduit.android.push.DirectPollMemory
import app.conduit.android.push.DirectPushJobService
import app.conduit.android.push.EncryptedPushStore
import app.conduit.android.push.FileSeenStore
import app.conduit.android.push.FirebaseMessagingToken
import app.conduit.android.push.PushNotifier
import app.conduit.android.push.PushPairingClient
import app.conduit.android.push.PushService
import app.conduit.android.push.PushStore
import app.conduit.android.push.RelayClient
import app.conduit.android.push.SeenStore
import app.conduit.android.push.UnifiedPushConnector
import app.conduit.android.calls.IncomingCalls
import app.conduit.android.update.UpdateNotifier
import app.conduit.android.ui.ConduitConnection
import app.conduit.android.ui.ConnectionAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Application: owns one [OkHttpClient] (pingInterval 25s for WebSocket
 * protocol pings, readTimeout 0 for the socket), one [Connection] on an
 * application `CoroutineScope(SupervisorJob() + Dispatchers.Default)`, and
 * [EncryptedCredentialStore].
 */
class ConduitApp : Application() {

    /** Application-lifetime scope. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** One shared OkHttp client. */
    lateinit var httpClient: OkHttpClient
        private set

    /** One Connection. */
    lateinit var connection: Connection
        private set

    /** [ConduitConnection] adapter over [connection]. */
    lateinit var conduitConnection: ConduitConnection
        private set

    /** Encrypted credential persistence (the active dashboard's sign-in). */
    lateinit var credentialStore: CredentialStore
        private set

    /** Every dashboard saved on this phone with its own sign-in. */
    lateinit var dashboardRegistry: DashboardRegistry
        private set

    /** The biometric unlock a saved sign-in can ask for at launch. */
    val appLock = AppLock()

    /** Offline copy of the Chats list and opened chats, in the app cache. */
    lateinit var chatCache: ChatCache
        private set

    /** The push pairing service: relay registration, pairing and encryption keys. */
    lateinit var pushService: PushService
        private set

    /** The push store: pairing keys, the trust facts, and dashboard ids. */
    lateinit var pushStore: PushStore
        private set

    /** The sealed pushes already seen, shared by delivery and the notification's answers. */
    lateinit var pushSeen: SeenStore
        private set

    /** What Settings > Notifications calls to turn notifications on, pair and check. */
    val pushClient: PushPairingClient get() = pushService

    /** Draws a delivered push on the notification channels. */
    lateinit var pushNotifier: PushNotifier
        private set

    /** Direct Connection host poller (foreground loop + JobScheduler background sweep). */
    lateinit var directPushWatcher: DirectHostPushWatcher
        private set

    @Volatile
    private var startedActivities: Int = 0

    /** This phone's voice choices (Settings > Voice). */
    lateinit var voicePrefs: app.conduit.android.voice.VoicePrefs
        private set

    /** Hermes' speech to text and text to speech, over the signed-in dashboard. */
    val voiceBackend: app.conduit.android.data.VoiceBackend by lazy {
        app.conduit.android.data.HermesVoiceApi(
            request = DashboardRequest { method, path, profile, query, body ->
                connection.dashboardPluginRequest(method, path, profile, query, body)
            },
            profile = { connection.savedCredentials()?.profile ?: "default" },
            openSocket = { path, profile, listener -> connection.openAudioSocket(path, profile, listener) },
        )
    }

    /** Gemini Live's credentials, minted by the Hermes host (never held on this phone). */
    val geminiLiveTokens: app.conduit.android.voice.live.GeminiLiveTokenClient by lazy {
        app.conduit.android.voice.live.GeminiLiveTokenClient(
            request = DashboardRequest { method, path, profile, query, body ->
                connection.dashboardPluginRequest(method, path, profile, query, body)
            },
            profile = { connection.savedCredentials()?.profile ?: "default" },
        )
    }

    /** Qwen Live's credentials, from the same plugin's `qwen-live` routes. */
    val qwenLiveTokens: app.conduit.android.voice.live.GeminiLiveTokenClient by lazy {
        app.conduit.android.voice.live.GeminiLiveTokenClient(
            request = DashboardRequest { method, path, profile, query, body ->
                connection.dashboardPluginRequest(method, path, profile, query, body)
            },
            provider = app.conduit.android.voice.live.DirectLiveProvider.Qwen,
            profile = { connection.savedCredentials()?.profile ?: "default" },
        )
    }

    /** Grok Live's host routes (status only: the host relays the socket and holds xAI's sign-in). */
    val grokLiveTokens: app.conduit.android.voice.live.GeminiLiveTokenClient by lazy {
        app.conduit.android.voice.live.GeminiLiveTokenClient(
            request = DashboardRequest { method, path, profile, query, body ->
                connection.dashboardPluginRequest(method, path, profile, query, body)
            },
            provider = app.conduit.android.voice.live.DirectLiveProvider.Grok,
            profile = { connection.savedCredentials()?.profile ?: "default" },
        )
    }

    /** The token client for a live provider. */
    fun liveTokens(provider: app.conduit.android.voice.live.DirectLiveProvider) = when (provider) {
        app.conduit.android.voice.live.DirectLiveProvider.Gemini -> geminiLiveTokens
        app.conduit.android.voice.live.DirectLiveProvider.Qwen -> qwenLiveTokens
        app.conduit.android.voice.live.DirectLiveProvider.Grok -> grokLiveTokens
    }

    /** One connection to the host's Grok Live relay, signed like the speech sockets. */
    suspend fun openGrokRelay(listener: okhttp3.WebSocketListener): okhttp3.WebSocket? =
        connection.openAudioSocket(
            app.conduit.android.voice.live.GrokLiveAdapter.SOCKET_PATH,
            connection.savedCredentials()?.profile ?: "default",
            listener,
        )

    /** Local Live's host routes: the speech server's status, and a new key for it. */
    val localLiveClient: app.conduit.android.voice.live.LocalLiveClient by lazy {
        app.conduit.android.voice.live.LocalLiveClient(
            request = DashboardRequest { method, path, profile, query, body ->
                connection.dashboardPluginRequest(method, path, profile, query, body)
            },
            profile = { connection.savedCredentials()?.profile ?: "default" },
            dashboardBaseURL = { connection.savedCredentials()?.baseUrl },
        )
    }

    /**
     * Settings > Voice: the user's own speech server (`voice.speech_server`). Its values are saved in
     * the profile's Hermes config, not on this phone: the host's relay is what dials the server.
     */
    val speechServerApi: app.conduit.android.data.SpeechServerApi by lazy {
        app.conduit.android.data.SpeechServerApi(
            request = DashboardRequest { method, path, profile, query, body ->
                connection.dashboardPluginRequest(method, path, profile, query, body)
            },
            profile = { connection.savedCredentials()?.profile ?: "default" },
            saveConfig = { key, value -> connection.setProfileSetting(key, value) },
        )
    }

    /** One connection to the host's Local Live relay, signed like the speech sockets. */
    suspend fun openLocalLiveRelay(listener: okhttp3.WebSocketListener): okhttp3.WebSocket? =
        connection.openAudioSocket(
            app.conduit.android.voice.live.LocalLiveProtocol.SOCKET_PATH,
            connection.savedCredentials()?.profile ?: "default",
            listener,
        )

    /** App self-updater watching GitHub Releases (Settings > App > Updates). */
    lateinit var appUpdater: app.conduit.android.update.AppUpdateController
        private set

    /** The wake phrase listener (Settings > Voice > Wake phrase). */
    lateinit var wake: app.conduit.android.voice.WakeController
        private set

    /** The reply being read aloud, shared by every chat and the player bar. */
    lateinit var readAloud: app.conduit.android.voice.ReadAloudController
        private set

    /** The dashboard and profile Conduit is signed in to now: where location and health may go. */
    private fun sharingDestination(): app.conduit.android.location.LocationBinding? {
        val entry = dashboardRegistry.active() ?: return null
        return app.conduit.android.location.LocationBinding(
            dashboardId = entry.id,
            profile = connection.savedCredentials()?.profile ?: entry.profile,
            host = app.conduit.android.data.SavedDashboardEntry.hostOf(entry.baseUrl),
        )
    }

    private val sharingRequest = DashboardRequest { method, path, profile, query, body ->
        connection.dashboardPluginRequest(method, path, profile, query, body)
    }

    /** Settings > Location: this phone's position for Hermes, sealed end to end. */
    val locationController: app.conduit.android.location.LocationController by lazy {
        app.conduit.android.location.LocationController(
            context = this, scope = appScope, request = sharingRequest,
            destination = { sharingDestination() }, deviceName = android.os.Build.MODEL.orEmpty(),
        )
    }

    /** Settings > Health: what Health Connect holds, sealed end to end. */
    val healthController: app.conduit.android.health.HealthController by lazy {
        app.conduit.android.health.HealthController(
            context = this, scope = appScope, request = sharingRequest,
            destination = { sharingDestination() }, deviceName = android.os.Build.MODEL.orEmpty(),
        )
    }

    override fun onCreate() {
        super.onCreate()
        // The app language first: every string and date below follows it.
        app.conduit.android.ui.AppLanguageController.init(this)
        // Theme and accent first: the first frame already draws in them.
        app.conduit.android.ui.theme.AppearanceSettings.load(this)
        // Launcher shortcuts (New Chat, Talk) and the home-screen widget's words follow the app language.
        app.conduit.android.launch.AppShortcuts.publish(this)
        app.conduit.android.launch.LauncherWidget.refreshAll(this)

        httpClient = OkHttpClient.Builder()
            .pingInterval(25, TimeUnit.SECONDS)   // websocket protocol pings: one slow pong must not drop the socket
            .readTimeout(0, TimeUnit.MILLISECONDS)    // no read timeout for the socket
            // A dashboard behind Cloudflare Access hears its service token on
            // every request: probe, login, ticket, REST and the socket handshake.
            .addInterceptor(CloudflareAccessInterceptor { CloudflareAccessHolder.current })
            .build()

        dashboardRegistry = DashboardRegistry(EncryptedRegistryStorage(this))
        credentialStore = RegistryCredentialStore(EncryptedCredentialStore(this), dashboardRegistry)
        ReplySpeedSetting.init(this)
        ChatDeviceSettings.init(this)
        PinnedReplies.init(this)
        CronPins.init(this)
        voicePrefs = app.conduit.android.voice.VoicePrefs(this)
        readAloud = app.conduit.android.voice.ReadAloudController(this, voicePrefs) { voiceBackend }
        wake = app.conduit.android.voice.WakeController(this, voicePrefs) { connection.savedCredentials()?.profile ?: "default" }
        appUpdater = app.conduit.android.update.AppUpdateController(
            context = this,
            scope = appScope,
            currentVersionName = appVersionName(),
        )

        connection = Connection(
            store = credentialStore,
            http = httpClient,
            scope = appScope,
            log = { android.util.Log.i("Conduit", it) },
            // What Hermes hears this app can draw, as iOS tells it on connect
            // (AppState+PresentedScreens.swift:24): this install's id, the
            // phone's model (iOS sends the user's device name) and the version.
            installationId = InstallationId.of(this),
            deviceName = android.os.Build.MODEL.orEmpty(),
            appVersion = appVersionName(),
        )

        conduitConnection = ConnectionAdapter(connection)

        // The offline copy lives in the app's cache directory (iOS
        // `OfflineChatCacheStore.defaultDirectory`): it is disposable, and
        // the system may reclaim it.
        chatCache = ChatCache(java.io.File(cacheDir, "chat-cache"))

        // Push transports (Direct Connection, UnifiedPush, FCM relay): the relay
        // registration, transport preferences, and pairing keys live in their own
        // encrypted store, and every dashboard call goes over the signed-in connection.
        pushStore = EncryptedPushStore(this)
        pushSeen = FileSeenStore(File(filesDir, "e2e-seen.json"))
        // One Direct dedupe memory for watcher and notifier alike: the call id
        // whichever transport (relay push or rings feed) claims first is the
        // one that rings, and the other copy stands down.
        val directPollMemory = DirectPollMemory(pushStore)
        pushNotifier = PushNotifier(this, pushStore, pushSeen, sharedPollMemory = directPollMemory)
        // Every notification category exists from the first launch, not only
        // once its first notification posts: Android Settings lists a channel
        // only after creation, and a channel's settings lock at creation, so
        // these run the same idempotent ensures the post paths run.
        pushNotifier.ensureChannels()
        IncomingCalls(this).ensureStartupChannels()
        UpdateNotifier(this).ensureChannel()
        val pushDashboard = DashboardRequest { method, path, profile, query, body ->
            connection.dashboardPluginRequest(method, path, profile, query, body)
        }
        directPushWatcher = DirectHostPushWatcher(
            dashboard = pushDashboard,
            activeProfile = { connection.savedCredentials()?.profile ?: credentialStore.load()?.profile ?: "default" },
            isSignedIn = { connection.savedCredentials() != null || credentialStore.load() != null },
            memory = directPollMemory,
            onAlert = { alert -> pushNotifier.postDirectNotification(alert) },
            // One /calls read per sweep gates rings polling (calls enabled for
            // the profile); a failed read fails closed for that sweep.
            callsStatus = { profile -> app.conduit.android.data.HermesCallsApi(pushDashboard).status(profile) },
            // One local read per sweep gates the replies feed: notifications
            // on in the registration preferences, or Direct Connection armed
            // when this phone has no relay registration to carry preferences.
            notificationsEnabled = { pushStore.registration?.preferences?.enabled ?: pushStore.directEnabled },
        )
        pushService = PushService(
            store = pushStore,
            relay = RelayClient(httpClient),
            tokens = FirebaseMessagingToken(this),
            dashboard = pushDashboard,
            deviceName = android.os.Build.MODEL.orEmpty(),
            baseUrl = { connection.savedCredentials()?.baseUrl ?: credentialStore.load()?.baseUrl },
            onPaired = { connection.reportPresentedCapabilities() },
            unifiedPush = UnifiedPushConnector(this, pushStore),
            onDirectStateChanged = { enabled ->
                if (enabled) {
                    DirectPushJobService.schedule(this)
                    if (startedActivities > 0) {
                        directPushWatcher.start(appScope)
                        directPushWatcher.checkNow(appScope)
                    }
                } else {
                    directPushWatcher.stop()
                    DirectPushJobService.cancel(this)
                }
            },
            onSendLocalTestNotification = { pushNotifier.sendLocalTestNotification() },
        )
        if (pushService.shouldRunDirectWatcher()) {
            DirectPushJobService.schedule(this)
        }

        // Staged files outlive their drafts (a sent bubble previews from
        // them), so the old ones go at launch (iOS `sweepStaleFiles`).
        AttachmentStaging.sweepStaleFiles(this)

        // Whether a path exists now, so the status doesn't claim a reconnect
        // nobody can make (iOS `networkPathUsable`, AppState.swift:257).
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connection.networkChanged(available = cm.activeNetwork != null)

        // Resume saved credentials once per process (not per Activity/onCreate):
        // marks signed in + starts reconnect; offline at launch still retries.
        // A sign-in that asks for biometrics waits for the unlock first
        // (iOS asks Face ID before it connects); MainActivity resumes it.
        val saved = credentialStore.load()
        if (saved != null && !appLock.lockIfNeeded(saved)) {
            connection.resumeSaved(saved)
        }

        // Network change detection: drop the socket so the reconnect loop runs.
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                connection.networkChanged(available = true)
                appUpdater.refreshNetworkState()
                if (pushService.shouldRunDirectWatcher()) {
                    directPushWatcher.checkNow(appScope)
                }
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: android.net.NetworkCapabilities,
            ) {
                appUpdater.refreshNetworkState()
            }

            override fun onLost(network: Network) {
                connection.networkChanged(available = false)
                appUpdater.refreshNetworkState()
            }
        }
        cm.registerDefaultNetworkCallback(callback)

        // Location and health send what the user turned on when Conduit comes to the front, and
        // a sent message takes a location fix (both do nothing until sharing is on).
        app.conduit.android.location.LocationHooks.messageSent = { locationController.onMessageSent() }
        // Walking past geofences wake SpotGeofenceReceiver, which calls this (or the controller itself in a cold process).
        app.conduit.android.location.LocationHooks.spotTransition = { id, entered, atMillis ->
            locationController.spotTransition(id, entered, atMillis)
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                startedActivities += 1
                if (startedActivities == 1) {
                    appUpdater.setAppInForeground(true)
                    appUpdater.onAppOpened()
                }
                if (credentialStore.load() == null) return
                locationController.onAppOpened()
                healthController.onAppOpened()
                if (pushService.shouldRunDirectWatcher()) {
                    directPushWatcher.start(appScope)
                    directPushWatcher.checkNow(appScope)
                }
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivityStopped(activity: android.app.Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) {
                    appUpdater.setAppInForeground(false)
                    directPushWatcher.stop()
                }
            }
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
    }

    /**
     * The app's version name (iOS sends `CFBundleShortVersionString`), or ""
     * when the package manager can't say.
     */
    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (t: Throwable) {
        ""
    }
}