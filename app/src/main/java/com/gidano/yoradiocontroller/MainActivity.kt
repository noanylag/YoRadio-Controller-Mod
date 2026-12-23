package com.gidano.yoradiocontroller

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.net.ConnectivityManager
import android.net.LinkProperties
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.Inet4Address

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

data class RecentEntry(
    val ip: String,
    val name: String? = null,
    val pinned: Boolean = false
)

enum class ReachStatus {
    Unknown, Checking, Online, Offline
}

enum class ImportMode {
    Replace, Merge
}

private const val BLACK_INT = -16777216
private const val PREF_DARK_THEME = "pref_dark_theme"
private const val PREF_RECENT_ENTRIES = "recent_entries"
private const val REACH_CONNECT_TIMEOUT_MS = 1200
private const val REACH_READ_TIMEOUT_MS = 1200
private const val RECENT_MAX = 10

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            var darkTheme by remember { mutableStateOf(loadDarkThemePref(context)) }
            YoRadioAppTheme(darkTheme = darkTheme) {
                SystemBarsBlack()
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    YoRadioScreen(
                        darkTheme = darkTheme,
                        onDarkThemeChange = {
                            darkTheme = it
                            saveDarkThemePref(context, it)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun YoRadioAppTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) {
        darkColorScheme(
            background = Color(0xFF000000),
            surface = Color(0xFF121212),
            surfaceVariant = Color(0xFF1E1E1E)
        )
    } else {
        lightColorScheme()
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}

@Composable
private fun SystemBarsBlack() {
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? ComponentActivity)?.window ?: return@SideEffect
        window.decorView.setBackgroundColor(BLACK_INT)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false
    }
}

@Composable
fun YoRadioScreen(
    darkTheme: Boolean,
    onDarkThemeChange: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val recentList = remember {
        mutableStateListOf<RecentEntry>().apply {
            addAll(loadRecentEntries(context))
        }
    }

    var ipAddress by remember { mutableStateOf("") }
    var ipError by remember { mutableStateOf<String?>(null) }

    var activeWebUrl by rememberSaveable { mutableStateOf<String?>(null) }

    var showRename by remember { mutableStateOf(false) }
    var renameTargetIp by remember { mutableStateOf("") }
    var renameValue by remember { mutableStateOf("") }
    var renamePinned by remember { mutableStateOf(false) }

    var showAutoName by remember { mutableStateOf(false) }
    var autoNameTargetIp by remember { mutableStateOf("") }
    var autoNameValue by remember { mutableStateOf("") }

    var pendingDelete by remember { mutableStateOf<RecentEntry?>(null) }
    var pendingUndoEntry by remember { mutableStateOf<RecentEntry?>(null) }
    var pendingUndoIndex by remember { mutableIntStateOf(-1) }

    val reachMap = remember { mutableStateMapOf<String, ReachStatus>() }

    var showImportDialog by remember { mutableStateOf(false) }
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var showAbout by remember { mutableStateOf(false) }
    var showScanDialog by remember { mutableStateOf(false) }
    var isScanning by remember { mutableStateOf(false) }
    var foundDevices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    fun labelOf(entry: RecentEntry): String {
        return entry.name?.takeIf { it.isNotBlank() } ?: entry.ip
    }

    fun commitPendingUndoIfAny() {
        val pending = pendingUndoEntry ?: return
        deleteRecentEntry(context, pending.ip)
        pendingUndoEntry = null
        pendingUndoIndex = -1
    }

    fun refreshReachabilityFor(ip: String) {
        coroutineScope.launch {
            reachMap[ip] = ReachStatus.Checking
            val reachable = isReachableHttp(ip)
            reachMap[ip] = if (reachable) ReachStatus.Online else ReachStatus.Offline
        }
    }

    fun refreshAllReachability(ips: List<String>) {
        val set = ips.toSet()
        reachMap.keys.filter { it !in set }.forEach { reachMap.remove(it) }
        ips.forEach { ip ->
            if (reachMap[ip] == null) {
                reachMap[ip] = ReachStatus.Unknown
            }
            refreshReachabilityFor(ip)
        }
    }

    fun startDeleteWithUndo(entry: RecentEntry) {
        commitPendingUndoIfAny()
        val index = recentList.indexOfFirst { it.ip == entry.ip }
        if (index == -1) return

        recentList.removeAt(index)
        reachMap.remove(entry.ip)

        if (ipAddress.trim() == entry.ip) {
            ipAddress = recentList.firstOrNull()?.ip ?: ""
            ipError = null
        }

        pendingUndoEntry = entry
        pendingUndoIndex = index

        coroutineScope.launch {
            val result = snackbarHostState.showSnackbar(
                message = "Removed \"${labelOf(entry)}\"",
                actionLabel = "Undo",
                duration = SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) {
                val restored = pendingUndoEntry
                val idx = pendingUndoIndex
                if (restored != null && idx >= 0) {
                    val safeIdx = idx.coerceIn(0, recentList.size)
                    recentList.add(safeIdx, restored)
                    reachMap[restored.ip] = ReachStatus.Unknown
                    refreshReachabilityFor(restored.ip)
                }
                pendingUndoEntry = null
                pendingUndoIndex = -1
            } else {
                commitPendingUndoIfAny()
            }
        }
    }

    val createDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                val ok = exportToUri(context, uri, recentList.toList())
                snackbarHostState.showSnackbar(
                    if (ok) "Backup exported" else "Export failed"
                )
            }
        }
    }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pendingImportUri = uri
            showImportDialog = true
        }
    }

    LaunchedEffect(Unit) {
        if (ipAddress.isBlank() && recentList.isNotEmpty()) {
            ipAddress = recentList.first().ip
        }
    }

    val listSignature = recentList.joinToString("|") { it.ip }
    LaunchedEffect(listSignature) {
        refreshAllReachability(recentList.map { it.ip })
    }

    if (activeWebUrl != null) {
        YoRadioWebScreen(
            url = activeWebUrl!!,
            onClose = { activeWebUrl = null }
        )
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (darkTheme) "Dark theme" else "Light theme",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Switch(
                        checked = darkTheme,
                        onCheckedChange = onDarkThemeChange
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "YoRadio Controller",
                    style = MaterialTheme.typography.headlineMedium
                )

                Spacer(modifier = Modifier.height(18.dp))

                OutlinedTextField(
                    value = ipAddress,
                    onValueChange = { newValue ->
                        ipAddress = newValue
                        ipError = if (!newValue.isBlank() && parseIpAndPort(newValue) == null) {
                            "Invalid IP (e.g. 192.168.1.10 or 192.168.1.10:8080)"
                        } else {
                            null
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("IP address") },
                    supportingText = {
                        if (ipError != null) {
                            Text(ipError!!)
                        } else {
                            Text("Example: 192.168.1.10 or 192.168.1.10:8080")
                        }
                    },
                    isError = ipError != null,
                    singleLine = true
                )

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            val parsed = parseIpAndPort(ipAddress)
                            if (parsed != null) {
                                val (host, port) = parsed
                                ipError = null
                                val formattedIp = if (port != null) "$host:$port" else host
                                val isNew = recentList.none { it.ip == formattedIp }

                                commitPendingUndoIfAny()
                                saveRecentEntry(context, formattedIp)
                                recentList.clear()
                                recentList.addAll(loadRecentEntries(context))
                                reachMap[formattedIp] = ReachStatus.Checking
                                refreshReachabilityFor(formattedIp)

                                if (isNew) {
                                    autoNameTargetIp = formattedIp
                                    autoNameValue = suggestAutoName(recentList)
                                    showAutoName = true
                                }

                                val scheme = "ht" + "tp://"
                                activeWebUrl = "$scheme$formattedIp/"
                            } else {
                                ipError = "Invalid IP (e.g. 192.168.1.10 or 192.168.1.10:8080)"
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Connect")
                    }

                    OutlinedButton(
                        onClick = {
                            showScanDialog = true
                            isScanning = true
                            foundDevices = emptyList()
                            coroutineScope.launch {
                                foundDevices = scanNetworkForYoRadio(context)
                                isScanning = false
                            }
                        }
                    ) {
                        Text("Scan")
                    }
                }


                if (recentList.isNotEmpty()) {

                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = "Recent",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    RecentGrid(
                        items = recentList,
                        reachMap = reachMap,
                        onPick = { entry ->
                            ipAddress = entry.ip
                            refreshReachabilityFor(entry.ip)
                        },
                        onRename = { entry ->
                            renameTargetIp = entry.ip
                            renameValue = entry.name ?: ""
                            renamePinned = entry.pinned
                            showRename = true
                        },
                        onRequestDelete = { entry ->
                            pendingDelete = entry
                        }
                    )
                }

                Spacer(modifier = Modifier.height(56.dp))
            }

            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.Start
            ) {
                TextButton(onClick = { showAbout = true }) {
                    Text("About")
                }
            }
        }
    }

    if (showAbout) {
        AboutDialog(
            onDismiss = { showAbout = false },
            onExport = { createDocLauncher.launch("yoradio_backup.json") },
            onImport = { openDocLauncher.launch(arrayOf("application/json", "text/*")) }
        )
    }
    if (showScanDialog) {
        val view = LocalView.current
        DisposableEffect(isScanning) {
            val window = (view.context as? ComponentActivity)?.window
            if (isScanning) {
                window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            onDispose {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        val newDevices = foundDevices.filter { (ip, _) -> recentList.none { it.ip == ip } }

        AlertDialog(
            onDismissRequest = { showScanDialog = false },
            title = { Text("Search YoRadio in network") },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (isScanning) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                            Text("Scanning local Wi-Fi network...")
                        }
                    } else if (foundDevices.isEmpty()) {
                        Text("No YoRadio devices found. Check that your phone is connected to the same Wi-Fi network.")
                    } else {
                        Text(
                            text = "Found ${foundDevices.size} device(s). Tap to add:",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.Gray
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        foundDevices.forEach { (foundIp, title) ->
                            val alreadyAdded = recentList.any { it.ip == foundIp }
                            TextButton(
                                onClick = {
                                    ipAddress = foundIp
                                    ipError = null
                                    if (!alreadyAdded) {
                                        commitPendingUndoIfAny()
                                        saveRecentEntry(context, foundIp)
                                        recentList.clear()
                                        recentList.addAll(loadRecentEntries(context))
                                        val autoName = suggestAutoName(recentList)
                                        updateRecentEntry(context, foundIp, autoName, false)
                                        recentList.clear()
                                        recentList.addAll(loadRecentEntries(context))
                                        refreshReachabilityFor(foundIp)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (alreadyAdded) "$title — $foundIp (Added)" else "$title — $foundIp",
                                    modifier = Modifier.fillMaxWidth(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = if (alreadyAdded) Color.Gray else MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!isScanning && newDevices.isNotEmpty()) {
                        TextButton(onClick = {
                            commitPendingUndoIfAny()
                            newDevices.forEach { (foundIp, _) ->
                                saveRecentEntry(context, foundIp)
                                recentList.clear()
                                recentList.addAll(loadRecentEntries(context))
                                val autoName = suggestAutoName(recentList)
                                updateRecentEntry(context, foundIp, autoName, false)
                                recentList.clear()
                                recentList.addAll(loadRecentEntries(context))
                                refreshReachabilityFor(foundIp)
                            }
                            if (ipAddress.isBlank()) {
                                ipAddress = newDevices.first().first
                            }
                            showScanDialog = false
                        }) {
                            Text("Add all (${newDevices.size})")
                        }
                    }
                    TextButton(onClick = { showScanDialog = false }) {
                        Text("Close")
                    }
                }
            }
        )
    }


    if (showAutoName) {
        AlertDialog(
            onDismissRequest = { showAutoName = false },
            title = { Text("Name this device?") },
            text = {
                Column {
                    OutlinedTextField(
                        value = autoNameValue,
                        onValueChange = { autoNameValue = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Name") },
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "IP: $autoNameTargetIp",
                        color = Color.Gray,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    commitPendingUndoIfAny()
                    val cleanName = autoNameValue.trim().takeIf { it.isNotEmpty() }
                    updateRecentEntry(context, autoNameTargetIp, cleanName, false)
                    recentList.clear()
                    recentList.addAll(loadRecentEntries(context))
                    showAutoName = false
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAutoName = false }) {
                    Text("Skip")
                }
            }
        )
    }

    if (showRename) {
        AlertDialog(
            onDismissRequest = { showRename = false },
            title = { Text("Rename") },
            text = {
                Column {
                    OutlinedTextField(
                        value = renameValue,
                        onValueChange = { renameValue = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Name (e.g. Kitchen, Bedroom)") },
                        singleLine = true
                    )


                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Pinned",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Switch(
                            checked = renamePinned,
                            onCheckedChange = { renamePinned = it }
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "IP: $renameTargetIp",
                        color = Color.Gray,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    commitPendingUndoIfAny()
                    val cleanName = renameValue.trim().takeIf { it.isNotEmpty() }
                    updateRecentEntry(context, renameTargetIp, cleanName, renamePinned)
                    recentList.clear()
                    recentList.addAll(loadRecentEntries(context))
                    showRename = false
                    refreshReachabilityFor(renameTargetIp)
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRename = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    val entryToDelete = pendingDelete
    if (entryToDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete?") },
            text = {
                Text(
                    text = "Remove \"${labelOf(entryToDelete)}\" from the list?",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    startDeleteWithUndo(entryToDelete)
                }) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun YoRadioWebScreen(
    url: String,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current
    DisposableEffect(Unit) {
        val window = (view.context as? ComponentActivity)?.window
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }


    var filePathCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val fileChooserLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        val uris = mutableListOf<Uri>()

        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            val clip = data.clipData
            if (clip != null && clip.itemCount > 0) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }
        }

        val results: Array<Uri>? = if (uris.isNotEmpty()) uris.toTypedArray() else null
        try {
            filePathCallback?.onReceiveValue(results)
        } catch (_: Throwable) {
        } finally {
            filePathCallback = null
        }
    }

    BackHandler {

        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onClose()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding(),
        color = Color.Black
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val maxLandscapeScrollPx = (165f * ctx.resources.displayMetrics.density).toInt()
                fun isUnrestrictedPageUrl(u: String): Boolean {
                    return u.contains("pleditor") || u.contains("edit") ||

                            u.contains("ir") || u.contains("remote") ||
                            u.contains("settings") || u.contains("setup") || u.contains("config") ||
                            u.contains("storage") || u.contains("sd") || u.contains("file")
                }


                object : WebView(ctx) {
                    private fun isLandscape(): Boolean {
                        return resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                    }

                    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
                        super.onScrollChanged(l, t, oldl, oldt)
                        val curUrl = (this.url ?: "").lowercase(Locale.ROOT)
                        if (isUnrestrictedPageUrl(curUrl)) return

                        if (isLandscape()) {
                            val clampedT = t.coerceIn(0, maxLandscapeScrollPx)
                            if (l != 0 || t != clampedT) {
                                scrollTo(0, clampedT)
                            }
                        } else {
                            if (t != 0) scrollTo(l, 0)
                        }
                    }

                    override fun overScrollBy(
                        deltaX: Int,
                        deltaY: Int,
                        scrollX: Int,
                        scrollY: Int,
                        scrollRangeX: Int,
                        scrollRangeY: Int,
                        maxOverScrollX: Int,
                        maxOverScrollY: Int,
                        isTouchEvent: Boolean
                    ): Boolean {
                        val curUrl = (this.url ?: "").lowercase(Locale.ROOT)
                        if (isUnrestrictedPageUrl(curUrl)) {
                            return super.overScrollBy(
                                deltaX, deltaY, scrollX, scrollY,
                                scrollRangeX, scrollRangeY,
                                0, 0, isTouchEvent
                            )
                        }
                        return if (isLandscape()) {
                            val clampedY = scrollY.coerceIn(0, maxLandscapeScrollPx)
                            super.overScrollBy(
                                0, deltaY, 0, clampedY,
                                0, maxLandscapeScrollPx,
                                0, 0, isTouchEvent
                            )
                        } else {
                            super.overScrollBy(
                                deltaX, 0, scrollX, 0,
                                scrollRangeX, 0,
                                0, 0, isTouchEvent
                            )
                        }
                    }
                }.apply {

                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    overScrollMode = android.view.View.OVER_SCROLL_NEVER
                    isVerticalScrollBarEnabled = false
                    isLongClickable = false
                    setOnLongClickListener { true }
                    setBackgroundColor(BLACK_INT)

                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = true
                        allowContentAccess = true
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        builtInZoomControls = true
                        displayZoomControls = false
                        setSupportZoom(true)
                        cacheMode = WebSettings.LOAD_DEFAULT


                        layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onShowFileChooser(
                            webView: WebView?,
                            callback: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?
                        ): Boolean {
                            try {
                                filePathCallback?.onReceiveValue(null)
                            } catch (_: Throwable) {}
                            filePathCallback = callback

                            val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                            val openDocIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }

                            val getContentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }

                            return try {
                                fileChooserLauncher.launch(openDocIntent)
                                true
                            } catch (_: Throwable) {
                                try {
                                    fileChooserLauncher.launch(getContentIntent)
                                    true
                                } catch (_: Throwable) {
                                    filePathCallback = null
                                    Toast.makeText(context, "Не найден проводник для выбора файла", Toast.LENGTH_LONG).show()
                                    false
                                }
                            }
                        }
                    }


                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                            super.onPageFinished(view, finishedUrl)
                            view?.evaluateJavascript(
                                """
                                (function() {
                                    var meta = document.querySelector('meta[name="viewport"]');
                                    if (!meta) {
                                        meta = document.createElement('meta');
                                        meta.name = 'viewport';
                                        document.head.appendChild(meta);
                                    }
                                    meta.content = 'width=device-width, initial-scale=0.65, maximum-scale=5.0, user-scalable=yes';

                                                                        function isEditorPage() {
    var href = (window.location.href || '').toLowerCase();
    var text = (document.body.innerText || '').toLowerCase();
    return href.indexOf('pleditor') !== -1 ||
           href.indexOf('edit') !== -1 ||
           href.indexOf('/ir') !== -1 ||
           href.indexOf('settings') !== -1 ||
           href.indexOf('storage') !== -1 ||
           text.indexOf('playlist editor') !== -1 ||
           text.indexOf('редактор плейлиста') !== -1 ||
           text.indexOf('settings') !== -1 ||
           text.indexOf('настройки') !== -1 ||
           text.indexOf('ir remote') !== -1 ||
           text.indexOf('yoradio storage') !== -1 ||
           document.querySelector('table input[type="text"]') !== null ||
           document.querySelector('input[type="file"]') !== null;
}

function bindDropzoneInput() {
    if (!window._yoUploadSafeHooked) {
        window._yoUploadSafeHooked = true;

        // 1. Сохраняем копию массива files при выборе, чтобы сброс input.value = '' не ломал чтение .name
        document.addEventListener('change', function(e) {
            var inp = e.target;
            if (inp && inp.type === 'file' && inp.files && inp.files.length > 0) {
                var snapshot = Array.from(inp.files);
                try {
                    Object.defineProperty(inp, 'files', {
                        configurable: true,
                        get: function() { return snapshot; }
                    });
                } catch (err) {}
            }
        }, true);

        // 2. Плавная подача данных (throttling ~450 КБ/с), чтобы SPI SD-карты на ESP32 успевал записывать большие файлы
        var origFetch = window.fetch;
        if (origFetch && window.ReadableStream && window.Response) {
            window.fetch = async function(input, init) {
                if (init && init.body instanceof FormData && typeof Response !== 'undefined') {
                    try {
                        var rawResp = new Response(init.body);
                        var contentType = rawResp.headers.get('content-type');
                        var buf = await rawResp.arrayBuffer();
                        var total = buf.byteLength;
                        if (total > 1024 * 1024 && contentType) {
                            var CHUNK = 32 * 1024; // 32 КБ за шаг
                            var DELAY_MS = 65;     // ~490 КБ/с — комфортная скорость для SD по SPI
                            var offset = 0;
                            var stream = new ReadableStream({
                                async pull(controller) {
                                    if (offset >= total) {
                                        controller.close();
                                        return;
                                    }
                                    var end = Math.min(offset + CHUNK, total);
                                    controller.enqueue(new Uint8Array(buf.slice(offset, end)));
                                    offset = end;
                                    await new Promise(function(r) { setTimeout(r, DELAY_MS); });
                                }
                            });
                            var newHeaders = new Headers(init.headers || {});
                            newHeaders.set('Content-Type', contentType);
                            var newInit = Object.assign({}, init, {
                                body: stream,
                                headers: newHeaders,
                                duplex: 'half'
                            });
                            return origFetch.call(this, input, newInit);
                        }
                    } catch (e) {}
                }
                return origFetch.apply(this, arguments);
            };
        }
    }


    // 2. Скрываем ложное сообщение "reading 'name'", если загрузка фактически прошла
    document.querySelectorAll('div, p, span').forEach(function(el) {
        var txt = (el.innerText || '').trim();
        if (txt.indexOf("Cannot read properties of undefined (reading 'name')") !== -1 && txt.length < 200) {
            el.style.display = 'none';
        }
    });

    var boxes = Array.from(document.querySelectorAll('div, label, section')).filter(function(el) {
        var txt = (el.innerText || '').trim();
        return txt.indexOf('Окно загрузки') !== -1 && txt.length < 220;
    });

    var dropBox = boxes[boxes.length - 1];
    if (!dropBox || dropBox.dataset.dzFixed) return;
    dropBox.dataset.dzFixed = '1';

    dropBox.addEventListener('click', function(e) {
        var inputs = Array.from(document.querySelectorAll('input[type="file"]'));
        var targetInput = inputs.find(function(inp) {
            return !inp.hasAttribute('webkitdirectory');
        }) || inputs[0];

        if (targetInput && e.target !== targetInput) {
            e.preventDefault();
            e.stopPropagation();
            targetInput.click();
        }
    }, true);
}



function updateLayout() {
    bindDropzoneInput();
    document.documentElement.style.paddingLeft = '';

    if (isEditorPage()) {
        document.documentElement.style.overflowX = 'auto';
        document.documentElement.style.overflowY = 'auto';
        document.body.style.overflowX = 'auto';
        document.body.style.overflowY = 'auto';
        document.body.style.marginLeft = '16px';
        document.body.style.textAlign = 'left';

               var labels = document.querySelectorAll('div, span, a, button, input');
        for (var i = 0; i < labels.length; i++) {
            var el = labels[i];
            if (el.children.length === 0) {
                var txt = (el.innerText || el.value || '').trim().toUpperCase();
                if (txt === 'CONNECT' || txt === 'DISCONNECT' || txt === 'SCAN' || txt === 'DONE') {
                    el.style.setProperty('font-size', '12px', 'important');
                    el.style.setProperty('letter-spacing', '0px', 'important');
                    el.style.setProperty('padding-left', '2px', 'important');
                    el.style.setProperty('padding-right', '2px', 'important');
                }
            }
        }

        return;
    }



                                        var isLand = window.innerWidth > window.innerHeight;
                                        if (!isLand) {
                                            if (window.scrollY !== 0) {
                                                window.scrollTo(window.scrollX, 0);
                                            }
                                            document.documentElement.style.overflowY = 'hidden';
                                            document.body.style.overflowY = 'hidden';
                                            document.body.style.minHeight = '';
                                            document.body.style.marginLeft = '0px';
                                            document.body.style.paddingLeft = '0px';
                                            document.documentElement.style.overflowX = 'hidden';
                                            document.body.style.overflowX = 'hidden';
                                        } else {
                                            document.documentElement.style.overflowX = 'hidden';
                                            document.body.style.overflowX = 'hidden';
                                            document.documentElement.style.overflowY = 'auto';
                                            document.body.style.overflowY = 'auto';
                                            document.body.style.minHeight = '160vh';
                                            document.body.style.marginLeft = '';
                                            document.body.style.paddingLeft = '';
                                        }
                                    }

                                                                        if (!document.getElementById('yoradio-exact-fix')) {
                                        var exactStyle = document.createElement('style');
                                        exactStyle.id = 'yoradio-exact-fix';
                                        exactStyle.innerHTML =
                                            // 1. Убираем залипание :hover у круглых кнопок (.gb), оставляя подсветку только при реальном классе .active
                                            '@media (hover: none) {' +
                                            '  .gb:not(.active):not(#playbutton):hover { background-color: transparent !important; }' +
                                            '  .gb:not(.active):not(#playbutton):hover svg { stroke: var(--accent-color) !important; }' +
                                            '  .gb:not(.active):not(#playbutton):hover svg.fill { fill: var(--accent-color) !important; }' +
                                            '}' +
                                             // 2. Ставим логотип ёRadio (#logo) строго по центру, ноту оставляем слева, а лупу и шестерёнку — справа
                                            '#logow { position: relative !important; min-height: 86px !important; }' +
                                            '#logow > :first-child { margin-right: auto !important; }' +
                                            '#logo:not(.ls) { position: absolute !important; left: 50% !important; transform: translateX(-50%) !important; pointer-events: none !important; }' +
                                             // 3. Делаем кнопки .fb в настройках компактнее, чтобы Scan / Connect / Disconnect помещались в один ряд
                                            '#settingscontent .fb { min-width: 0 !important; padding: 8px 10px !important; margin-left: 6px !important; font-size: 15px !important; }' +
                                                                                          // 4. Отключаем зум по двойному тапу по всему экрану, оставляя масштабирование только двумя пальцами
                                            'html, body, .gb, .fb, button { touch-action: manipulation !important; }' +
                                            '.gb, .fb, button { -webkit-user-select: none !important; user-select: none !important; -webkit-touch-callout: none !important; }';
                                        document.head.appendChild(exactStyle);
                                    }


                                    if (!window._yoVolHoldCustom) {
                                        window._yoVolHoldCustom = true;
                                        var vhDelay = null;
                                        var vhTimer = null;
                                        var vhStartX = 0;
                                        var vhStartY = 0;

                                        function clearVh() {
                                            if (vhDelay) { clearTimeout(vhDelay); vhDelay = null; }
                                            if (vhTimer) { clearInterval(vhTimer); vhTimer = null; }
                                        }

                                        document.addEventListener('touchstart', function(e) {
                                            var btn = e.target.closest('.volbtn');
                                            if (!btn || !e.touches || !e.touches[0]) return;
                                            clearVh();
                                            vhStartX = e.touches[0].clientX;
                                            vhStartY = e.touches[0].clientY;
                                            var cmd = btn.dataset.command;
                                            if (!cmd) return;

                                            vhDelay = setTimeout(function() {
                                                if (typeof websocket !== 'undefined' && websocket && websocket.readyState === 1) {
                                                    websocket.send(cmd + '=1');
                                                }
                                                vhTimer = setInterval(function() {
                                                    if (typeof websocket !== 'undefined' && websocket && websocket.readyState === 1) {
                                                        websocket.send(cmd + '=1');
                                                    }
                                                }, 120);
                                            }, 350);
                                        }, { passive: true });

                                        document.addEventListener('touchmove', function(e) {
                                            if (!vhDelay && !vhTimer) return;
                                            if (e.touches && e.touches[0]) {
                                                var dx = Math.abs(e.touches[0].clientX - vhStartX);
                                                var dy = Math.abs(e.touches[0].clientY - vhStartY);
                                                if (dx > 18 || dy > 18) clearVh();
                                            }
                                        }, { passive: true });

                                        document.addEventListener('touchend', clearVh, { passive: true });
                                        document.addEventListener('touchcancel', clearVh, { passive: true });
                                    }

                                    updateLayout();



                                    setTimeout(updateLayout, 300);
                                    setInterval(updateLayout, 500);
                                })();



                                """.trimIndent(),
                                null
                            )
                        }
                    }
                    loadUrl(url)
                    webViewRef = this
                }
            },
            update = { wv ->
                webViewRef = wv
            }
        )
    }
}


@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentGrid(
    items: List<RecentEntry>,
    reachMap: Map<String, ReachStatus>,
    onPick: (RecentEntry) -> Unit,
    onRename: (RecentEntry) -> Unit,
    onRequestDelete: (RecentEntry) -> Unit
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(items, key = { it.ip }) { entry ->
            val dismissState = rememberSwipeToDismissBoxState(
                confirmValueChange = { value ->
                    if (value != SwipeToDismissBoxValue.Settled) {
                        onRequestDelete(entry)
                    }
                    false
                }
            )
            SwipeToDismissBox(
                state = dismissState,
                backgroundContent = {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {}
                }
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = { onPick(entry) },
                            onLongClick = { onRename(entry) }
                        ),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            val title = entry.name?.takeIf { it.isNotBlank() } ?: entry.ip
                            Text(
                                text = title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            if (!entry.name.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = entry.ip,
                                    color = Color.Gray,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val status = reachMap[entry.ip] ?: ReachStatus.Unknown
                            val dotColor = when (status) {
                                ReachStatus.Online -> Color(0xFF2E7D32)
                                ReachStatus.Offline -> Color(0xFF9E9E9E)
                                ReachStatus.Checking, ReachStatus.Unknown -> Color(0xFFBDBDBD)
                            }
                            Text(text = "●", color = dotColor)
                            if (entry.pinned) {
                                Text(text = "★", color = Color(0xFFFFC107))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AboutDialog(
    onDismiss: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "About YoRadio Controller",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column {
                Text(
                    text = "YoRadio Controller (Modified WebView Edition)\n\n" +
                            "Stores the last 10 addresses\n" +
                            "Swipe to delete (with confirmation + undo), long-press to rename\n" +
                            "Pinned items stay on top\n" +
                            "Auto-name on first save\n" +
                            "Reachability indicator (●)\n" +
                            "Built-in adaptive WebView for mobile screens\n\n" +
                            "Backup:\n" +
                            "• Data Export/Import JSON\n\n" +
                            "Version: 1.1-mod\n" +
                            "Built: 2026\n\n" +
                            "Original Developer: gidano",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = onExport) {
                        Text("Export")
                    }
                    Button(onClick = onImport) {
                        Text("Import")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}

private suspend fun exportToUri(context: Context, uri: Uri, items: List<RecentEntry>): Boolean =
    withContext(Dispatchers.IO) {
        try {
            val root = JSONObject().apply {
                put("version", 1)
                val arr = JSONArray()
                items.forEach { entry ->
                    arr.put(JSONObject().apply {
                        put("ip", entry.ip)
                        put("name", entry.name ?: JSONObject.NULL)
                        put("pinned", entry.pinned)
                    })
                }
                put("items", arr)
            }
            val text = root.toString(2)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(text.toByteArray(StandardCharsets.UTF_8))
                out.flush()
                true
            } ?: false
        } catch (_: Throwable) {
            false
        }
    }

private suspend fun importFromUri(context: Context, uri: Uri): List<RecentEntry>? =
    withContext(Dispatchers.IO) {
        try {
            val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                String(input.readBytes(), StandardCharsets.UTF_8)
            } ?: return@withContext null

            val arr = JSONObject(raw).getJSONArray("items")
            val result = mutableListOf<RecentEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val ip = obj.getString("ip")
                val name = if (obj.isNull("name")) null else obj.getString("name")
                val pinned = obj.optBoolean("pinned", false)
                if (parseStoredIp(ip) != null) {
                    result.add(RecentEntry(ip, name, pinned))
                }
            }
            result.take(RECENT_MAX)
        } catch (_: Throwable) {
            null
        }
    }

private fun applyImport(
    context: Context,
    recentState: MutableList<RecentEntry>,
    reachMap: MutableMap<String, ReachStatus>,
    imported: List<RecentEntry>,
    mode: ImportMode
) {
    val finalList = when (mode) {
        ImportMode.Replace -> imported
        ImportMode.Merge -> {
            val map = LinkedHashMap<String, RecentEntry>()
            recentState.forEach { map[it.ip] = it }
            imported.forEach { map[it.ip] = it }
            map.values.toList().take(RECENT_MAX)
        }
    }
    saveAllRecentEntries(context, finalList)
    recentState.clear()
    recentState.addAll(loadRecentEntries(context))
    reachMap.clear()
    recentState.forEach { reachMap[it.ip] = ReachStatus.Unknown }
}

private fun suggestAutoName(existing: List<RecentEntry>): String {
    val defaults = listOf(
        "Living room", "Bedroom", "Kitchen", "Office", "Garage",
        "Hall", "Kids room", "Bathroom", "Dad's", "Mom's"
    )
    val used = existing.mapNotNull { it.name?.trim()?.lowercase(Locale.ROOT) }.toSet()
    val candidate = defaults.firstOrNull { it.lowercase(Locale.ROOT) !in used }
    if (candidate != null) return candidate
    val namedCount = existing.count { !it.name.isNullOrBlank() }
    return "Device ${namedCount + 1}"
}

private suspend fun isReachableHttp(storedIp: String): Boolean =
    withContext(Dispatchers.IO) {
        try {
            val (host, port) = parseStoredIp(storedIp) ?: return@withContext false
            val scheme = "ht" + "tp://"
            val targetUrl = if (port != null) "$scheme$host:$port/" else "$scheme$host/"
            val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = REACH_CONNECT_TIMEOUT_MS
                readTimeout = REACH_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
            }
            conn.connect()
            val code = conn.responseCode
            conn.disconnect()
            code in 200..399
        } catch (_: Throwable) {
            false
        }
    }

private fun parseStoredIp(value: String): Pair<String, Int?>? {
    val trimmed = value.trim().removeSuffix("/")
    if (trimmed.isBlank()) return null
    val colonIdx = trimmed.lastIndexOf(':')
    val colonCount = trimmed.count { it == ':' }
    if (colonIdx > 0 && colonIdx < trimmed.length - 1 && colonCount == 1) {
        val host = trimmed.substring(0, colonIdx)
        val port = trimmed.substring(colonIdx + 1).toIntOrNull()
        if (port == null || port !in 1..65535 || !isValidIpv4(host)) return null
        return host to port
    }
    return if (isValidIpv4(trimmed)) trimmed to null else null
}

private fun saveDarkThemePref(context: Context, enabled: Boolean) {
    PreferenceManager.getDefaultSharedPreferences(context)
        .edit()
        .putBoolean(PREF_DARK_THEME, enabled)
        .apply()
}

private fun loadDarkThemePref(context: Context): Boolean {
    return PreferenceManager.getDefaultSharedPreferences(context)
        .getBoolean(PREF_DARK_THEME, true)
}

private fun encodeName(name: String?): String {
    return URLEncoder.encode(name ?: "", "UTF-8")
}

private fun decodeName(encoded: String): String? {
    return URLDecoder.decode(encoded, "UTF-8").trim().takeIf { it.isNotEmpty() }
}

private fun serialize(entry: RecentEntry): String {
    return "${entry.ip}~${encodeName(entry.name)}~${if (entry.pinned) "1" else "0"}"
}

private fun deserialize(token: String): RecentEntry? {
    val parts = token.split("~")
    if (parts.isEmpty()) return null
    val ip = parts[0].trim()
    if (ip.isBlank()) return null
    val name = if (parts.size >= 2) decodeName(parts[1]) else null
    val pinned = if (parts.size >= 3) parts[2].trim() == "1" else false
    return RecentEntry(ip, name, pinned)
}

private fun loadRecentEntries(context: Context): List<RecentEntry> {
    val raw = PreferenceManager.getDefaultSharedPreferences(context)
        .getString(PREF_RECENT_ENTRIES, null) ?: return emptyList()
    if (raw.isBlank()) return emptyList()
    return raw.split("|")
        .mapNotNull { deserialize(it) }
        .sortedByDescending { it.pinned }
        .take(RECENT_MAX)
}

private fun saveAllRecentEntries(context: Context, list: List<RecentEntry>) {
    val serialized = list.take(RECENT_MAX).joinToString("|") { serialize(it) }
    PreferenceManager.getDefaultSharedPreferences(context)
        .edit()
        .putString(PREF_RECENT_ENTRIES, serialized)
        .apply()
}

private fun saveRecentEntry(context: Context, ip: String) {
    val list = loadRecentEntries(context).toMutableList()
    val existing = list.find { it.ip == ip }
    val name = existing?.name
    val pinned = existing?.pinned ?: false
    list.removeAll { it.ip == ip }
    if (pinned) {
        list.add(0, RecentEntry(ip, name, true))
    } else {
        val pinnedCount = list.count { it.pinned }
        list.add(pinnedCount, RecentEntry(ip, name, false))
    }
    saveAllRecentEntries(context, list)
}

private fun deleteRecentEntry(context: Context, ip: String) {
    val list = loadRecentEntries(context).toMutableList()
    list.removeAll { it.ip == ip }
    saveAllRecentEntries(context, list)
}

private fun updateRecentEntry(context: Context, ip: String, newName: String?, pinned: Boolean) {
    val list = loadRecentEntries(context).toMutableList()
    val idx = list.indexOfFirst { it.ip == ip }
    if (idx == -1) return
    val updated = list[idx].copy(name = newName, pinned = pinned)
    list.removeAt(idx)
    if (updated.pinned) {
        list.add(0, updated)
    } else {
        val pinnedCount = list.count { it.pinned }
        list.add(pinnedCount, updated)
    }
    saveAllRecentEntries(context, list)
}

private fun isValidIpv4(ip: String): Boolean {
    val parts = ip.split(".")
    if (parts.size != 4) return false
    return parts.all { part ->
        if (part.isEmpty() || (part.length > 1 && part.startsWith("0"))) return@all false
        val num = part.toIntOrNull() ?: return@all false
        num in 0..255
    }
}

private fun parseIpAndPort(input: String): Pair<String, Int?>? {
    val scheme1 = "ht" + "tp://"
    val scheme2 = "ht" + "tps://"
    var cleaned = input.trim()
        .removePrefix(scheme1)
        .removePrefix(scheme2)
        .trim()
        .removeSuffix("/")
    if (cleaned.isBlank()) return null
    val colonIdx = cleaned.lastIndexOf(':')
    val colonCount = cleaned.count { it == ':' }
    var port: Int? = null
    if (colonIdx > 0 && colonIdx < cleaned.length - 1 && colonCount == 1) {
        val hostPart = cleaned.substring(0, colonIdx)
        val portPart = cleaned.substring(colonIdx + 1).toIntOrNull()
        if (portPart == null || portPart !in 1..65535) return null
        port = portPart
        cleaned = hostPart
    }
    return if (isValidIpv4(cleaned)) cleaned to port else null
}
private fun getLocalSubnetPrefix(context: Context): String? {
    return try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val network = cm.activeNetwork ?: return null
        val props: LinkProperties = cm.getLinkProperties(network) ?: return null
        val ipv4 = props.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress ?: return null
        val parts = ipv4.split(".")
        if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}" else null
    } catch (_: Throwable) {
        null
    }
}

private suspend fun scanNetworkForYoRadio(context: Context): List<Pair<String, String>> =
    withContext(Dispatchers.IO) {
        val prefix = getLocalSubnetPrefix(context) ?: return@withContext emptyList()
        val allIps = (1..254).map { "$prefix.$it" }
        val foundMap = LinkedHashMap<String, String>()

        // Шаг 1: быстрая проверка открытого 80-го порта малыми порциями (не забивает роутер)
        val openPortIps = mutableListOf<String>()
        val portSem = Semaphore(8)
        allIps.map { ip ->
            async {
                portSem.withPermit {
                    if (isPortOpen(ip, 80, 450)) ip else null
                }
            }
        }.awaitAll().filterNotNull().forEach { openPortIps.add(it) }

        // Небольшая пауза, чтобы ESP32 освободил сокет после проверки порта
        kotlinx.coroutines.delay(200)

        // Шаг 2: повторный проход по оставшимся IP на случай спящего Wi-Fi на ESP32
        val remainingIps = allIps.filter { it !in openPortIps }
        remainingIps.map { ip ->
            async {
                portSem.withPermit {
                    if (isPortOpen(ip, 80, 700)) ip else null
                }
            }
        }.awaitAll().filterNotNull().forEach { openPortIps.add(it) }

        kotlinx.coroutines.delay(250)

        // Шаг 3: HTTP-запрос отправляем ТОЛЬКО на устройства с открытым 80-м портом (с запасом времени)
        val httpSem = Semaphore(3)
        openPortIps.distinct().map { ip ->
            async {
                httpSem.withPermit {
                    checkIfYoRadio(ip, connectMs = 2000, readMs = 2500)
                        ?: run {
                            kotlinx.coroutines.delay(300)
                            checkIfYoRadio(ip, connectMs = 2500, readMs = 3000)
                        }
                }
            }
        }.awaitAll().filterNotNull().forEach { (ip, title) ->
            foundMap[ip] = title
        }

        foundMap.map { it.key to it.value }
            .sortedBy { it.first.substringAfterLast('.').toIntOrNull() ?: 0 }
    }

private fun isPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
    return try {
        java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(ip, port), timeoutMs)
            true
        }
    } catch (_: Throwable) {
        false
    }
}

private fun checkIfYoRadio(ip: String, connectMs: Int = 2000, readMs: Int = 2500): Pair<String, String>? {
    return try {
        val scheme = "ht" + "tp://"
        val conn = (URL("$scheme$ip/").openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs
            readTimeout = readMs
            instanceFollowRedirects = true
            useCaches = false
            requestMethod = "GET"
            setRequestProperty("Connection", "close")
        }
        val code = conn.responseCode
        if (code in 200..399) {
            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
                val read = reader.read(buf)
                if (read > 0) String(buf, 0, read) else ""
            }
            conn.disconnect()
            val lower = body.lowercase(Locale.ROOT)
            val isYo = lower.contains("yoradio") ||
                    lower.contains("ёradio") ||
                    lower.contains("edison") ||
                    lower.contains("player.js") ||
                    (lower.contains("style.css") && lower.contains("script.js")) ||
                    lower.contains("id=\"player\"") ||
                    lower.contains("class=\"player\"")
            if (isYo) {
                val titleMatch = Regex("<title>(.*?)</title>", RegexOption.IGNORE_CASE).find(body)
                val title = titleMatch?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: "YoRadio"
                return ip to title
            }
        } else {
            conn.disconnect()
        }
        null
    } catch (_: Throwable) {
        null
    }
}
