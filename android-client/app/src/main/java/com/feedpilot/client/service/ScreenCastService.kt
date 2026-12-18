package com.feedpilot.client.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.feedpilot.client.R
import com.feedpilot.client.common.Constants
import com.feedpilot.client.common.DeviceIdentity
import com.feedpilot.client.data.remote.ApiService
import com.feedpilot.client.data.remote.dto.UploadScreenshotRequest
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import javax.inject.Inject

@AndroidEntryPoint
class ScreenCastService : Service() {

    @Inject lateinit var controller: ScreenCastController
    @Inject lateinit var identity: DeviceIdentity
    @Inject lateinit var api: ApiService

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationId by lazy { identity.cloneScopedNotificationId(NOTIFICATION_ID_BASE) }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 540
    private var captureHeight = 960
    private var lastFrameBase64: String? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        if (!startForegroundCompat(buildNotification())) return
        if (!initProjection()) {
            stopSelf()
            return
        }
        scope.launch { screenshotLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        releaseProjection()
        super.onDestroy()
    }

    private fun initProjection(): Boolean {
        val code = controller.resultCode
        val data = controller.resultData
        if (code != Activity.RESULT_OK || data == null) return false

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return false
        val projection = runCatching { mpm.getMediaProjection(code, data) }.getOrNull() ?: return false
        mediaProjection = projection

        val metrics = resources.displayMetrics
        val srcW = metrics.widthPixels.coerceAtLeast(540)
        val srcH = metrics.heightPixels.coerceAtLeast(960)
        captureWidth = 540
        captureHeight = ((srcH.toFloat() / srcW.toFloat()) * captureWidth).toInt().coerceAtLeast(540)

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                controller.clearProjection(this@ScreenCastService)
                stopSelf()
            }
        }, null)

        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "FeedPilotScreenCast",
            captureWidth,
            captureHeight,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )
        return true
    }

    private fun releaseProjection() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    private suspend fun screenshotLoop() {
        // Brief pause after VirtualDisplay creation so the first frame is available
        delay(1_500L)
        while (scope.isActive) {
            if (controller.castEnabled.value) {
                captureAndUploadScreenshot()
                var elapsedMs = 0L
                while (scope.isActive && controller.castEnabled.value) {
                    val targetMs = controller.castIntervalMs.value
                    if (elapsedMs >= targetMs) break
                    val step = minOf(1_000L, targetMs - elapsedMs)
                    delay(step)
                    elapsedMs += step
                }
            } else {
                // Re-check periodically without capturing when disabled from Web Devices panel
                delay(2_000L)
            }
        }
    }

    private suspend fun captureAndUploadScreenshot() {
        val reader = imageReader ?: return
        var image = runCatching { reader.acquireLatestImage() }.getOrNull()
        if (image == null && lastFrameBase64 == null) {
            repeat(5) {
                delay(300L)
                image = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (image != null) return@repeat
            }
        }

        val b64 = if (image != null) {
            val captured = image!!
            try {
                val plane = captured.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * captureWidth
                val rawBitmap = Bitmap.createBitmap(
                    captureWidth + rowPadding / pixelStride,
                    captureHeight,
                    Bitmap.Config.ARGB_8888
                )
                rawBitmap.copyPixelsFromBuffer(buffer)
                val cropped = if (rowPadding > 0) {
                    Bitmap.createBitmap(rawBitmap, 0, 0, captureWidth, captureHeight).also { rawBitmap.recycle() }
                } else {
                    rawBitmap
                }

                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 60, out)
                cropped.recycle()
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP).also { lastFrameBase64 = it }
            } catch (e: Exception) {
                Log.w(TAG, "Screenshot capture failed", e)
                lastFrameBase64
            } finally {
                captured.close()
            }
        } else {
            lastFrameBase64
        } ?: return

        runCatching {
            val resp = api.uploadDeviceScreenshot(
                deviceId = identity.stableAppInstallationId,
                body = UploadScreenshotRequest(
                    frameBase64 = b64,
                    width = captureWidth,
                    height = captureHeight
                )
            )
            if (!resp.isSuccessful) {
                Log.w(TAG, "Screenshot upload HTTP ${resp.code()}")
            }
        }.onFailure { Log.w(TAG, "Screenshot upload failed", it) }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                Constants.FEED_BRIDGE_CHANNEL_ID,
                "Feed bridge",
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun startForegroundCompat(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    notificationId,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(notificationId, notification)
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Could not start ScreenCast foreground service", e)
            stopSelf()
            false
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, Constants.FEED_BRIDGE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Bridge mode on")
            .setContentText("Feed bridge active")
            .setOngoing(false)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val TAG = "ScreenCastService"
        // Share FeedBridgeService's notification ID so Android shows only one "Bridge mode on" notification.
        private const val NOTIFICATION_ID_BASE = 7300
        private const val SCREENSHOT_INTERVAL_MS = 60_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ScreenCastService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCastService::class.java))
        }
    }
}
