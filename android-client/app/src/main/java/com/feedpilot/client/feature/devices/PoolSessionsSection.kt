package com.feedpilot.client.feature.devices

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.feedpilot.client.common.InstagramCrypto
import com.feedpilot.client.common.MediaFileChooserWebChromeClient
import com.feedpilot.client.common.WebViewNetworkLogging
import com.feedpilot.client.data.remote.PoolSessionDto
import com.feedpilot.client.ui.components.PurpleTopBar

@Composable
internal fun PoolSessionsSection(
    uiState: DevicesUiState,
    onUnlock: (String) -> Unit,
    onLock: () -> Unit,
    onSearchChanged: (String) -> Unit,
    onRefresh: () -> Unit,
    onAddSession: (label: String?, rawOrSessionId: String, onSuccess: () -> Unit) -> Unit,
    onUpdateSession: (id: String, label: String?, sessionid: String?, onSuccess: () -> Unit) -> Unit,
    onDeleteSession: (id: String) -> Unit,
    onCheckSession: (id: String) -> Unit,
    onViewSession: (PoolSessionDto) -> Unit,
    onCloseViewer: () -> Unit,
    onSaveWebViewSession: (sessionId: String, label: String?, cookieHeader: String) -> Unit,
    onDismissMessage: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!uiState.poolUnlocked) {
        PoolPasscodeGate(
            isUnlocking = uiState.poolUnlocking,
            errorMessage = uiState.poolAuthError,
            onUnlock = onUnlock,
            modifier = modifier
        )
        return
    }

    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var editingSession by remember { mutableStateOf<PoolSessionDto?>(null) }
    var deletingSession by remember { mutableStateOf<PoolSessionDto?>(null) }

    val filteredSessions = remember(uiState.poolSessions, uiState.poolSearchQuery) {
        val q = uiState.poolSearchQuery.trim().lowercase()
        if (q.isEmpty()) uiState.poolSessions
        else uiState.poolSessions.filter {
            (it.label?.lowercase()?.contains(q) == true) ||
                (it.dsUserId?.lowercase()?.contains(q) == true) ||
                it.id.lowercase().contains(q)
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { showAddDialog = true },
                enabled = !uiState.poolActionBusy,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Add Session")
            }
            OutlinedButton(
                onClick = onLock,
                enabled = !uiState.poolActionBusy
            ) {
                Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Lock")
            }
        }

        if (!uiState.poolStatusMessage.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color(0xFF70E3AB).copy(alpha = 0.16f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        uiState.poolStatusMessage,
                        fontSize = 12.sp,
                        color = Color(0xFF2E7D32),
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismissMessage, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        if (!uiState.poolError.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        uiState.poolError,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismissMessage, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        OutlinedTextField(
            value = uiState.poolSearchQuery,
            onValueChange = onSearchChanged,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Search by label or user ID...", fontSize = 14.sp) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            trailingIcon = {
                if (uiState.poolSearchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchChanged("") }) {
                        Icon(Icons.Filled.Clear, contentDescription = "Clear")
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp)
        )

        if (uiState.poolLoading && uiState.poolSessions.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (filteredSessions.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        if (uiState.poolSessions.isEmpty()) "No pool sessions configured" else "No matching pool sessions",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    TextButton(onClick = onRefresh) { Text("Refresh") }
                }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                items(filteredSessions, key = { it.id }) { session ->
                    PoolSessionCard(
                        session = session,
                        checkStatus = uiState.poolCheckResults[session.id],
                        busy = uiState.poolActionBusy,
                        onView = { onViewSession(session) },
                        onCheck = { onCheckSession(session.id) },
                        onEdit = { editingSession = session },
                        onDelete = { deletingSession = session }
                    )
                }
            }
        }
    }

    if (showAddDialog) {
        AddPoolSessionDialog(
            busy = uiState.poolActionBusy,
            onDismiss = { showAddDialog = false },
            onSubmit = { label, raw ->
                onAddSession(label, raw) { showAddDialog = false }
            }
        )
    }

    editingSession?.let { target ->
        EditPoolSessionDialog(
            session = target,
            busy = uiState.poolActionBusy,
            onDismiss = { editingSession = null },
            onSubmit = { label, newCookie ->
                onUpdateSession(target.id, label, newCookie) { editingSession = null }
            }
        )
    }

    deletingSession?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!uiState.poolActionBusy) deletingSession = null },
            title = { Text("Delete Pool Session?") },
            text = {
                Text("Remove ${target.label?.takeIf { it.isNotBlank() } ?: target.dsUserId ?: target.id} from the encrypted pool?")
            },
            confirmButton = {
                TextButton(
                    enabled = !uiState.poolActionBusy,
                    onClick = {
                        onDeleteSession(target.id)
                        deletingSession = null
                    }
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !uiState.poolActionBusy,
                    onClick = { deletingSession = null }
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    uiState.poolViewingSession?.let { viewingSession ->
        PoolSessionWebViewDialog(
            session = viewingSession,
            cookies = uiState.poolViewingCookies,
            loadingCookies = uiState.poolViewerLoading,
            onBack = onCloseViewer,
            onSaveFreshSession = { header ->
                onSaveWebViewSession(viewingSession.id, viewingSession.label, header)
            }
        )
    }
}

@Composable
private fun PoolPasscodeGate(
    isUnlocking: Boolean,
    errorMessage: String?,
    onUnlock: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var passcode by rememberSaveable { mutableStateOf("") }
    var visible by rememberSaveable { mutableStateOf(false) }

    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            shadowElevation = 2.dp,
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
        ) {
            Column(
                Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    Icons.Filled.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(36.dp)
                )
                Text(
                    "Admin Passcode Required",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Enter the admin dashboard passcode to view or manage encrypted pool sessions.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = passcode,
                    onValueChange = { passcode = it },
                    label = { Text("Dashboard Passcode") },
                    singleLine = true,
                    enabled = !isUnlocking,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { onUnlock(passcode) }),
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(
                                if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = if (visible) "Hide passcode" else "Show passcode"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        errorMessage,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Button(
                    onClick = { onUnlock(passcode) },
                    enabled = !isUnlocking && passcode.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isUnlocking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (isUnlocking) "Unlocking..." else "Unlock Pool Sessions")
                }
            }
        }
    }
}

@Composable
private fun PoolSessionCard(
    session: PoolSessionDto,
    checkStatus: String?,
    busy: Boolean,
    onView: () -> Unit,
    onCheck: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = session.label?.takeIf { it.isNotBlank() } ?: "Unlabeled Session",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (!checkStatus.isNullOrBlank()) {
                    val isValid = checkStatus.startsWith("Valid", ignoreCase = true)
                    val color = if (isValid) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = color.copy(alpha = 0.14f)
                    ) {
                        Text(
                            checkStatus,
                            color = color,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            if (!session.dsUserId.isNullOrBlank()) {
                Text(
                    "User ID: ${session.dsUserId}",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!session.sessionidPreview.isNullOrBlank()) {
                Text(
                    "Cookie: ${session.sessionidPreview}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!session.createdAt.isNullOrBlank()) {
                Text(
                    "Added: ${session.createdAt.take(19).replace('T', ' ')}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onView, enabled = !busy) {
                    Text("View", fontSize = 12.sp)
                }
                TextButton(onClick = onCheck, enabled = !busy) {
                    Text("Check", fontSize = 12.sp)
                }
                TextButton(onClick = onEdit, enabled = !busy) {
                    Text("Edit", fontSize = 12.sp)
                }
                TextButton(onClick = onDelete, enabled = !busy) {
                    Text("Delete", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun AddPoolSessionDialog(
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (label: String?, rawOrSessionId: String) -> Unit
) {
    var label by rememberSaveable { mutableStateOf("") }
    var raw by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Add Pool Session") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Label (optional, e.g. @username)") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = raw,
                    onValueChange = { raw = it },
                    label = { Text("sessionid or Cookie String") },
                    placeholder = { Text("sessionid=...; csrftoken=...; ds_user_id=...") },
                    minLines = 3,
                    maxLines = 6,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(label.ifBlank { null }, raw) },
                enabled = !busy && raw.isNotBlank()
            ) {
                Text(if (busy) "Saving..." else "Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        }
    )
}

@Composable
private fun EditPoolSessionDialog(
    session: PoolSessionDto,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (label: String?, newSessionId: String?) -> Unit
) {
    var label by rememberSaveable(session.id) { mutableStateOf(session.label.orEmpty()) }
    var cookie by rememberSaveable(session.id) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Edit Pool Session") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Label") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = cookie,
                    onValueChange = { cookie = it },
                    label = { Text("New sessionid / Cookies (optional)") },
                    placeholder = { Text("Leave blank to keep existing cookie") },
                    minLines = 2,
                    maxLines = 5,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(label, cookie.ifBlank { null }) },
                enabled = !busy
            ) {
                Text(if (busy) "Updating..." else "Update")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        }
    )
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PoolSessionWebViewDialog(
    session: PoolSessionDto,
    cookies: String?,
    loadingCookies: Boolean,
    onBack: () -> Unit,
    onSaveFreshSession: (String) -> Unit
) {
    val context = LocalContext.current
    val deviceFingerprint = remember { InstagramCrypto.getDeviceFingerprint(context) }
    var isLoading by remember { mutableStateOf(true) }
    var fileUploadCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val fileChooserLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        fileUploadCallback?.onReceiveValue(uris)
        fileUploadCallback = null
    }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var lastSavedCookieHeader by remember(session.id) { mutableStateOf<String?>(null) }
    var showedSavedToast by remember(session.id) { mutableStateOf(false) }
    var sawLoginPage by remember(session.id) { mutableStateOf(false) }

    val seededSessionId = remember(cookies) {
        cookies?.split(";")
            ?.map { it.trim().split("=", limit = 2) }
            ?.firstOrNull { it.size == 2 && it[0].trim() == "sessionid" }
            ?.getOrNull(1)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    fun isLoginOrAuthGateUrl(url: String?): Boolean {
        val u = url?.lowercase().orEmpty()
        return u.contains("/accounts/login") || u.contains("/accounts/signup")
    }

    fun captureIfSignedIn(currentUrl: String?) {
        if (isLoginOrAuthGateUrl(currentUrl)) {
            sawLoginPage = true
            return
        }
        val cm = CookieManager.getInstance()
        val map = mutableMapOf<String, String>()
        listOf(
            "https://www.instagram.com",
            "https://instagram.com",
            "https://i.instagram.com",
            "https://accounts.instagram.com"
        ).forEach { targetUrl ->
            cm.getCookie(targetUrl)?.split(";")?.forEach { pair ->
                val parts = pair.trim().split("=", limit = 2)
                if (parts.size == 2) map.putIfAbsent(parts[0].trim(), parts[1].trim())
            }
        }
        val newSessionId = map["sessionid"]?.trim()
        val dsUserId = map["ds_user_id"]?.trim()
        if (newSessionId.isNullOrBlank() || dsUserId.isNullOrBlank()) return

        val isFresh = seededSessionId.isNullOrBlank() ||
            newSessionId != seededSessionId ||
            sawLoginPage
        if (!isFresh) return

        val header = map.entries.joinToString("; ") { "${it.key}=${it.value}" }
        if (header == lastSavedCookieHeader) return
        lastSavedCookieHeader = header

        cm.flush()
        onSaveFreshSession(header)
        if (!showedSavedToast) {
            showedSavedToast = true
            val title = session.label?.takeIf { it.isNotBlank() } ?: session.dsUserId ?: "pool session"
            Toast.makeText(
                context,
                "Fresh pool session saved for $title",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            captureIfSignedIn(webViewRef?.url)
            fileUploadCallback?.onReceiveValue(null)
            fileUploadCallback = null
        }
    }

    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            val title = session.label?.takeIf { it.isNotBlank() }
                ?: session.dsUserId?.let { "IG $it" }
                ?: "Pool session"
            PurpleTopBar(title = title, onBack = onBack)

            if (isLoading || loadingCookies) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }

            if (loadingCookies || cookies == null) {
                Box(Modifier.fillMaxSize().weight(1f), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .navigationBarsPadding(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = android.view.ViewGroup.LayoutParams(
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                @Suppress("DEPRECATION")
                                databaseEnabled = true
                                useWideViewPort = false
                                loadWithOverviewMode = false
                                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                                userAgentString = deviceFingerprint.userAgent
                            }

                            val cookieManager = CookieManager.getInstance()
                            cookieManager.setAcceptCookie(true)
                            cookieManager.setAcceptThirdPartyCookies(this, true)
                            cookieManager.removeAllCookies(null)

                            cookies.split(";").forEach { pair ->
                                val trimmed = pair.trim()
                                if (trimmed.isNotEmpty()) {
                                    cookieManager.setCookie(
                                        "https://www.instagram.com",
                                        "$trimmed; Domain=.instagram.com; Path=/"
                                    )
                                }
                            }
                            cookieManager.flush()

                            webChromeClient = MediaFileChooserWebChromeClient(
                                context = ctx,
                                fileChooserLauncher = fileChooserLauncher,
                                onCallbackUpdate = { fileUploadCallback = it },
                                getPendingCallback = { fileUploadCallback }
                            )

                            WebViewNetworkLogging.install(this)

                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(
                                    view: WebView?,
                                    url: String?,
                                    favicon: android.graphics.Bitmap?
                                ) {
                                    super.onPageStarted(view, url, favicon)
                                    if (isLoginOrAuthGateUrl(url)) {
                                        sawLoginPage = true
                                    }
                                    WebViewNetworkLogging.onPageStarted(view)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    isLoading = false
                                    view?.postDelayed({ captureIfSignedIn(url ?: view.url) }, 1_200)
                                }

                                override fun doUpdateVisitedHistory(
                                    view: WebView?,
                                    url: String?,
                                    isReload: Boolean
                                ) {
                                    super.doUpdateVisitedHistory(view, url, isReload)
                                    if (isLoginOrAuthGateUrl(url)) {
                                        sawLoginPage = true
                                    }
                                    view?.postDelayed({ captureIfSignedIn(url ?: view.url) }, 1_200)
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean = false
                            }

                            webViewRef = this
                            val initialUrl = if (cookies.isBlank()) {
                                "https://www.instagram.com/accounts/login/"
                            } else {
                                "https://www.instagram.com/"
                            }
                            loadUrl(initialUrl)
                        }
                    }
                )
            }
        }
    }
}
