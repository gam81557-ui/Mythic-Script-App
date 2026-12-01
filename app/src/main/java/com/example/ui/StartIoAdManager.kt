package com.example.ui

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.startapp.sdk.adsbase.Ad
import com.startapp.sdk.adsbase.StartAppAd
import com.startapp.sdk.adsbase.StartAppSDK
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener
import com.startapp.sdk.adsbase.adlisteners.AdEventListener
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

const val STARTIO_AD_GATE_COUNTDOWN_SECONDS = 15

data class AdGateState(
    val visible: Boolean = false,
    val secondsRemaining: Int = STARTIO_AD_GATE_COUNTDOWN_SECONDS,
    val totalSeconds: Int = STARTIO_AD_GATE_COUNTDOWN_SECONDS,
)

data class StartIoAdDebugState(
    val init: String = "Init: idle",
    val initDetail: String = "",
    val net: String = "",
    val banner: String = "Banner: idle",
    val rewarded: String = "Rewarded: idle",
    val gate: String = "Gate: idle",
    val reason: String = "",
    val lastError: String = "",
)

/**
 * Owns the Start.io full-screen ad used as the download gate.
 *
 * A single [StartAppAd] is kept at a time: one load is in flight, one ad is ready, or one ad is
 * on screen. A download requested during a load reuses that request. The download continuation
 * runs exactly once when the ad closes, fails to load, fails to show, or the safety timeout
 * expires. [gateState] drives the blocking countdown overlay while the request is in flight.
 */
object StartIoAdManager {
    const val APP_ID = "210526324"

    private const val TAG = "StartIoAdManager"
    private const val LOAD_TIMEOUT_MS = 12_000L
    private const val SHOW_TIMEOUT_MS = 65_000L
    private const val GATE_COUNTDOWN_TICK_MS = 1_000L

    // Start.io test ads are disabled for release builds.
    private const val TEST_ADS_ENABLED = false

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val _gateState = MutableStateFlow(AdGateState())
    val gateState: StateFlow<AdGateState> = _gateState.asStateFlow()

    private val _debugState = MutableStateFlow(StartIoAdDebugState())
    val debugState: StateFlow<StartIoAdDebugState> = _debugState.asStateFlow()

    private fun updateDebug(transform: (StartIoAdDebugState) -> StartIoAdDebugState) {
        _debugState.value = transform(_debugState.value)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activityRef: WeakReference<Activity>? = null
    private var appContext: Context? = null
    private var currentAd: StartAppAd? = null
    private var loading = false
    private var showing = false
    private var generation = 0
    private var pendingDownload: (() -> Unit)? = null

    private var loadTimeoutToken: Any? = null
    private var showTimeoutToken: Any? = null
    private var gateCountdownToken: Any? = null
    private var gateCountdownRemaining = 0

    fun init(activity: Activity) {
        activityRef = WeakReference(activity)
        appContext = activity.applicationContext
        initSdk(activity.applicationContext)
    }

    fun preload(context: Context) {
        appContext = context.applicationContext
        initSdk(context.applicationContext)
        if (!_isInitialized.value) return
        val activity = resolveActivity(context) ?: return
        if (loading || showing || currentAd?.isReady() == true) return
        load(activity)
    }

    /**
     * Shows a rewarded/interstitial ad and runs [onDownload] once the ad is closed or could not
     * be shown. Returns false when another ad flow is already running; the caller can tell the
     * user instead of silently dropping the request.
     */
    fun showRewardedThenDownload(context: Context, onDownload: () -> Unit): Boolean {
        val activity = resolveActivity(context)
        if (activity == null) {
            runCatching { onDownload() }
                .onFailure { Log.e(TAG, "Download callback failed without an activity", it) }
            return true
        }
        if (showing || pendingDownload != null) return false

        appContext = context.applicationContext
        initSdk(context.applicationContext)
        pendingDownload = onDownload
        startGateCountdown()

        val ad = currentAd
        when {
            ad != null && ad.isReady() -> showAd(activity, ad)
            loading -> Unit // The in-flight load will show the ad when it completes.
            else -> load(activity)
        }
        return true
    }

    fun release() {
        generation++
        activityRef = null
        _isInitialized.value = false
        mainHandler.removeCallbacksAndMessages(null)
        loadTimeoutToken = null
        showTimeoutToken = null
        gateCountdownToken = null
        pendingDownload = null
        showing = false
        loading = false
        currentAd = null
        _gateState.value = AdGateState()
        updateDebug { it.copy(banner = "Banner: idle", gate = "Gate: idle") }
    }

    fun retryInit() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { retryInit() }
            return
        }
        _isInitialized.value = false
        initSdk(activityRef?.get()?.applicationContext ?: appContext ?: return)
    }

    fun isOnline(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching true
        val network = manager.activeNetwork ?: return@runCatching false
        val capabilities = manager.getNetworkCapabilities(network) ?: return@runCatching false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    private fun initSdk(context: Context) {
        if (_isInitialized.value) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { initSdk(context) }
            return
        }
        try {
            StartAppSDK.setTestAdsEnabled(TEST_ADS_ENABLED)
            StartAppSDK.init(context.applicationContext, APP_ID)
            _isInitialized.value = true
            updateDebug {
                it.copy(
                    init = "Init: OK (v${StartAppSDK.getVersion()})",
                    initDetail = "appId=$APP_ID test=$TEST_ADS_ENABLED",
                    net = "net: ${if (isOnline(context)) "online" else "offline"}",
                    reason = "INIT_OK",
                    lastError = "",
                )
            }
            Log.i(TAG, "STARTIO_INIT_SUCCESS version=${StartAppSDK.getVersion()} appId=$APP_ID")
        } catch (t: Throwable) {
            _isInitialized.value = false
            updateDebug {
                it.copy(
                    init = "Init: FAILED",
                    initDetail = "appId=$APP_ID",
                    reason = "INIT_FAIL",
                    lastError = "init exception: ${t.message}",
                )
            }
            Log.e(TAG, "STARTIO_INIT_EXCEPTION", t)
            completePendingDownload()
        }
    }

    private fun load(activity: Activity) {
        if (!_isInitialized.value) initSdk(activity.applicationContext)
        if (!_isInitialized.value || loading || showing) {
            completePendingDownload()
            return
        }

        val loadGeneration = ++generation
        val ad = StartAppAd(activity.applicationContext)
        currentAd = ad
        loading = true
        scheduleLoadTimeout(loadGeneration)
        updateDebug { it.copy(rewarded = "Rewarded: loading") }
        Log.i(TAG, "STARTIO_LOAD appId=$APP_ID")

        try {
            ad.loadAd(StartAppAd.AdMode.AUTOMATIC, object : AdEventListener {
                override fun onReceiveAd(received: Ad) {
                    if (loadGeneration != generation) return
                    loading = false
                    cancelLoadTimeout()
                    updateDebug {
                        it.copy(
                            rewarded = "Rewarded: loaded",
                            lastError = "",
                        )
                    }
                    Log.i(TAG, "STARTIO_LOAD_SUCCESS")
                    if (pendingDownload == null) return

                    val host = resolveActivity(activity)
                    if (host == null) {
                        completePendingDownload()
                    } else {
                        showAd(host, ad)
                    }
                }

                override fun onFailedToReceiveAd(received: Ad?) {
                    if (loadGeneration != generation) return
                    loading = false
                    currentAd = null
                    cancelLoadTimeout()
                    updateDebug {
                        it.copy(
                            rewarded = "Rewarded: FAILED",
                            lastError = received?.errorMessage.orEmpty(),
                        )
                    }
                    Log.w(
                        TAG,
                        "STARTIO_LOAD_FAILED ${received?.errorMessage.orEmpty()}; continuing with download",
                    )
                    completePendingDownload()
                }
            })
        } catch (t: Throwable) {
            if (loadGeneration != generation) return
            loading = false
            currentAd = null
            cancelLoadTimeout()
            updateDebug {
                it.copy(
                    rewarded = "Rewarded: load exception",
                    lastError = "load exception: ${t.message}",
                )
            }
            Log.e(TAG, "STARTIO_LOAD_EXCEPTION", t)
            completePendingDownload()
        }
    }

    private fun showAd(activity: Activity, ad: StartAppAd) {
        cancelLoadTimeout()
        cancelGateCountdown()
        showing = true
        val showGeneration = generation
        updateDebug { it.copy(rewarded = "Rewarded: showing") }
        Log.i(TAG, "STARTIO_SHOW")

        val token = Any()
        showTimeoutToken = token
        var finished = false

        fun finishOnce() {
            if (finished || showGeneration != generation) return
            finished = true
            if (showTimeoutToken === token) showTimeoutToken = null
            finishAdFlow(activity)
        }

        mainHandler.postDelayed({
            if (showTimeoutToken !== token) return@postDelayed
            showTimeoutToken = null
            updateDebug {
                it.copy(
                    rewarded = "Rewarded: show timeout",
                    lastError = "show timeout after ${SHOW_TIMEOUT_MS}ms",
                )
            }
            Log.w(TAG, "STARTIO_SHOW_TIMEOUT; continuing with download")
            finishOnce()
        }, SHOW_TIMEOUT_MS)

        try {
            val displayed = ad.showAd(object : AdDisplayListener {
                override fun adDisplayed(ad: Ad) {
                    updateDebug { it.copy(rewarded = "Rewarded: displayed") }
                }

                override fun adClicked(ad: Ad) = Unit

                override fun adHidden(ad: Ad) {
                    updateDebug { it.copy(rewarded = "Rewarded: closed") }
                    finishOnce()
                }

                override fun adNotDisplayed(ad: Ad) {
                    updateDebug {
                        it.copy(
                            rewarded = "Rewarded: not displayed",
                            lastError = ad.errorMessage.orEmpty(),
                        )
                    }
                    Log.w(TAG, "STARTIO_NOT_DISPLAYED; continuing with download")
                    finishOnce()
                }
            })
            if (!displayed) {
                Log.w(TAG, "STARTIO_SHOW_RETURNED_FALSE; continuing with download")
                finishOnce()
            }
        } catch (t: Throwable) {
            updateDebug {
                it.copy(
                    rewarded = "Rewarded: show exception",
                    lastError = "show exception: ${t.message}",
                )
            }
            Log.e(TAG, "STARTIO_SHOW_EXCEPTION", t)
            finishOnce()
        }
    }

    private fun finishAdFlow(activity: Activity) {
        showing = false
        currentAd = null
        cancelShowTimeout()
        completePendingDownload()
        preload(activity)
    }

    private fun completePendingDownload() {
        cancelLoadTimeout()
        cancelShowTimeout()
        cancelGateCountdown()
        if (loading) {
            generation++
            loading = false
            currentAd = null
        }
        val action = pendingDownload ?: return
        pendingDownload = null
        runCatching { action() }
            .onFailure { Log.e(TAG, "Pending download callback failed", it) }
    }

    private fun startGateCountdown() {
        cancelGateCountdown()
        gateCountdownRemaining = STARTIO_AD_GATE_COUNTDOWN_SECONDS
        _gateState.value = AdGateState(
            visible = true,
            secondsRemaining = gateCountdownRemaining,
            totalSeconds = STARTIO_AD_GATE_COUNTDOWN_SECONDS,
        )
        updateDebug { it.copy(gate = "Gate: countdown ${gateCountdownRemaining}s") }

        val token = Any()
        gateCountdownToken = token
        val ticker = object : Runnable {
            override fun run() {
                if (gateCountdownToken !== token) return
                gateCountdownRemaining = (gateCountdownRemaining - 1).coerceAtLeast(0)
                _gateState.value = _gateState.value.copy(secondsRemaining = gateCountdownRemaining)
                if (gateCountdownRemaining <= 0) {
                    gateCountdownToken = null
                    updateDebug {
                        it.copy(
                            gate = "Gate: countdown finished",
                            lastError = "ad not ready within ${STARTIO_AD_GATE_COUNTDOWN_SECONDS}s",
                        )
                    }
                    Log.w(
                        TAG,
                        "Ad gate countdown finished after ${STARTIO_AD_GATE_COUNTDOWN_SECONDS}s; continuing with action",
                    )
                    completePendingDownload()
                    return
                }
                updateDebug { it.copy(gate = "Gate: countdown ${gateCountdownRemaining}s") }
                mainHandler.postDelayed(this, GATE_COUNTDOWN_TICK_MS)
            }
        }
        mainHandler.postDelayed(ticker, GATE_COUNTDOWN_TICK_MS)
    }

    private fun cancelGateCountdown() {
        gateCountdownToken = null
        gateCountdownRemaining = 0
        if (_gateState.value.visible) _gateState.value = AdGateState()
    }

    private fun scheduleLoadTimeout(loadGeneration: Int) {
        cancelLoadTimeout()
        val token = Any()
        loadTimeoutToken = token
        mainHandler.postDelayed({
            if (loadTimeoutToken !== token || loadGeneration != generation) return@postDelayed
            loadTimeoutToken = null
            loading = false
            currentAd = null
            generation++ // Invalidate a load that outlives the timeout.
            updateDebug {
                it.copy(
                    rewarded = "Rewarded: load timeout",
                    lastError = "load timeout after ${LOAD_TIMEOUT_MS}ms",
                )
            }
            Log.w(TAG, "STARTIO_LOAD_TIMEOUT; continuing with download")
            completePendingDownload()
        }, LOAD_TIMEOUT_MS)
    }

    private fun cancelLoadTimeout() {
        loadTimeoutToken = null
    }

    private fun cancelShowTimeout() {
        showTimeoutToken = null
    }

    fun onGateAttached() {
        updateDebug { it.copy(gate = "Gate: attached") }
        Log.i(TAG, "Ad gate attached to UI")
    }

    fun onGateRequested() {
        updateDebug { it.copy(gate = "Gate: requested") }
        Log.i(TAG, "Ad gate requested by an app action")
    }

    fun onBannerLoading() {
        updateDebug { it.copy(banner = "Banner: loading") }
        Log.i(TAG, "Loading Start.io banner")
    }

    fun onBannerLoaded() {
        updateDebug { it.copy(banner = "Banner: loaded") }
        Log.i(TAG, "Start.io banner loaded")
    }

    fun onBannerShown() {
        updateDebug { it.copy(banner = "Banner: shown") }
        Log.i(TAG, "Start.io banner impression")
    }

    fun onBannerFailed(message: String) {
        updateDebug {
            it.copy(banner = "Banner: FAILED", lastError = "banner: $message")
        }
        Log.e(TAG, "Start.io banner failed: $message")
    }

    private fun resolveActivity(context: Context): Activity? {
        val current = activityRef?.get()
        if (current != null && !current.isFinishing && !current.isDestroyed) return current
        val fromContext = context as? Activity
        return if (fromContext != null && !fromContext.isFinishing && !fromContext.isDestroyed) {
            fromContext
        } else {
            null
        }
    }
}
