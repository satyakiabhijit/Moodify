package dev.satyakiabhijit.moodify

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.metrolist.innertube.YouTube
import dev.satyakiabhijit.moodify.auth.TokenStore
import dev.satyakiabhijit.moodify.auth.WebApiAccount
import dev.satyakiabhijit.moodify.data.ContextCacheStore
import dev.satyakiabhijit.moodify.data.LanguageStore
import dev.satyakiabhijit.moodify.data.PlaylistOrderStore
import dev.satyakiabhijit.moodify.data.PreferencesStore
import kotlinx.coroutines.launch
import dev.satyakiabhijit.moodify.data.RecentStore
import dev.satyakiabhijit.moodify.playback.EffectPresetStore
import dev.satyakiabhijit.moodify.data.ApiFactory
import dev.satyakiabhijit.moodify.data.SpotifyApi
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Manual dependency container.
 *
 * Small enough not to need a DI framework, and keeping it explicit makes the
 * one thing that matters obvious: a single [TokenStore] instance, so token
 * refreshes really are serialised across the whole process.
 */
class MoodifyApplication : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        // First, so a crash anywhere below is written down; see Report.
        dev.satyakiabhijit.moodify.diagnostics.Report.install(this)
        // Dev builds only: each composable's name in a system trace, while
        // one is being recorded (atrace -a dev.satyakiabhijit.moodify).
        if (BuildConfig.GLASS_FLAGS) traceCompositions()
        openStoresAhead()
        // Dev builds only: the glass's switches from adb, e.g.
        //   adb shell am broadcast -a dev.satyakiabhijit.moodify.GLASS --ez frost false
        if (BuildConfig.GLASS_FLAGS) {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                object : android.content.BroadcastReceiver() {
                    override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                        // A Connect command sent to Soloist as it is, in base64;
                        // or, with "locals", which songs of a context are files.
                        intent.getStringExtra("connect")?.let { probe ->
                            kotlin.concurrent.thread {
                                val body = String(android.util.Base64.decode(probe, android.util.Base64.DEFAULT))
                                val said = runCatching {
                                    val device = dev.satyakiabhijit.moodify.playback.soloist.SoloistEngine.deviceId ?: error("no device")
                                    dev.satyakiabhijit.moodify.nativecore.NativeBridge.remoteCommand(device, body)
                                }
                                android.util.Log.i("MoodifyProbe", "$body: ${said.exceptionOrNull()?.message ?: "sent"}")
                            }
                        }
                        // From the app's next start; see PlaybackService.oneQueue.
                        if (intent.hasExtra("onequeue")) {
                            getSharedPreferences("soloist", MODE_PRIVATE).edit()
                                .putBoolean("one_queue", intent.getBooleanExtra("onequeue", true)).apply()
                        }
                        // Something of Spotify's read as it is, into the log.
                        intent.getStringExtra("read")?.let { asked ->
                            kotlin.concurrent.thread {
                                val said = runCatching { dev.satyakiabhijit.moodify.nativecore.NativeBridge.probe(asked) }
                                    .getOrElse { "failed: ${it.message}" }
                                said.lines().flatMap { it.chunked(3_000) }.forEach { android.util.Log.i("MoodifyProbe", it) }
                            }
                        }
                        intent.getStringExtra("locals")?.let { context ->
                            kotlin.concurrent.thread {
                                val uris = runCatching {
                                    org.json.JSONArray(dev.satyakiabhijit.moodify.nativecore.NativeBridge.contextTracks(context))
                                }.getOrNull() ?: return@thread
                                for (i in 0 until uris.length()) {
                                    val uri = uris.getString(i)
                                    if (uri.startsWith("spotify:local")) {
                                        android.util.Log.i("MoodifyProbe", "local $i $uri after ${uris.optString(i - 1)}")
                                    }
                                }
                                android.util.Log.i("MoodifyProbe", "${uris.length()} songs")
                            }
                        }
                        if (intent.hasExtra("frost")) glass.setFrost(intent.getBooleanExtra("frost", true))
                        if (intent.hasExtra("lite")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.liteEnabled = intent.getBooleanExtra("lite", false)
                        }
                        if (intent.hasExtra("diag")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.diag = intent.getStringExtra("diag").orEmpty()
                        }
                        if (intent.hasExtra("cache")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.cacheLayers = intent.getBooleanExtra("cache", true)
                        }
                        if (intent.hasExtra("tscale")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.travelScale = intent.getFloatExtra("tscale", 0.5f)
                        }
                        if (intent.hasExtra("pics")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.pagePicturesEnabled = intent.getBooleanExtra("pics", true)
                        }
                        if (intent.hasExtra("keep")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.keepPlayer = intent.getBooleanExtra("keep", true)
                        }
                        if (intent.hasExtra("aurora")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.auroraMoving = intent.getBooleanExtra("aurora", true)
                        }
                        if (intent.hasExtra("cachedpane")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.cachedMorphPane = intent.getBooleanExtra("cachedpane", true)
                        }
                        if (intent.hasExtra("freeze")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.freezeAll = intent.getBooleanExtra("freeze", false)
                        }
                        // Whether heavy animations hold the screen at 60 Hz; see FrameRate.
                        if (intent.hasExtra("hold60")) {
                            dev.satyakiabhijit.moodify.ui.perf.FrameRate.enabled = intent.getBooleanExtra("hold60", true)
                        }
                        if (intent.hasExtra("ios27")) glass.setIos27(intent.getBooleanExtra("ios27", true))
                        // TRANSPARENT, BLUR, LIQUID, or "own" for the saved one.
                        if (intent.hasExtra("style")) {
                            glass.tryStyle(
                                dev.satyakiabhijit.moodify.ui.glass.GlassStyle.entries
                                    .firstOrNull { it.name == intent.getStringExtra("style") },
                            )
                        }
                        // As a GPU that refuses the library's shader leaves it,
                        // until the app is started again.
                        if (intent.hasExtra("upstream") && !intent.getBooleanExtra("upstream", true)) {
                            dev.satyakiabhijit.moodify.ui.glass.morph.LiquidGlassRenderer.unavailable(
                                IllegalStateException("switched off from adb"),
                            )
                        }
                    }
                },
                android.content.IntentFilter("dev.satyakiabhijit.moodify.GLASS"),
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
            )
        }
        // Temporary, dev builds only; see WidevineProbe.
        // YouTube's language and country, before anything asks it for a page.
        language.applyToYouTube()
        dev.satyakiabhijit.moodify.diagnostics.WidevineProbe.register(this)
        // The vendored InnerTube module logs through Timber, and with nothing
        // planted every one of those lines went nowhere — which is why a
        // YouTube page that came back in an unexpected shape could only be
        // guessed at. Debug builds only: a release build has no business
        // writing what the account is doing to the system log.
        if (BuildConfig.DEBUG || BuildConfig.VERBOSE_LOG) {
            timber.log.Timber.plant(timber.log.Timber.DebugTree())
        }

        // Persistent HTTP cache for InnerTube requests in Android cache directory
        YouTube.cacheDir = cacheDir

        // Before anything can read or write them. The service used to do this on
        // creation, which is late: the player screen and the media session both
        // exist by then and either can announce a default that would be saved
        // over what the listener had set.
        dev.satyakiabhijit.moodify.playback.AudioEffects.load(this)
        dev.satyakiabhijit.moodify.playback.soloist.ContextSort.init(this)
        dev.satyakiabhijit.moodify.playback.Equalizer.load(this)

        // Where the extras live, and which tracks are worth keeping them for.
        // Attached here rather than in the service: Catalog reaches for it on
        // any thread and long before anything has started playing.
        dev.satyakiabhijit.moodify.data.ImportedFiles.attach(this)
        dev.satyakiabhijit.moodify.download.DownloadExtras.attach(downloads.root, sharedHttpClient) {
            downloads.isDownloaded(it)
        }

        // The other catalogue's answers, kept between runs. Without a store to
        // write to it still works and simply asks again every time — which is
        // the difference between a page that opens on the right picture and one
        // that opens on Spotify's and changes it a second later.
        dev.satyakiabhijit.moodify.data.AppleCatalog.attach(this)
        dev.satyakiabhijit.moodify.data.LocalFileBindings.attach(this)
        dev.satyakiabhijit.moodify.data.PlaylistCovers.attach(this)
        dev.satyakiabhijit.moodify.backend.lyrics.LyricsLibrary.attach(
            this,
            spicyKey = { preferences.spicyLyricsKey.value },
            preferred = { preferences.preferredLyricsSource.value },
            lyricsFolder = { preferences.lyricsFolder.value },
        )

        // Two things feed the offline state, and one thing reads it out to the
        // engine. The switch below is the listener's; the watch is the network
        // going; and the engine has to be told either way, because it cannot
        // see either of them and would otherwise go on fetching.
        val offlineScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        dev.satyakiabhijit.moodify.playback.SessionKeeper.attach(offlineScope) {
            preferences.backend.value == dev.satyakiabhijit.moodify.backend.BackendId.SPOTIFY && spotifySignedIn
        }
        dev.satyakiabhijit.moodify.playback.NetworkWatch(this, offlineScope).start()
        offlineScope.launch {
            dev.satyakiabhijit.moodify.playback.OfflineMode.active.collect { offline ->
                runCatching { dev.satyakiabhijit.moodify.nativecore.NativeBridge.setOfflineOnly(offline) }
            }
        }

        // The listener's own offline switch is persisted, so it has to be put
        // back before anything reads it. Collected rather than read once: it is
        // the one input to OfflineMode that can change without the service
        // being involved.
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        ).launch {
            downloadSettings.offlineMode.collect(
                dev.satyakiabhijit.moodify.playback.OfflineMode::setManual,
            )
        }

        // Whether Spotify goes through the official SDK depends on the source
        // too: on YouTube Music the engine's features are all there.
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        ).launch {
            preferences.backend.collect {
                dev.satyakiabhijit.moodify.playback.websdk.WebSdkRecovery.refresh(this@MoodifyApplication)
            }
        }

        // Spotify's DJ, offered or not; see SpotifyDj.enabled.
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        ).launch {
            preferences.spotifyDj.collect { dev.satyakiabhijit.moodify.backend.spotify.SpotifyDj.enabled = it }
        }

        // Not a feature: a line in the log saying whether this install has been
        // compiled ahead of time yet. See reportProfileStatus.
        reportProfileStatus(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()),
        )
    }

    /**
     * The stores the first screen waits for, opened while the process is
     * still starting. The encrypted ones ask the phone's keystore for their
     * key and the listening history is a file read whole: made on the main
     * thread as the view model asks for them, they were most of the time it
     * took, on the app's first frame. Asked for while still being opened,
     * they are waited for, never opened twice.
     *
     * The encrypted ones one after another, on one thread: they share a key,
     * made the first time any of them is opened. One that cannot be opened
     * fails again where it is used, as before.
     */
    private fun openStoresAhead() {
        kotlin.concurrent.thread(name = "stores") {
            runCatching { tokenStore }
            runCatching { webApi }
            runCatching { youtubeAccount }
        }
        kotlin.concurrent.thread(name = "listening") { runCatching { listeningStore } }
    }

    val tokenStore: TokenStore by lazy { TokenStore(this) }

    /**
     * What is downloaded and who asked for it.
     *
     * One instance, like the token store and for the same reason: the index is
     * a file, and two of these would write over each other. The audio it points
     * at belongs to the engine, which finds it without going through here.
     */
    val downloads: dev.satyakiabhijit.moodify.data.DownloadStore by lazy {
        dev.satyakiabhijit.moodify.data.DownloadStore(this)
    }

    /** Download quality, Wi-Fi only, the offline switch. */
    val downloadSettings: dev.satyakiabhijit.moodify.data.DownloadSettingsStore by lazy {
        dev.satyakiabhijit.moodify.data.DownloadSettingsStore(this)
    }

    /** Works through what [downloads] says is still owed. */
    val downloadQueue: dev.satyakiabhijit.moodify.download.DownloadQueue by lazy {
        dev.satyakiabhijit.moodify.download.DownloadQueue(this, downloads, downloadSettings)
    }

    /**
     * Whether Spotify can be used, which is not the same as holding a token.
     *
     * The engine keeps the credential the access point gave it and logs in with
     * that, so an OAuth session that has lapsed is no longer a reason to show
     * the login screen: everything the app plays goes through the access point,
     * and the access point is still answering. Only the Web API, which is the
     * user's own registered application, needs the token itself.
     */
    val spotifySignedIn: Boolean
        get() = tokenStore.isLoggedIn ||
            dev.satyakiabhijit.moodify.auth.EngineCredentials.exist(this)
    val recentStore: RecentStore by lazy { RecentStore(this) }
    val listeningStore by lazy { dev.satyakiabhijit.moodify.data.ListeningStore(this) }

    /** Songs found by searching and then played; see [SearchHistoryStore]. */
    val searchHistory: dev.satyakiabhijit.moodify.data.SearchHistoryStore by lazy {
        dev.satyakiabhijit.moodify.data.SearchHistoryStore(this)
    }

    /** Which playlists were opened most recently, for ordering the home page. */
    val playlistOrder: PlaylistOrderStore by lazy { PlaylistOrderStore(this) }

    /** The playlists the home-screen widget offers; see MoodifyWidget. */
    val widgetPlaylists: dev.satyakiabhijit.moodify.widget.WidgetPlaylists by lazy {
        dev.satyakiabhijit.moodify.widget.WidgetPlaylists(this)
    }

    /** Tracks the listener has liked ("Tus me gusta"). */
    val likedStore: dev.satyakiabhijit.moodify.data.LikedStore by lazy {
        dev.satyakiabhijit.moodify.data.LikedStore(this)
    }

    /** Playlists the listener keeps at the top of the library; this device's own. */
    val pinnedPlaylists: dev.satyakiabhijit.moodify.data.PinnedPlaylistStore by lazy {
        dev.satyakiabhijit.moodify.data.PinnedPlaylistStore(this)
    }
    /** How the library was left looking: grid or list, and the sort. */
    val libraryView: dev.satyakiabhijit.moodify.data.LibraryViewStore by lazy {
        dev.satyakiabhijit.moodify.data.LibraryViewStore(this)
    }
    val preferences: PreferencesStore by lazy { PreferencesStore(this) }

    /** Which file the engine asks Spotify for. */
    val quality: dev.satyakiabhijit.moodify.data.QualityStore by lazy {
        dev.satyakiabhijit.moodify.data.QualityStore(this)
    }

    /** The identifiers Spotify's gateway wants; kept fresh from the repository. */
    val pathfinderKeys: dev.satyakiabhijit.moodify.data.PathfinderKeys by lazy {
        dev.satyakiabhijit.moodify.data.PathfinderKeys(this)
    }

    /** Track lists from Spotify's own gateway; see [dev.satyakiabhijit.moodify.data.Gateway]. */
    val gateway: dev.satyakiabhijit.moodify.data.Gateway by lazy {
        dev.satyakiabhijit.moodify.data.Gateway(pathfinderKeys)
    }

    /** The account's library, gateway first; see [dev.satyakiabhijit.moodify.data.SpotifyLibrary]. */
    val spotifyLibrary: dev.satyakiabhijit.moodify.data.SpotifyLibrary by lazy {
        dev.satyakiabhijit.moodify.data.SpotifyLibrary(gateway) { api }
    }

    /** Which stretcher works out speed and pitch. */
    val effectQuality: dev.satyakiabhijit.moodify.data.EffectQualityStore by lazy {
        dev.satyakiabhijit.moodify.data.EffectQualityStore(this)
    }

    /** What the glass is made of, and how much of it the phone has to pay for. */
    val glass: dev.satyakiabhijit.moodify.data.GlassStore by lazy {
        dev.satyakiabhijit.moodify.data.GlassStore(this)
    }

    /** How long one track dissolves into the next. */
    val crossfade: dev.satyakiabhijit.moodify.data.CrossfadeStore by lazy {
        dev.satyakiabhijit.moodify.data.CrossfadeStore(this)
    }

    /** What language the app is read in, and what the engine asks Spotify for. */
    val language: LanguageStore by lazy { LanguageStore(this) }

    /** Track lists already resolved, so reopening a playlist is not a reload. */
    val contextCache: ContextCacheStore by lazy { ContextCacheStore(this) }

    /**
     * The user's own Spotify application. Web API calls go through it so they
     * are metered against a quota nobody else shares — see [WebApiAccount].
     */
    val webApi: WebApiAccount by lazy { WebApiAccount(this) }
    internal val spotifySdkAccount by lazy { dev.satyakiabhijit.moodify.playback.websdk.WebSdkAccount(this) }

    /**
     * Shared [OkHttpClient] providing a common connection pool, DNS cache, and dispatcher
     * across Spotify API, DownloadExtras, and Coil image loading.
     */
    /** For what the listener asked for and no screen should cut short: an upload. */
    val applicationScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main,
    )

    val sharedHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    override fun newImageLoader(): ImageLoader {
        val am = getSystemService(android.app.ActivityManager::class.java)
        val isLowRam = am?.isLowRamDevice ?: false
        val memoryCachePercent = if (isLowRam) 0.12 else 0.20

        return ImageLoader.Builder(this)
            .okHttpClient { sharedHttpClient }
            // The app's own covers; see DrawnCover.
            .components { add(dev.satyakiabhijit.moodify.ui.components.DrawnCover.Factory()) }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(memoryCachePercent)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizePercent(0.02)
                    .build()
            }
            .allowRgb565(isLowRam)
            .allowHardware(true)
            .respectCacheHeaders(false)
            .build()
    }

    /**
     * The account's country code (e.g. "ES", "MX", "US"), drawn from the authenticated
     * account profile and cached in preferences. If the profile hasn't been fetched yet,
     * falls back to the device's locale country, or "from_token".
     */
    val userCountry: String
        get() = preferences.userCountry?.takeIf { it.length == 2 }?.uppercase()
            ?: java.util.Locale.getDefault().country.takeIf { it.length == 2 }?.uppercase()
            ?: "US"

    val api: SpotifyApi by lazy {
        ApiFactory.create(
            tokens = webApi.tokens,
            fallbackTokens = tokenStore,
            nativeToken = { dev.satyakiabhijit.moodify.nativecore.NativeBridge.accessToken() },
            baseClient = sharedHttpClient,
            countryProvider = { userCountry },
            debug = BuildConfig.DEBUG,
        )
    }

    internal val connectWebApi: SpotifyApi by lazy {
        ApiFactory.create(tokens = webApi.tokens, baseClient = sharedHttpClient)
    }

    /** Checks the project's own releases; there is no store to do it. */
    val updater: dev.satyakiabhijit.moodify.update.Updater by lazy {
        dev.satyakiabhijit.moodify.update.Updater(this)
    }

    /** The user's saved speed / pitch / reverb combinations. */
    val effectPresets: EffectPresetStore by lazy { EffectPresetStore(this) }

    /** How far into each podcast episode the listener got; see EpisodeProgress. */
    val episodeProgress: dev.satyakiabhijit.moodify.data.EpisodeProgress by lazy {
        dev.satyakiabhijit.moodify.data.EpisodeProgress(this)
    }

    /**
     * The Spotify source, behind the common backend interface.
     *
     * A single instance because it owns the AudioTrack the native sink writes
     * into, and a second one would be a second sink for the same engine.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    val spotifyBackend: dev.satyakiabhijit.moodify.backend.SpotifyBackend by lazy {
        dev.satyakiabhijit.moodify.backend.SpotifyBackend(this)
    }

    /** The Google session YouTube Music reads a personal library with. */
    val youtubeAccount: dev.satyakiabhijit.moodify.backend.youtube.YouTubeAccount by lazy {
        dev.satyakiabhijit.moodify.backend.youtube.YouTubeAccount(this)
    }

    /** YouTube Music; see [dev.satyakiabhijit.moodify.backend.youtube.YouTubeBackend]. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    val youtubeBackend: dev.satyakiabhijit.moodify.backend.youtube.YouTubeBackend by lazy {
        // Songs already found for the videos in lists; see SongCounterparts.
        dev.satyakiabhijit.moodify.backend.youtube.SongCounterparts.init(filesDir)
        dev.satyakiabhijit.moodify.download.YouTubeDownloads.init(filesDir)
        dev.satyakiabhijit.moodify.backend.youtube.YouTubeBackend(youtubeAccount)
    }

    /**
     * Whichever of the two the user picked.
     *
     * Read afresh each time rather than held: the setting can change while the
     * app is running, and a cached backend would keep answering as the old one.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    val activeBackend: dev.satyakiabhijit.moodify.backend.MusicBackend
        get() = when (preferences.backend.value) {
            dev.satyakiabhijit.moodify.backend.BackendId.SPOTIFY -> spotifyBackend
            dev.satyakiabhijit.moodify.backend.BackendId.YOUTUBE_MUSIC -> youtubeBackend
        }
}

@OptIn(androidx.compose.runtime.InternalComposeTracingApi::class)
private fun traceCompositions() {
    androidx.compose.runtime.Composer.setTracer(
        object : androidx.compose.runtime.CompositionTracer {
            override fun isTraceInProgress(): Boolean = android.os.Trace.isEnabled()

            override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                android.os.Trace.beginSection(info.substringBefore(" (").substringAfterLast('.').take(120))
            }

            override fun traceEventEnd() = android.os.Trace.endSection()
        },
    )
}
