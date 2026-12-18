package com.feedpilot.client.service

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ScreenCastController @Inject constructor() {

    private val _castEnabled = MutableStateFlow(true)
    val castEnabled: StateFlow<Boolean> = _castEnabled.asStateFlow()

    private val _viewerCount = MutableStateFlow(0)
    val viewerCount: StateFlow<Int> = _viewerCount.asStateFlow()

    private val _hasProjection = MutableStateFlow(false)
    val hasProjection: StateFlow<Boolean> = _hasProjection.asStateFlow()

    @Volatile var resultCode: Int = 0
        private set

    @Volatile var resultData: Intent? = null
        private set

    fun onPermissionGranted(context: Context, code: Int, data: Intent) {
        resultCode = code
        resultData = data
        _hasProjection.value = true
        ScreenCastService.start(context)
    }

    fun setCastEnabled(enabled: Boolean) {
        _castEnabled.value = enabled
    }

    fun setViewerCount(count: Int) {
        _viewerCount.value = count.coerceAtLeast(0)
    }

    fun clearProjection(context: Context) {
        resultCode = 0
        resultData = null
        _hasProjection.value = false
        _viewerCount.value = 0
        ScreenCastService.stop(context)
    }
}
