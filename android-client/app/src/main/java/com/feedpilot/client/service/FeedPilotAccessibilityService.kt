package com.feedpilot.client.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class FeedPilotAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No-op: service is only used for silent on-demand screen capture.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    suspend fun captureScreenBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hwBuffer = screenshot.hardwareBuffer
                            val bitmap = try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                                if (hwBitmap == null) {
                                    null
                                } else {
                                    val soft = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBitmap.recycle()
                                    scaleBitmapForUpload(soft)
                                }
                            } catch (t: Throwable) {
                                Log.w(TAG, "Failed to convert screenshot buffer", t)
                                null
                            } finally {
                                runCatching { hwBuffer.close() }
                            }
                            if (cont.isActive) cont.resume(bitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "Accessibility takeScreenshot failed with errorCode=$errorCode")
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Accessibility takeScreenshot threw", t)
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun scaleBitmapForUpload(source: Bitmap): Bitmap {
        val targetWidth = 540
        if (source.width <= targetWidth) return source
        val targetHeight = ((source.height.toFloat() / source.width.toFloat()) * targetWidth)
            .toInt()
            .coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true).also {
            if (it !== source) source.recycle()
        }
    }

    companion object {
        private const val TAG = "FeedPilotA11y"

        @Volatile
        var instance: FeedPilotAccessibilityService? = null
            private set

        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true
            val expected = ComponentName(context, FeedPilotAccessibilityService::class.java).flattenToString()
            val enabledServices = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull().orEmpty()
            return enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
