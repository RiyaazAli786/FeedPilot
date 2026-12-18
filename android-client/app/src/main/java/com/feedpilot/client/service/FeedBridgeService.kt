package com.feedpilot.client.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.app.ServiceCompat
import android.content.pm.ServiceInfo
import com.feedpilot.client.R
import com.feedpilot.client.bridge.BridgeStatusStore
import com.feedpilot.client.bridge.FeedBridgeRunner
import com.feedpilot.client.common.Constants
import com.feedpilot.client.common.DeviceIdentity
import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import com.feedpilot.client.data.remote.ApiService
import com.feedpilot.client.data.remote.dto.UploadScreenshotRequest
import com.feedpilot.client.common.hasActiveNetworkTransport
import com.feedpilot.client.common.hasInternetConnection
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

@AndroidEntryPoint
class FeedBridgeService : Service() {

    @Inject lateinit var runner: FeedBridgeRunner
    @Inject lateinit var deviceIdentity: DeviceIdentity
    @Inject lateinit var screenCastController: ScreenCastController
    @Inject lateinit var api: ApiService

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationId by lazy { deviceIdentity.cloneScopedNotificationId(NOTIFICATION_ID_BASE) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkSignal = Channel<Unit>(Channel.CONFLATED)
    private val heartbeatSignal = Channel<Unit>(Channel.CONFLATED)

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        BridgeStatusStore.starting()
        if (!startForegroundCompat(buildNotification("Feed bridge active"))) {
            return
        }
        acquireLocks()
        registerNetworkCallback()
        scope.launch { heartbeatLoop() }
        scope.launch { loop() }
        scope.launch { screenshotLoop() }
    }

    private suspend fun screenshotLoop() {
        delay(2_000L)
        while (scope.isActive) {
            if (screenCastController.castEnabled.value) {
                val a11y = FeedPilotAccessibilityService.instance
                if (a11y != null) {
                    val bmp = a11y.captureScreenBitmap()
                    if (bmp != null) {
                        val width = bmp.width
                        val height = bmp.height
                        val b64 = try {
                            val out = ByteArrayOutputStream()
                            bmp.compress(Bitmap.CompressFormat.JPEG, 60, out)
                            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        } finally {
                            bmp.recycle()
                        }
                        runCatching {
                            val resp = api.uploadDeviceScreenshot(
                                deviceId = deviceIdentity.stableAppInstallationId,
                                body = UploadScreenshotRequest(
                                    frameBase64 = b64,
                                    width = width,
                                    height = height
                                )
                            )
                            if (!resp.isSuccessful) {
                                Log.w(TAG, "Screenshot upload HTTP ${resp.code()}")
                            }
                        }.onFailure { Log.w(TAG, "Screenshot upload failed", it) }
                    }
                    var elapsedMs = 0L
                    while (scope.isActive && screenCastController.castEnabled.value) {
                        val targetMs = screenCastController.castIntervalMs.value
                        if (elapsedMs >= targetMs) break
                        val step = minOf(1_000L, targetMs - elapsedMs)
                        delay(step)
                        elapsedMs += step
                    }
                } else {
                    delay(5_000L)
                }
            } else {
                delay(2_000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        acquireLocks()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        unregisterNetworkCallback()
        releaseLocks()
        scope.cancel()
        BridgeStatusStore.error("Bridge stopped. Reopen FeedPilot to reconnect.")
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Keep the bridge alive when the user only clears Recents. Android still stops this
        // after a real force-stop, which is the intended hard off switch.
        scope.launch { if (runner.isBridgeEnabled()) start(this@FeedBridgeService) }
    }

    private suspend fun heartbeatLoop() {
        while (scope.isActive) {
            try {
                if (!runner.isBridgeEnabled()) {
                    return
                }
                if (!hasActiveNetworkTransport()) {
                    BridgeStatusStore.offline()
                    withTimeoutOrNull(3_000L) { heartbeatSignal.receive() }
                    continue
                }
                withTimeoutOrNull(HEARTBEAT_TIMEOUT_MS) {
                    runner.heartbeat()
                }
                withTimeoutOrNull(HEARTBEAT_DELAY_MS) { heartbeatSignal.receive() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Feed bridge heartbeat loop failed", e)
                withTimeoutOrNull(HEARTBEAT_DELAY_MS) { heartbeatSignal.receive() }
            }
        }
    }

    private suspend fun loop() {
        while (scope.isActive) {
            try {
                if (!runner.isBridgeEnabled()) {
                    stopSelf()
                    return
                }
                if (!hasActiveNetworkTransport()) {
                    BridgeStatusStore.offline()
                    withTimeoutOrNull(3_000L) { networkSignal.receive() }
                    continue
                }

                val ranJob = runner.runOneJob()
                val waitTime = if (ranJob) ACTIVE_DELAY_MS else IDLE_DELAY_MS
                withTimeoutOrNull(waitTime) { networkSignal.receive() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Feed bridge loop failed", e)
                BridgeStatusStore.error("Bridge retrying after network error")
                withTimeoutOrNull(ERROR_DELAY_MS) { networkSignal.receive() }
            }
        }
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runner.onNetworkReconnected()
                networkSignal.trySend(Unit)
                heartbeatSignal.trySend(Unit)
            }

            override fun onLost(network: Network) {
                // Only mark offline if NO active internet-capable network remains.
                // Dropping Wi-Fi while mobile data is connected (or vice versa) must not flip offline.
                if (!hasActiveNetworkTransport()) {
                    BridgeStatusStore.offline("No internet connection")
                } else {
                    runner.onNetworkReconnected()
                    networkSignal.trySend(Unit)
                    heartbeatSignal.trySend(Unit)
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val active = cm.activeNetwork
                if (active != null && network != active) return

                if (hasActiveNetworkTransport() || hasInternetConnection()) {
                    runner.onNetworkReconnected()
                    networkSignal.trySend(Unit)
                    heartbeatSignal.trySend(Unit)
                } else {
                    BridgeStatusStore.offline("No internet connection")
                }
            }
        }
        networkCallback = callback
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
        }.onFailure { Log.w(TAG, "Could not register network callback", it) }
    }

    private fun unregisterNetworkCallback() {
        networkCallback?.let { cb ->
            runCatching {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            }
        }
        networkCallback = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                Constants.FEED_BRIDGE_CHANNEL_ID,
                "Feed bridge",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setBlockable(true)
            }
        )
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timeout reached for fgsType=$fgsType, stopping service")
        BridgeStatusStore.error("Bridge service timed out by system")
        stopSelf()
    }

    private fun startForegroundCompat(notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                ServiceCompat.startForeground(
                    this,
                    notificationId,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
                return true
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to start foreground with specialUse, attempting fallback", e)
            }
        }
        return try {
            // Android 15+ caps dataSync at a few hours and then refuses to start it ("Time limit
            // already exhausted"), so never fall back to it there - specialUse has no cap.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                throw IllegalStateException("specialUse foreground start failed; dataSync is time-limited on this Android version")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    notificationId,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(notificationId, notification)
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start foreground service", e)
            BridgeStatusStore.error("Bridge service start failed: ${e.message}")
            stopSelf()
            false
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, Constants.FEED_BRIDGE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Bridge mode on")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(false)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (wakeLock?.isHeld != true) {
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:FeedBridge")?.apply {
                setReferenceCounted(false)
                runCatching { acquire() }
                    .onFailure { Log.w(TAG, "Could not acquire feed bridge wake lock", it) }
            }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(wifiMode, "$packageName:FeedBridgeWifi")?.apply {
                setReferenceCounted(false)
                runCatching { acquire() }
                    .onFailure { Log.w(TAG, "Could not acquire feed bridge wifi lock", it) }
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
            wifiLock?.let { if (it.isHeld) it.release() }
            wifiLock = null
        }.onFailure { Log.w(TAG, "Could not release feed bridge locks", it) }
    }

    companion object {
        private const val TAG = "FeedBridgeService"
        private const val NOTIFICATION_ID_BASE = 7300
        private const val ACTIVE_DELAY_MS = 250L
        private const val IDLE_DELAY_MS = 100L
        private const val ERROR_DELAY_MS = 10_000L
        private const val HEARTBEAT_DELAY_MS = 5_000L
        private const val HEARTBEAT_TIMEOUT_MS = 10_000L

        fun start(context: Context) {
            val intent = Intent(context, FeedBridgeService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "Could not start feed bridge foreground service", it) }
        }
    }
}
