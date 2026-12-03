package com.feedpilot.client.feature.devices

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.feedpilot.client.common.Resource
import com.feedpilot.client.data.remote.AddPoolSessionItem
import com.feedpilot.client.data.remote.AddPoolSessionsRequest
import com.feedpilot.client.data.remote.ExceptionUsersApi
import com.feedpilot.client.data.remote.FeedStatsResponse
import com.feedpilot.client.data.remote.PoolAdminLoginRequest
import com.feedpilot.client.data.remote.PoolSessionDto
import com.feedpilot.client.data.remote.UpdatePoolSessionRequest
import com.feedpilot.client.data.remote.dto.DeviceListItemDto
import com.feedpilot.client.data.remote.dto.PagedDevicesDto
import com.feedpilot.client.data.repository.DeviceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import retrofit2.HttpException
import javax.inject.Inject

data class DevicesUiState(
    val items: List<DeviceListItemDto> = emptyList(),
    val total: Int = 0,
    val page: Int = 1,
    val pageSize: Int = 20,
    val totalPages: Int = 1,
    val searchQuery: String = "",
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val onlineCount: Int = 0,
    val bridgeOnCount: Int = 0,
    val feedStats: FeedStatsResponse? = null,
    val statsLoading: Boolean = false,
    val statsError: String? = null,
    val statsRange: String = "all",
    val statsFromDate: String? = null,
    val statsToDate: String? = null,
    val poolUnlocked: Boolean = false,
    val poolUnlocking: Boolean = false,
    val poolAuthError: String? = null,
    val poolSessions: List<PoolSessionDto> = emptyList(),
    val poolSearchQuery: String = "",
    val poolLoading: Boolean = false,
    val poolActionBusy: Boolean = false,
    val poolError: String? = null,
    val poolStatusMessage: String? = null,
    val poolCheckResults: Map<String, String> = emptyMap(),
    val poolViewingSession: PoolSessionDto? = null,
    val poolViewingCookies: String? = null,
    val poolViewerLoading: Boolean = false
)

@HiltViewModel
class DevicesViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
    private val exceptionUsersApi: ExceptionUsersApi
) : ViewModel() {

    private val _uiState = MutableStateFlow(DevicesUiState())
    val uiState: StateFlow<DevicesUiState> = _uiState.asStateFlow()

    private var debounceJob: Job? = null
    // Kept strictly in memory so a killed/backgrounded session requires re-entering the passcode.
    private var poolAdminToken: String? = null

    init {
        loadDevices(page = 1)
        loadFeedStats()
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
        debounceJob?.cancel()
        debounceJob = viewModelScope.launch {
            delay(400)
            loadDevices(page = 1)
        }
    }

    fun clearSearch() {
        _uiState.value = _uiState.value.copy(searchQuery = "")
        loadDevices(page = 1)
    }

    fun loadPage(page: Int) {
        loadDevices(page = page)
    }

    fun nextPage() {
        val current = _uiState.value
        if (current.page < current.totalPages) {
            loadDevices(page = current.page + 1)
        }
    }

    fun prevPage() {
        val current = _uiState.value
        if (current.page > 1) {
            loadDevices(page = current.page - 1)
        }
    }

    fun refresh() {
        loadDevices(page = _uiState.value.page)
        loadFeedStats()
        if (_uiState.value.poolUnlocked) {
            loadPoolSessions(silent = true)
        }
    }

    fun unlockPool(passcode: String) {
        val clean = passcode.trim()
        if (clean.isBlank()) {
            _uiState.value = _uiState.value.copy(poolAuthError = "Enter admin dashboard passcode.")
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(poolUnlocking = true, poolAuthError = null)
            try {
                val res = exceptionUsersApi.loginPoolAdmin(PoolAdminLoginRequest(clean))
                val token = res.token?.takeIf { res.success && it.isNotBlank() }
                if (token == null) {
                    _uiState.value = _uiState.value.copy(
                        poolUnlocking = false,
                        poolAuthError = res.error ?: "Incorrect passcode."
                    )
                    return@launch
                }
                poolAdminToken = token
                _uiState.value = _uiState.value.copy(
                    poolUnlocked = true,
                    poolUnlocking = false,
                    poolAuthError = null,
                    poolError = null
                )
                loadPoolSessions()
            } catch (e: HttpException) {
                val msg = when (e.code()) {
                    401 -> "Incorrect passcode."
                    503 -> "Admin passcode is not configured on server."
                    else -> "Unlock failed (HTTP ${e.code()})."
                }
                _uiState.value = _uiState.value.copy(poolUnlocking = false, poolAuthError = msg)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    poolUnlocking = false,
                    poolAuthError = e.message ?: "Network error while unlocking."
                )
            }
        }
    }

    fun lockPool() {
        val token = poolAdminToken
        poolAdminToken = null
        _uiState.value = _uiState.value.copy(
            poolUnlocked = false,
            poolSessions = emptyList(),
            poolCheckResults = emptyMap(),
            poolAuthError = null,
            poolError = null,
            poolStatusMessage = null
        )
        if (!token.isNullOrBlank()) {
            viewModelScope.launch {
                runCatching { exceptionUsersApi.logoutPoolAdmin(token) }
            }
        }
    }

    fun onPoolSearchChanged(query: String) {
        _uiState.value = _uiState.value.copy(poolSearchQuery = query)
    }

    fun clearPoolStatusMessage() {
        _uiState.value = _uiState.value.copy(poolStatusMessage = null, poolError = null)
    }

    fun loadPoolSessions(silent: Boolean = false) {
        val token = poolAdminToken
        if (token.isNullOrBlank()) {
            handlePoolUnauthorized()
            return
        }
        viewModelScope.launch {
            if (!silent) {
                _uiState.value = _uiState.value.copy(poolLoading = true, poolError = null)
            }
            try {
                val res = exceptionUsersApi.listPoolSessions(token)
                _uiState.value = _uiState.value.copy(
                    poolSessions = res.sessions,
                    poolLoading = false,
                    poolError = null
                )
            } catch (e: HttpException) {
                if (e.code() == 401) {
                    handlePoolUnauthorized("Session locked due to inactivity. Re-enter passcode.")
                } else {
                    _uiState.value = _uiState.value.copy(
                        poolLoading = false,
                        poolError = "Failed to load pool sessions (HTTP ${e.code()})."
                    )
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    poolLoading = false,
                    poolError = e.message ?: "Failed to load pool sessions."
                )
            }
        }
    }

    fun addPoolSessions(label: String?, rawInput: String, onSuccess: () -> Unit) {
        val token = poolAdminToken
        if (token.isNullOrBlank()) {
            handlePoolUnauthorized()
            return
        }
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) {
            _uiState.value = _uiState.value.copy(poolError = "Paste a sessionid or cookie string.")
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(poolActionBusy = true, poolError = null, poolStatusMessage = null)
            try {
                val cleanLabel = label?.trim()?.takeIf { it.isNotBlank() }
                val body = if (trimmed.contains("\n") && cleanLabel == null) {
                    AddPoolSessionsRequest(raw = trimmed)
                } else {
                    AddPoolSessionsRequest(sessions = listOf(AddPoolSessionItem(label = cleanLabel, sessionid = trimmed)))
                }
                val res = exceptionUsersApi.addPoolSessions(token, body)
                _uiState.value = _uiState.value.copy(
                    poolActionBusy = false,
                    poolStatusMessage = "Added ${res.added} session(s) (skipped ${res.skipped})."
                )
                onSuccess()
                loadPoolSessions(silent = true)
            } catch (e: HttpException) {
                if (e.code() == 401) {
                    handlePoolUnauthorized("Session locked due to inactivity. Re-enter passcode.")
                } else {
                    _uiState.value = _uiState.value.copy(
                        poolActionBusy = false,
                        poolError = "Failed to add session (HTTP ${e.code()})."
                    )
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    poolActionBusy = false,
                    poolError = e.message ?: "Failed to add session."
                )
            }
        }
    }

    fun updatePoolSession(id: String, label: String?, sessionid: String?, onSuccess: () -> Unit) {
        val token = poolAdminToken
        if (token.isNullOrBlank()) {
            handlePoolUnauthorized()
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(poolActionBusy = true, poolError = null, poolStatusMessage = null)
            try {
                exceptionUsersApi.updatePoolSession(
                    token = token,
                    id = id,
                    body = UpdatePoolSessionRequest(
                        label = label?.trim(),
                        sessionid = sessionid?.trim()?.takeIf { it.isNotBlank() }
                    )
                )
                _uiState.value = _uiState.value.copy(
                    poolActionBusy = false,
                    poolStatusMessage = "Pool session updated."
                )
                onSuccess()
                loadPoolSessions(silent = true)
            } catch (e: HttpException) {
                if (e.code() == 401) {
                    handlePoolUnauthorized("Session locked due to inactivity. Re-enter passcode.")
                } else {
                    _uiState.value = _uiState.value.copy(
                        poolActionBusy = false,
                        poolError = "Failed to update session (HTTP ${e.code()})."
                    )
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    poolActionBusy = false,
                    poolError = e.message ?: "Failed to update session."
                )
            }
        }
    }

    fun deletePoolSession(id: String) {
        val token = poolAdminToken
        if (token.isNullOrBlank()) {
            handlePoolUnauthorized()
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(poolActionBusy = true, poolError = null, poolStatusMessage = null)
            try {
                exceptionUsersApi.deletePoolSession(token, id)
                _uiState.value = _uiState.value.copy(
                    poolActionBusy = false,
                    poolStatusMessage = "Session removed from pool."
                )
                loadPoolSessions(silent = true)
            } catch (e: HttpException) {
                if (e.code() == 401) {
                    handlePoolUnauthorized("Session locked due to inactivity. Re-enter passcode.")
                } else {
                    _uiState.value = _uiState.value.copy(
                        poolActionBusy = false,
                        poolError = "Failed to delete session (HTTP ${e.code()})."
                    )
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    poolActionBusy = false,
                    poolError = e.message ?: "Failed to delete session."
                )
            }
        }
    }

    fun checkPoolSession(id: String) {
        val token = poolAdminToken
        if (token.isNullOrBlank()) {
            handlePoolUnauthorized()
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                poolCheckResults = _uiState.value.poolCheckResults + (id to "Checking...")
            )
            try {
                val res = exceptionUsersApi.checkPoolSession(token, id)
                val isOk = res.valid == true || res.ok == true || (res.success && res.error.isNullOrBlank())
                val statusText = when {
                    isOk -> buildString {
                        append("Valid")
                        if (!res.username.isNullOrBlank()) append(" (@${res.username})")
                    }
                    !res.status.isNullOrBlank() -> res.status
                    !res.error.isNullOrBlank() -> res.error
                    else -> "Invalid"
                }
                _uiState.value = _uiState.value.copy(
                    poolCheckResults = _uiState.value.poolCheckResults + (id to statusText)
                )
            } catch (e: HttpException) {
                if (e.code() == 401) {
                    handlePoolUnauthorized("Session locked due to inactivity. Re-enter passcode.")
                } else {
                    _uiState.value = _uiState.value.copy(
                        poolCheckResults = _uiState.value.poolCheckResults + (id to "HTTP ${e.code()}")
                    )
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    poolCheckResults = _uiState.value.poolCheckResults + (id to (e.message ?: "Check failed"))
                )
            }
        }
    }

    fun openPoolSessionViewer(session: PoolSessionDto) {
        val token = poolAdminToken
        if (token.isNullOrBlank()) {
            handlePoolUnauthorized()
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                poolViewingSession = session,
                poolViewingCookies = null,
                poolViewerLoading = true,
                poolError = null
            )
            try {
                val res = exceptionUsersApi.getPoolSessionCookies(token, session.id)
                val header = res.cookies
                    .filter { it.name.isNotBlank() && it.value.isNotBlank() }
                    .joinToString("; ") { "${it.name.trim()}=${it.value.trim()}" }
                _uiState.value = _uiState.value.copy(
                    poolViewingCookies = header,
                    poolViewerLoading = false
                )
            } catch (e: HttpException) {
                if (e.code() == 401) {
                    closePoolSessionViewer()
                    handlePoolUnauthorized("Session locked due to inactivity. Re-enter passcode.")
                } else {
                    _uiState.value = _uiState.value.copy(
                        poolViewingCookies = "",
                        poolViewerLoading = false
                    )
                }
            } catch (_: Exception) {
                _uiState.value = _uiState.value.copy(
                    poolViewingCookies = "",
                    poolViewerLoading = false
                )
            }
        }
    }

    fun closePoolSessionViewer() {
        _uiState.value = _uiState.value.copy(
            poolViewingSession = null,
            poolViewingCookies = null,
            poolViewerLoading = false
        )
    }

    fun savePoolWebViewSession(sessionId: String, label: String?, cookieHeader: String) {
        val token = poolAdminToken
        if (token.isNullOrBlank()) {
            closePoolSessionViewer()
            handlePoolUnauthorized()
            return
        }
        viewModelScope.launch {
            try {
                exceptionUsersApi.updatePoolSession(
                    token = token,
                    id = sessionId,
                    body = UpdatePoolSessionRequest(
                        label = label,
                        sessionid = cookieHeader
                    )
                )
                _uiState.value = _uiState.value.copy(
                    poolStatusMessage = "Fresh session saved for ${label?.takeIf { it.isNotBlank() } ?: sessionId}."
                )
                loadPoolSessions(silent = true)
            } catch (e: HttpException) {
                if (e.code() == 401) {
                    closePoolSessionViewer()
                    handlePoolUnauthorized("Session locked due to inactivity. Re-enter passcode.")
                } else {
                    _uiState.value = _uiState.value.copy(
                        poolError = "Failed to save session (HTTP ${e.code()})."
                    )
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    poolError = e.message ?: "Failed to save session."
                )
            }
        }
    }

    private fun handlePoolUnauthorized(message: String = "Enter admin dashboard passcode.") {
        poolAdminToken = null
        _uiState.value = _uiState.value.copy(
            poolUnlocked = false,
            poolLoading = false,
            poolActionBusy = false,
            poolSessions = emptyList(),
            poolAuthError = message
        )
    }

    fun selectStatsRange(range: String) {
        _uiState.value = _uiState.value.copy(
            statsRange = range,
            statsFromDate = if (range == "custom") _uiState.value.statsFromDate else null,
            statsToDate = if (range == "custom") _uiState.value.statsToDate else null
        )
        loadFeedStats()
    }

    fun selectCustomDateRange(fromIso: String, toIso: String) {
        _uiState.value = _uiState.value.copy(
            statsRange = "custom",
            statsFromDate = fromIso,
            statsToDate = toIso
        )
        loadFeedStats()
    }

    fun loadFeedStats(silent: Boolean = false) {
        val state = _uiState.value
        viewModelScope.launch {
            if (!silent) {
                _uiState.value = _uiState.value.copy(statsLoading = true, statsError = null)
            }
            try {
                val stats = exceptionUsersApi.getFeedStats(
                    range = state.statsRange,
                    from = state.statsFromDate,
                    to = state.statsToDate
                )
                _uiState.value = _uiState.value.copy(
                    feedStats = stats,
                    statsLoading = false,
                    statsError = null
                )
            } catch (e: Exception) {
                if (!silent || _uiState.value.feedStats == null) {
                    _uiState.value = _uiState.value.copy(
                        statsLoading = false,
                        statsError = e.message ?: "Failed to load request statistics"
                    )
                }
            }
        }
    }

    private fun loadDevices(page: Int) {
        viewModelScope.launch {
            val query = _uiState.value.searchQuery.trim()
            _uiState.value = _uiState.value.copy(isLoading = true, errorMessage = null)

            when (val res = deviceRepository.getDevices(search = query, page = page, pageSize = 20)) {
                is Resource.Success -> {
                    val paged = res.data
                    val totalPages = maxOf(1, (paged.total + paged.pageSize - 1) / paged.pageSize)
                    val onlineCount = paged.items.count { it.isOnline }
                    val bridgeOnCount = paged.items.count { it.bridgeEnabled }

                    _uiState.value = _uiState.value.copy(
                        items = paged.items,
                        total = paged.total,
                        page = paged.page,
                        pageSize = paged.pageSize,
                        totalPages = totalPages,
                        isLoading = false,
                        errorMessage = null,
                        onlineCount = onlineCount,
                        bridgeOnCount = bridgeOnCount
                    )
                }
                is Resource.Error -> {
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        errorMessage = res.message
                    )
                }
                is Resource.Loading -> {
                    _uiState.value = _uiState.value.copy(isLoading = true)
                }
            }
        }
    }
}
