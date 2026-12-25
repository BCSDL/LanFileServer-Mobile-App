package com.jetbrains.kmpapp.screens

import android.Manifest
import android.app.DownloadManager
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.saveable.rememberSaveable
import com.jetbrains.kmpapp.LanFileServerApp
import com.jetbrains.kmpapp.MainActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.BackHandler
import com.jetbrains.kmpapp.downloads.DownloadQueue
import com.jetbrains.kmpapp.downloads.QueueAction
import com.jetbrains.kmpapp.downloads.QueueDirection
import com.jetbrains.kmpapp.downloads.QueueStatus
import com.jetbrains.kmpapp.downloads.matches
import com.jetbrains.kmpapp.downloads.Stage
import com.jetbrains.kmpapp.downloads.Transfer
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.widget.Toast
import androidx.compose.runtime.DisposableEffect
import androidx.media3.ui.PlayerView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jetbrains.kmpapp.data.FileItem
import com.jetbrains.kmpapp.data.FileSortKey
import com.jetbrains.kmpapp.data.LanClientUiState
import com.jetbrains.kmpapp.data.PairedServer
import com.jetbrains.kmpapp.data.PreviewContent
import com.jetbrains.kmpapp.data.PreviewKind
import com.jetbrains.kmpapp.data.SortDirection
import com.jetbrains.kmpapp.data.DownloadedFile
import com.jetbrains.kmpapp.data.ThemeMode
import com.jetbrains.kmpapp.data.fileKey
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.koin.compose.viewmodel.koinViewModel
import java.io.File
import java.net.URLConnection
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanFileClientScreen() {
    val viewModel: LanFileClientViewModel = koinViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val playback = androidx.lifecycle.viewmodel.compose.viewModel<PlaybackSession>()
    val previewItem = state.preview?.let { preview ->
        state.files.firstOrNull { it.path == preview.path && it.rootId == preview.rootId }
    }
    // A file may disappear while the previous Activity is being replaced.
    val kind = state.preview?.kind
    LaunchedEffect(kind, previewItem) {
        if (previewItem == null || (kind != PreviewKind.Video && kind != PreviewKind.Audio)) playback.close()
    }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        viewModel.checkUpdates(false)
    }
    val context = LocalContext.current
    // Only decoded small covers, never credentials or originals. Scope to this directory and access policy.
    val cache = remember(state.selectedServer, state.breadcrumbs, state.protectedView) {
        LruCache<FileItem, Pair<ImageBitmap, PreviewKind>>(72)
    }
    LaunchedEffect(cache, state.files) {
        val allowed = state.files.filter { it.rights.preview }.toHashSet()
        cache.snapshot().keys.filterNot { it in allowed }.forEach { cache.remove(it) }
    }
    val listState = rememberLazyListState()
    val uiScope = rememberCoroutineScope()
    var showScanner by rememberSaveable { mutableStateOf(false) }
    var pickupLink by remember { mutableStateOf<Uri?>(null) }
    val queue = (context.applicationContext as LanFileServerApp).downloads
    val transfers by queue.tasks.collectAsStateWithLifecycle()
    val queueError by queue.error.collectAsStateWithLifecycle()
    LaunchedEffect(queueError) { queueError?.let(viewModel::reportError) }
    val activity = LocalActivity.current as? MainActivity
    DisposableEffect(activity, state.protectedView) {
        val window = activity?.window
        val flag = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val add = state.protectedView && ((window?.attributes?.flags ?: 0) and flag) == 0
        if (add) window?.addFlags(flag)
        onDispose { if (add) window?.clearFlags(flag) }
    }
    var showDownloads by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(activity?.openDownloads) {
        if (activity?.openDownloads == true) {
            showDownloads = true
            activity.openDownloads = false
        }
    }
    LaunchedEffect(context) {
        withContext(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
            val cache = context.cacheDir
            cache.listFiles()?.filter { it.isFile && it.name.startsWith("lfs-view") && it.lastModified() < cutoff }
                ?.forEach { it.delete() }
            File(cache, "preview").listFiles()?.filter { it.lastModified() < cutoff }?.forEach { entry ->
                if (entry.isDirectory && runCatching { java.util.UUID.fromString(entry.name) }.isSuccess) {
                    entry.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
                    entry.delete()
                }
            }
        }
    }
    val picker = androidx.lifecycle.viewmodel.compose.viewModel<DownloadPicker>()
    val prefs = remember(context) { context.getSharedPreferences("download-location", Context.MODE_PRIVATE) }
    var defaultTree by remember { mutableStateOf(prefs.getString("tree", null)?.toUri()) }
    val chooseFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            prefs.edit { putString("tree", uri.toString()) }
            defaultTree = uri
        }.onFailure { viewModel.reportError("无法保留目录授权，请重新选择下载目录") }
    }
    var pendingDeleteItems by remember(state.selectedServer, state.breadcrumbs) { mutableStateOf<List<FileItem>>(emptyList()) }
    var pendingRenameItem by remember(state.selectedServer, state.breadcrumbs) { mutableStateOf<FileItem?>(null) }
    var renameText by remember { mutableStateOf("") }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(context, "可在传输队列中查看进度", Toast.LENGTH_SHORT).show()
    }
    var asked by rememberSaveable { mutableStateOf(false) }
    fun requestNotifications() {
        if (!asked && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            asked = true
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val uploadLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = picker.uploadTarget
        picker.uploadTarget = null
        if (target != null && uris.isNotEmpty()) {
            queue.enqueueUploads(target.first, target.second, target.third, uris)
            requestNotifications()
        }
    }
    val folderUpload = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val target = picker.uploadTarget
        picker.uploadTarget = null
        if (target != null && tree != null) {
            queue.enqueueFolder(target.first, target.second, target.third, tree)
            requestNotifications()
        }
    }
    fun submit(task: Transfer, uri: Uri? = null) {
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
        }
        queue.enqueue(task.serverId, task.items, task.zip, uri?.toString(), task.tree)
        if (task.serverId == state.selectedServerId) viewModel.clearSelection()
        requestNotifications()
    }
    val storage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) picker.pending?.let { submit(it) } else viewModel.reportError("未获得下载目录写入权限，请使用另存为")
        picker.pending = null
    }
    fun picked(uri: Uri?) {
        if (uri != null) picker.pending?.let { submit(it, uri) }
        picker.pending = null
    }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*"), ::picked)
    val saveZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip"), ::picked)
    val saveFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), ::picked)
    fun download(items: List<FileItem>, zip: Boolean = false, saveAs: Boolean = false, tree: Boolean = false) {
        val serverId = state.selectedServerId ?: return
        if (items.isEmpty() || items.any { !it.rights.download }) return
        if (items.any { it.rights.requireApproval }) {
            Toast.makeText(context, "文件开始下载前需管理员批准，最长等待 5 分钟", Toast.LENGTH_LONG).show()
        }
        val task = Transfer("", serverId, items, zip, tree = tree)
        if (saveAs) {
            picker.pending = task
            when {
                tree -> saveFolder.launch(null)
                zip -> saveZip.launch(task.name)
                else -> saveFile.launch(task.name)
            }
        } else if (defaultTree != null) {
            val uri = defaultTree ?: return
            if (context.contentResolver.persistedUriPermissions.none { it.uri == uri && it.isWritePermission }) {
                viewModel.reportError("下载目录授权已失效，请重新选择")
            } else submit(task.copy(tree = true), uri)
        } else if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            picker.pending = task
            storage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else submit(task)
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            showScanner = true
        } else {
            viewModel.reportError("需要相机权限才能扫描配对二维码")
        }
    }
    // 手势与三键导航统一交给系统分发；弹窗优先，最外层交回 Activity。
    BackHandler(
        enabled = state.canGoBack && state.preview == null && !showScanner && !showDownloads &&
            pickupLink == null && pendingDeleteItems.isEmpty() && pendingRenameItem == null,
        onBack = viewModel::goBack,
    )
    LanFileTheme(state.themeMode) {
        // 画中画使用 Activity 窗口本身。权限变化或预览关闭后，绝不能露出底下的目录。
        if (activity?.inPicture == true && (kind != PreviewKind.Video || state.protectedView ||
                previewItem?.rights?.preview != true)) {
            Box(Modifier.fillMaxSize().background(Color.Black))
            LaunchedEffect(Unit) {
                playback.close()
                viewModel.closePreview()
                activity.finish()
            }
            return@LanFileTheme
        }
        pickupLink?.let { link ->
            AlertDialog(onDismissRequest = { pickupLink = null }, title = { Text("打开临时取件页？") },
                text = { Text("${link.host}\n仅在浏览器打开，不使用设备配对凭据。") },
                confirmButton = { TextButton(onClick = {
                    pickupLink = null
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE)) }
                        .onFailure { viewModel.reportError("未找到可打开此链接的浏览器") }
                }) { Text("打开取件页") } },
                dismissButton = { TextButton(onClick = { pickupLink = null }) { Text("取消") } })
        }
        if (showDownloads) {
            DownloadPanel(queue, transfers) { showDownloads = false }
        }
        if (showScanner) {
            QrScannerDialog(
                onCode = { qrText ->
                    showScanner = false
                    val link = qrText.toUri()
                    if (link.scheme in setOf("http", "https") && !link.host.isNullOrBlank() && link.userInfo == null &&
                        link.encodedPath.orEmpty().matches(Regex("/share/share-[a-f0-9]{12}")) &&
                        !link.getQueryParameter("key").isNullOrBlank()) pickupLink = link
                    else if (qrText.startsWith("WIFI:", ignoreCase = true))
                        viewModel.reportError("这是入网码，请用系统相机或 Wi-Fi 设置扫描。连上后再扫取件码。")
                    else viewModel.applyPairingPayload(qrText)
                },
                onDismiss = {
                    showScanner = false
                },
                onError = { message ->
                    showScanner = false
                    viewModel.reportError(message)
                },
            )
        }

        if (pendingDeleteItems.isNotEmpty()) {
            val deleting = pendingDeleteItems
            AlertDialog(
                onDismissRequest = { pendingDeleteItems = emptyList() },
                title = { Text(if (deleting.size == 1) "删除 ${deleting.first().name}？" else "删除 ${deleting.size} 项？") },
                text = { Text("文件夹会连同其中内容永久删除，此操作无法撤销。") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingDeleteItems = emptyList()
                            viewModel.deleteFiles(deleting)
                        },
                    ) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDeleteItems = emptyList() }) {
                        Text("取消")
                    }
                },
            )
        }

        pendingRenameItem?.let { item ->
            AlertDialog(
                onDismissRequest = { pendingRenameItem = null },
                title = { Text("重命名") },
                text = {
                    OutlinedTextField(
                        value = renameText,
                        onValueChange = { renameText = it },
                        label = { Text("新名称") },
                        suffix = { Text(item.lockedExtension) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = renameText.trim().isNotEmpty() && renameText.trim() != item.editableName,
                        onClick = {
                            val newName = renameText
                            pendingRenameItem = null
                            viewModel.renameFile(item, newName)
                        },
                    ) {
                        Text("保存")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingRenameItem = null }) {
                        Text("取消")
                    }
                },
            )
        }

        state.preview?.let { preview ->
            if (previewItem == null) return@let
            if (preview.kind == PreviewKind.Image || preview.kind == PreviewKind.Video) {
                val next = viewModel.adjacentPhoto(1)
                val previous = viewModel.adjacentPhoto(-1)
                LaunchedEffect(cache, preview, next) {
                    if (next == null || next.size > 6 * 1024 * 1024 || cache.get(next) != null || state.protectedView) return@LaunchedEffect
                    delay(500)
                    val bytes = viewModel.rowThumbnail(next)?.coverBytes ?: return@LaunchedEffect
                    val small = withContext(Dispatchers.Default) { decodeCover(bytes)?.asImageBitmap() }
                    if (small != null) cache.put(next, small to PreviewKind.Image)
                }
                MediaWindow(preview, state.viewerLabel, cache.get(previewItem)?.first, previous != null, next != null,
                    onStep = { step -> viewModel.adjacentPhoto(step)?.let { viewModel.previewFile(it) } },
                    onDownload = if (!previewItem.rights.download) null else ({
                        viewModel.closePreview()
                        download(listOf(previewItem))
                    }),
                    onDismiss = viewModel::closePreview, protectedVideo = state.protectedView)
                return@let
            }
            PreviewDialog(
                viewer = state.viewerLabel,
                allowDownload = previewItem.rights.download,
                preview = preview,
                onDownload = {
                    viewModel.closePreview()
                    download(listOf(previewItem))
                },
                onOpenSystem = {
                    viewModel.saveFileAs(previewItem) { fileName, bytes ->
                        val downloaded = withContext(Dispatchers.IO) {
                            savePreviewTempFile(context, fileName, bytes)
                        }
                        withContext(Dispatchers.Main) {
                            openDownloadedFile(context, downloaded.localPath, downloaded.contentUri)
                        }
                        downloaded
                    }
                },
                onDismiss = viewModel::closePreview,
            )
        }

        if (kind == PreviewKind.Video && previewItem != null) return@LanFileTheme
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("LanFileServer")
                            if (state.isSyncing) {
                                Text(
                                    "正在同步",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    actions = {
                        val count = transfers.count { it.active }
                        TextButton(onClick = { showDownloads = true }) {
                            Text(if (count > 0) "传输 ($count)" else "传输队列")
                        }
                        if (state.isSyncing) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                        if (state.canBrowse) {
                            IconButton(
                                enabled = !state.isLoading,
                                onClick = viewModel::loadCurrentFolder,
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = "刷新")
                            }
                        }
                    },
                )
            },
        ) { scaffoldPadding ->
            val safePadding = WindowInsets.safeDrawing.asPaddingValues()
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val contentMaxWidth = maxWidth
                val insets = PaddingValues(
                    start = 16.dp,
                    top = scaffoldPadding.calculateTopPadding() + 8.dp,
                    end = 16.dp,
                    bottom = safePadding.calculateBottomPadding() + 16.dp,
                )
                val settings: LazyListScope.() -> Unit = {
                    if (state.isLoading) {
                        item(key = "loading") {
                            LinearProgressIndicator(
                                Modifier
                                    .fillMaxWidth()
                                    .widthIn(max = contentMaxWidth),
                            )
                        }
                    }

                    item(key = "status") {
                        StatusPanel(
                            state = state,
                            onOpenDownloaded = { openDownloadedFile(context, state.lastDownloadedPath, state.lastDownloadedUri) },
                            onOpenDownloads = { openDownloadsFolder(context) },
                            onClear = viewModel::clearMessage,
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = contentMaxWidth),
                        )
                    }

                    item(key = "theme") {
                        ThemePanel(
                            state = state,
                            onThemeChange = viewModel::updateThemeMode,
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = contentMaxWidth),
                        )
                    }

                    item(key = "updates") {
                        UpdatePanel(state, viewModel, Modifier.fillMaxWidth().widthIn(max = contentMaxWidth))
                    }

                    item(key = "location") {
                        Column(Modifier.fillMaxWidth().widthIn(max = contentMaxWidth)) {
                            val name = defaultTree?.let {
                                android.provider.DocumentsContract.getTreeDocumentId(it)
                                    .removePrefix("raw:/storage/emulated/0/").removePrefix("primary:")
                            }
                            Text("下载位置：" + (name ?: "${Environment.DIRECTORY_DOWNLOADS}/LanFileServer"))
                            Row {
                                TextButton(onClick = { chooseFolder.launch(defaultTree) }) { Text("选择目录") }
                                if (defaultTree != null) TextButton(onClick = {
                                    prefs.edit { remove("tree") }
                                    defaultTree = null
                                }) { Text("恢复默认") }
                            }
                        }
                    }

                    item(key = "pairing") {
                        PairingPanel(
                            state = state,
                            onHostChange = viewModel::updateManualHost,
                            onPortChange = viewModel::updateManualPort,
                            onPairCodeChange = viewModel::updatePairCode,
                            onClientNameChange = viewModel::updateClientName,
                            onScanQr = {
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                    showScanner = true
                                } else {
                                    permissionLauncher.launch(Manifest.permission.CAMERA)
                                }
                            },
                            onCheckServer = viewModel::checkServer,
                            onRequestPairing = viewModel::requestPairing,
                            onRefreshPairing = viewModel::refreshPairingStatus,
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = contentMaxWidth),
                        )
                    }

                    if (state.servers.isNotEmpty()) {
                        item(key = "servers") {
                            ServerPanel(
                                state = state,
                                onSelect = viewModel::selectServer,
                                onRemove = viewModel::removeServer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .widthIn(max = contentMaxWidth),
                            )
                        }
                    }
                }
                val browser: LazyListScope.() -> Unit = {
                    item(key = "browser") {
                        BrowserPanel(
                            state = state,
                            onBack = viewModel::goBack,
                            onSelectAll = viewModel::selectAllFiles,
                            onClearSelection = viewModel::clearSelection,
                            onDownloadSelected = { download(state.selectedFiles) },
                            onDownloadSelectedZip = { download(state.selectedItems, zip = true) },
                            onSaveSelectedAs = { download(state.selectedFiles, saveAs = true, tree = true) },
                            onSaveSelectedZipAs = { download(state.selectedItems, zip = true, saveAs = true) },
                            onUpload = { directory ->
                                val serverId = state.selectedServerId
                                val folder = state.breadcrumbs.lastOrNull()
                                val root = folder?.rootId
                                if (serverId != null && root != null && state.canUpload) {
                                    picker.uploadTarget = Triple(serverId, root, folder.path)
                                    if (directory) folderUpload.launch(null) else uploadLauncher.launch(arrayOf("*/*"))
                                }
                            },
                            onDeleteSelected = { pendingDeleteItems = state.selectedItems },
                            onSortKey = viewModel::updateSortKey,
                            onToggleSortDirection = viewModel::toggleSortDirection,
                            onBreadcrumb = viewModel::goToBreadcrumb,
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = contentMaxWidth),
                        )
                    }
                    if (state.canBrowse) {
                        item(key = "page-top") {
                            FilePager(state, viewModel::updatePageSize, viewModel::goToPage)
                        }
                    }
                    items(state.files, key = { "file:${state.selectedServerId}:${it.fileKey()}" }) { item ->
                        val key = item.fileKey()
                        var thumb by remember(cache, item) { mutableStateOf<PreviewContent?>(null) }
                        var cover by remember(cache, item) { mutableStateOf<ImageBitmap?>(null) }
                        LaunchedEffect(cache, item) {
                            if (item.isFolder || !item.rights.preview) return@LaunchedEffect
                            cache.get(item)?.let { (bitmap, kind) ->
                                if (kind != PreviewKind.Image) thumb = PreviewContent(item.name, kind)
                                cover = bitmap
                                return@LaunchedEffect
                            }
                            delay(130)
                            val result = viewModel.rowThumbnail(item) ?: return@LaunchedEffect
                            val bitmap = when (result.kind) {
                                PreviewKind.Image -> withContext(Dispatchers.Default) {
                                    result.coverBytes?.let(::decodeCover)?.asImageBitmap()
                                }
                                PreviewKind.Video, PreviewKind.Audio -> {
                                    thumb = PreviewContent(item.name, result.kind)
                                    mediaCover(result)?.asImageBitmap()
                                }
                                else -> { thumb = result; null }
                            }
                            if (bitmap != null) {
                                cache.put(item, bitmap to result.kind)
                                cover = bitmap
                            }
                        }
                        Box(Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp)) {
                            FileRow(
                                item = item,
                                isSelected = key in state.selectedFileKeys,
                                canPreview = key in state.previewableFileKeys,
                                thumbnail = thumb,
                                cover = cover,
                                onOpenFolder = { viewModel.openFolder(item) },
                                onPreview = { viewModel.previewFile(item) },
                                onDownload = { download(listOf(item)) },
                                onSaveAs = { download(listOf(item), saveAs = true) },
                                canMutate = state.canMutateCurrentFolder && item.path != "/",
                                onRename = {
                                    pendingRenameItem = item
                                    renameText = item.editableName
                                },
                                onDelete = { pendingDeleteItems = listOf(item) },
                                onToggleSelection = { viewModel.toggleFileSelection(item) },
                            )
                        }
                    }
                    if (state.pageSize > 0 && state.pageCount > 1) {
                        item(key = "page-bottom") {
                            FilePager(state, viewModel::updatePageSize, viewModel::goToPage)
                        }
                    }
                }

                val spacing = Arrangement.spacedBy(12.dp)
                val split = maxWidth >= 900.dp && maxWidth > maxHeight
                val location = state.breadcrumbs.map { it.rootId to it.path }
                val page = state.pageSize to state.filePage
                var lastLocation by remember { mutableStateOf(location) }
                var lastPage by remember { mutableStateOf(page) }
                LaunchedEffect(location, page, state.isLoading) {
                    if (!state.isLoading && (lastLocation != location || lastPage != page)) {
                        // 等新页布局完成，避免用上一页的行数计算末页的滚动位置。
                        androidx.compose.runtime.withFrameNanos { }
                        val footer = if (state.pageCount > 1) 1 else 0
                        val pager = listState.layoutInfo.totalItemsCount - state.files.size - footer - 1
                        val target = if (lastLocation != location) pager - 1 else pager
                        listState.scrollToItem(target.coerceAtLeast(0))
                        lastLocation = location
                        lastPage = page
                    }
                }
                if (split) {
                    val sidebar = (maxWidth * 0.35f).coerceIn(336.dp, 408.dp)
                    Row(Modifier.fillMaxSize()) {
                        LazyColumn(
                            modifier = Modifier.width(sidebar),
                            contentPadding = insets,
                            verticalArrangement = spacing,
                            content = settings,
                        )
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f),
                            contentPadding = insets,
                            verticalArrangement = spacing,
                            content = browser,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = insets,
                        verticalArrangement = spacing,
                    ) {
                        settings()
                        browser()
                    }
                }
            }
        }
        ViewerMark(state.viewerLabel, Modifier.fillMaxSize())
    }
}

@Composable
private fun UpdatePanel(state: LanClientUiState, viewModel: LanFileClientViewModel, modifier: Modifier) {
    val settings = state.updates
    val context = LocalContext.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    var channel by rememberSaveable(settings.channel) { mutableStateOf(settings.channel) }
    val edited = channel.trim() != settings.channel
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("版本更新 · " + settings.current, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "设置") }
        }
        if (settings.available) {
            Text("可更新至 " + settings.latest + " · " + Uri.parse(settings.page).host)
            Row {
                Button(onClick = {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(settings.page))) }
                        .onFailure { viewModel.reportError("无法打开浏览器") }
                }) { Text("查看发布页") }
                TextButton(onClick = viewModel::skipUpdate, enabled = !state.checkingUpdates) { Text("跳过此版") }
            }
        }
        if (expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("每天自动检查", Modifier.weight(1f))
                androidx.compose.material3.Switch(checked = settings.enabled, onCheckedChange = {
                    viewModel.saveUpdates(it, settings.channel)
                })
            }
            OutlinedTextField(
                value = channel, onValueChange = { channel = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), label = { Text("自定义 HTTPS 清单") },
                placeholder = { Text("留空使用官方 GitHub") }
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { viewModel.saveUpdates(settings.enabled, channel) }, enabled = edited) {
                    Text("保存渠道")
                }
                TextButton(onClick = { viewModel.checkUpdates(true) }, enabled = !edited && !state.checkingUpdates) {
                    Text(if (state.checkingUpdates) "正在检查" else "立即检查")
                }
            }
            if (state.updateMessage.isNotBlank()) Text(state.updateMessage, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ViewerMark(viewer: String, modifier: Modifier) {
    if (viewer.isBlank()) return
    var clock by remember { mutableStateOf("") }
    LaunchedEffect(viewer) {
        while (true) {
            clock = java.text.DateFormat.getDateTimeInstance().format(java.util.Date())
            kotlinx.coroutines.delay(10000)
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(viewer + " · " + clock, color = Color.White, maxLines = 2,
            modifier = Modifier.background(Color.Black.copy(alpha = .45f)).padding(4.dp))
    }
}

internal fun usesDarkTheme(mode: ThemeMode, systemDark: Boolean) = when (mode) {
    ThemeMode.System -> systemDark
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
}

@Composable
private fun LanFileTheme(
    mode: ThemeMode,
    content: @Composable () -> Unit,
) {
    val dark = usesDarkTheme(mode, isSystemInDarkTheme())
    val window = LocalActivity.current?.window
    androidx.compose.runtime.SideEffect {
        if (window != null) {
            val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
    }
    val colorScheme = if (dark) {
        darkColorScheme(
            primary = Color(0xFF2DD4BF),
            secondary = Color(0xFF93C5FD),
            tertiary = Color(0xFFFACC15),
            surface = Color(0xFF101827),
            background = Color(0xFF0A0F1D),
            surfaceVariant = Color(0xFF1F2937),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF0F766E),
            secondary = Color(0xFF2563EB),
            tertiary = Color(0xFFB45309),
            surface = Color(0xFFFFFFFF),
            background = Color(0xFFF6F8FB),
            surfaceVariant = Color(0xFFE7EEF6),
        )
    }
    MaterialTheme(colorScheme = colorScheme) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            content = content,
        )
    }
}

@Composable
private fun StatusPanel(
    state: LanClientUiState,
    onOpenDownloaded: () -> Unit,
    onOpenDownloads: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.message.isBlank() && state.error.isNullOrBlank() && state.lastDownloadedPath.isNullOrBlank()) {
        return
    }

    Card(
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (state.error == null) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.errorContainer
            },
        ),
        modifier = modifier,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val text = state.error ?: state.message
            if (text.isNotBlank()) {
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
            val downloadedPath = state.lastDownloadedPath
            if (!downloadedPath.isNullOrBlank()) {
                Text(
                    downloadedPath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = onOpenDownloaded, contentPadding = PaddingValues(horizontal = 0.dp)) {
                    Text("打开下载文件")
                }
                TextButton(onClick = onOpenDownloads, contentPadding = PaddingValues(horizontal = 0.dp)) {
                    Text("打开下载位置")
                }
            }
            TextButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 0.dp)) {
                Text("清除")
            }
        }
    }
}

@Composable
private fun ThemePanel(
    state: LanClientUiState,
    onThemeChange: (ThemeMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text("显示模式", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ThemeMode.entries.forEach { mode ->
                    FilterChip(
                        selected = state.themeMode == mode,
                        onClick = { onThemeChange(mode) },
                        label = {
                            Text(
                                when (mode) {
                                    ThemeMode.System -> "自动"
                                    ThemeMode.Light -> "亮色"
                                    ThemeMode.Dark -> "暗色"
                                }
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingPanel(
    state: LanClientUiState,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onPairCodeChange: (String) -> Unit,
    onClientNameChange: (String) -> Unit,
    onScanQr: () -> Unit,
    onCheckServer: () -> Unit,
    onRequestPairing: () -> Unit,
    onRefreshPairing: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier, shape = RoundedCornerShape(8.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionTitle("连接与配对")
            Button(onClick = onScanQr, enabled = !state.isLoading, modifier = Modifier.fillMaxWidth()) {
                Text("扫码配对或取件")
            }
            OutlinedTextField(
                value = state.manualHost,
                onValueChange = onHostChange,
                label = { Text("服务器地址") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = state.manualPort,
                    onValueChange = onPortChange,
                    label = { Text("端口") },
                    singleLine = true,
                    modifier = Modifier.weight(0.36f),
                )
                OutlinedTextField(
                    value = state.pairCode,
                    onValueChange = onPairCodeChange,
                    label = { Text("配对码 / 安全码") },
                    singleLine = true,
                    modifier = Modifier.weight(0.64f),
                )
            }
            OutlinedTextField(
                value = state.clientName,
                onValueChange = onClientNameChange,
                label = { Text("客户端名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    enabled = !state.isLoading,
                    onClick = onCheckServer,
                ) {
                    Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("检测")
                }
                Button(
                    enabled = !state.isLoading,
                    onClick = onRequestPairing,
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("提交配对")
                }
                if (state.pendingRequestId != null) {
                    ElevatedButton(
                        enabled = !state.isLoading,
                        onClick = onRefreshPairing,
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("刷新审批")
                    }
                }
            }
            state.discoveredDevice?.let { device ->
                Text(
                    "${device.deviceName} · ${device.deviceId} · ${device.host}:${device.port}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                SecurityNotice(
                    title = if (device.preferredAppBaseUrl.startsWith("https://", ignoreCase = true)) {
                        "HTTPS 身份校验已准备"
                    } else {
                        "此地址不支持长期配对"
                    },
                    body = securityBody(
                        baseUrl = device.preferredAppBaseUrl.ifBlank { device.http?.baseUrl.orEmpty() },
                        fingerprint = device.certificateFingerprint.orEmpty()
                            .ifBlank { device.https?.certificateFingerprint.orEmpty() },
                    ),
                    warning = !device.preferredAppBaseUrl.startsWith("https://", ignoreCase = true),
                )
            }
            if (state.pendingStatus != null) {
                Text(
                    "状态：${state.pendingStatus}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ServerPanel(
    state: LanClientUiState,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier, shape = RoundedCornerShape(8.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionTitle("已配对服务器")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.servers.forEach { server ->
                    FilterChip(
                        selected = state.selectedServerId == server.serverId,
                        onClick = { onSelect(server.serverId) },
                        label = {
                            Text(
                                server.serverName.ifBlank { server.host },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
            state.selectedServer?.let { server ->
                ServerSummary(server = server, onRemove = { onRemove(server.serverId) })
            }
        }
    }
}

@Composable
private fun ServerSummary(
    server: PairedServer,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                server.serverId,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${server.host}:${server.port} · ${server.permission}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SecurityNotice(
                title = if (server.baseUrl.startsWith("https://", ignoreCase = true)) {
                    "HTTPS 访问"
                } else {
                    "HTTP 配对已停用"
                },
                body = securityBody(server.baseUrl, server.certificateFingerprint),
                warning = !server.baseUrl.startsWith("https://", ignoreCase = true),
            )
            tokenExpiryBody(server.tokenExpiresAt)?.let { expiry ->
                Text(
                    expiry,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = onRemove) {
            Icon(Icons.Filled.Delete, contentDescription = "移除")
        }
    }
}

@Composable
private fun SecurityNotice(
    title: String,
    body: String,
    warning: Boolean,
    modifier: Modifier = Modifier,
) {
    val container = if (warning) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.42f)
    } else {
        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.36f)
    }
    val content = if (warning) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(container)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            color = content,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            body,
            style = MaterialTheme.typography.bodySmall,
            color = content,
        )
    }
}

private fun securityBody(baseUrl: String, fingerprint: String): String {
    val trimmedBaseUrl = baseUrl.trim().trimEnd('/')
    val fingerprintText = shortFingerprint(fingerprint)
    return when {
        trimmedBaseUrl.startsWith("https://", ignoreCase = true) && fingerprintText.isNotEmpty() ->
            "$trimmedBaseUrl\n证书 SHA-256：$fingerprintText"
        trimmedBaseUrl.startsWith("https://", ignoreCase = true) ->
            "$trimmedBaseUrl\n使用系统证书链与域名校验；不会回退到 HTTP。"
        trimmedBaseUrl.startsWith("http://", ignoreCase = true) ->
            "$trimmedBaseUrl\n长期配对只允许 HTTPS。请检查服务端 HTTPS 端口或扫描设备配对码。"
        trimmedBaseUrl.isNotEmpty() ->
            "$trimmedBaseUrl\n未知协议，请确认服务器地址是否正确。"
        else ->
            "尚未收到服务器访问地址。"
    }
}

private fun tokenExpiryBody(expiresAt: String): String? {
    val date = expiresAt.trim().take(10).takeIf { it.length == 10 } ?: return null
    return "访问凭据签发时有效至 $date；实际状态以服务器授权为准。"
}

private fun shortFingerprint(fingerprint: String): String {
    val compact = fingerprint
        .trim()
        .replace(":", "")
        .replace(" ", "")
        .uppercase()
    if (compact.length < 16) return compact
    return compact.chunked(2).joinToString(":").let { formatted ->
        "${formatted.take(23)}...${formatted.takeLast(23)}"
    }
}

@Composable
private fun BrowserPanel(
    state: LanClientUiState,
    onBack: () -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onDownloadSelected: () -> Unit,
    onDownloadSelectedZip: () -> Unit,
    onSaveSelectedAs: () -> Unit,
    onSaveSelectedZipAs: () -> Unit,
    onUpload: (Boolean) -> Unit,
    onDeleteSelected: () -> Unit,
    onSortKey: (FileSortKey) -> Unit,
    onToggleSortDirection: () -> Unit,
    onBreadcrumb: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier, shape = RoundedCornerShape(8.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    enabled = state.breadcrumbs.size > 1 && !state.isLoading,
                    onClick = onBack,
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
                Column(Modifier.weight(1f)) {
                    SectionTitle("文件")
                    Text(
                        state.breadcrumbs.joinToString(" / ") { it.label },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                state.breadcrumbs.forEachIndexed { index, breadcrumb ->
                    AssistChip(
                        onClick = { onBreadcrumb(index) },
                        label = { Text(breadcrumb.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }

            if (state.selectedServer != null) {
                val selectedItemCount = state.selectedItems.size
                val selectedFileCount = state.selectedFiles.size
                val selectedFolderCount = state.selectedFolders.size
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                when {
                                    selectedItemCount == 0 -> "${state.files.size} 项"
                                    selectedFolderCount == 0 -> "已选 $selectedFileCount 个文件"
                                    selectedFileCount == 0 -> "已选 $selectedFolderCount 个文件夹"
                                    else -> "已选 $selectedFileCount 个文件、$selectedFolderCount 个文件夹"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (state.canUpload) OutlinedButton(
                                enabled = state.canUpload && !state.isLoading,
                                onClick = { onUpload(false) },
                            ) {
                                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("上传文件")
                            }
                            if (state.canCreateFolder) OutlinedButton(enabled = state.canCreateFolder && !state.isLoading,
                                onClick = { onUpload(true) }) { Text("上传文件夹") }
                            OutlinedButton(
                                enabled = state.files.isNotEmpty(),
                                onClick = onSelectAll,
                            ) {
                                Text(if (state.pageSize > 0) "全选本页" else "全选")
                            }
                            if (selectedItemCount > 0) {
                                OutlinedButton(
                                    enabled = selectedItemCount > 0,
                                    onClick = onClearSelection,
                                ) {
                                    Text("取消选择")
                                }
                                Button(
                                    enabled = selectedFileCount > 0 && state.canDownloadSelected && !state.isLoading,
                                    onClick = onDownloadSelected,
                                ) {
                                    Text("批量下载")
                                }
                                Button(
                                    enabled = selectedItemCount > 0 && state.canDownloadZip && !state.isLoading,
                                    onClick = onDownloadSelectedZip,
                                ) {
                                    Text("打包 ZIP")
                                }
                                OutlinedButton(
                                    enabled = selectedFileCount > 0 && state.canDownloadSelected && !state.isLoading,
                                    onClick = onSaveSelectedAs,
                                ) {
                                    Text("批量另存为")
                                }
                                OutlinedButton(
                                    enabled = selectedItemCount > 0 && state.canDownloadZip && !state.isLoading,
                                    onClick = onSaveSelectedZipAs,
                                ) {
                                    Text("另存 ZIP")
                                }
                                OutlinedButton(
                                    enabled = selectedItemCount > 0 && state.canDeleteSelected &&
                                        state.selectedItems.none { it.path == "/" } && !state.isLoading,
                                    onClick = onDeleteSelected,
                                ) {
                                    Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("删除所选")
                                }
                            }
                        }
                        Text(
                            when {
                                state.canMutateCurrentFolder -> "删除文件夹会同时删除其中内容。"
                                state.files.any { it.rights.requireApproval } -> "下载需审批"
                                state.currentRootId != null -> "只读"
                                else -> "共享目录"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            SortBar(
                state = state,
                onSortKey = onSortKey,
                onToggleDirection = onToggleSortDirection,
            )

            if (!state.canBrowse) {
                Text(
                    "未选择服务器",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }

            if (state.isLoading && state.files.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("加载中")
                }
            }

        }
    }
}

/** 文件选择器打开期间保留原始服务器和选中项，不依赖刷新后的目录。 */
class DownloadPicker : androidx.lifecycle.ViewModel() {
    var pending: Transfer? = null
    var uploadTarget: Triple<String, String, String>? = null
}

@Composable
private fun DownloadPanel(queue: DownloadQueue, transfers: List<Transfer>, dismiss: () -> Unit) {
    val context = LocalContext.current
    var removing by remember { mutableStateOf<Transfer?>(null) }
    val deletionScope = rememberCoroutineScope()
    removing?.let { task ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("删除本地副本？") },
            text = { Text("${task.localPath}\n仅删除此设备上的文件，服务器原件不变。") },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    deletionScope.launch {
                        val deleted = runCatching { queue.deleteLocalCopy(task) }.getOrDefault(false)
                        val message = if (deleted) "本地副本已删除" else
                            "文件已变更或无法确认，请在系统文件管理器中搜索「${task.localPath?.substringAfterLast('/')}」"
                        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    }
                }) { Text("删除本地副本", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
    var direction by rememberSaveable { mutableStateOf(QueueDirection.All) }
    var statusFilter by rememberSaveable { mutableStateOf(QueueStatus.All) }
    var query by rememberSaveable { mutableStateOf("") }
    val visible = transfers.filter { it.matches(direction, statusFilter) &&
        (it.id.contains(query.trim(), ignoreCase = true) || it.name.contains(query.trim(), ignoreCase = true)) }
    var actionsOpen by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("传输队列", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = { openDownloadsFolder(context) }) { Text("下载目录") }
                }
                val limits by queue.limits.collectAsStateWithLifecycle()
                OutlinedTextField(query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("任务编号或文件名") })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    LimitMenu("并发", limits.parallel, (1..4).toList(), { it.toString() }) {
                        queue.configure(limits.copy(parallel = it))
                    }
                    val rates = com.jetbrains.kmpapp.downloads.TransferLimits.rates
                    val label: (Int) -> String = {
                        when {
                            it == 0 -> "不限速"
                            it < 1024 -> "$it KiB/s"
                            else -> "${it / 1024} MiB/s"
                        }
                    }
                    LimitMenu("上传", limits.uploadKiB, rates, label) { queue.configure(limits.copy(uploadKiB = it)) }
                    LimitMenu("下载", limits.downloadKiB, rates, label) { queue.configure(limits.copy(downloadKiB = it)) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ChoiceMenu(direction.label, QueueDirection.entries, { it.label }) { direction = it }
                    ChoiceMenu(statusFilter.label, QueueStatus.entries, { it.label }) { statusFilter = it }
                    Box {
                        TextButton(enabled = visible.isNotEmpty(), onClick = { actionsOpen = true }) {
                            Text("批量操作")
                        }
                        DropdownMenu(actionsOpen, onDismissRequest = { actionsOpen = false }) {
                            QueueAction.entries.forEach { action ->
                                val targets = visible.filter(action::accepts)
                                DropdownMenuItem(text = { Text("${action.label}（${targets.size} 项）") },
                                    enabled = targets.isNotEmpty(), onClick = {
                                        actionsOpen = false
                                        queue.controlBatch(targets.mapTo(hashSetOf()) { it.id }, action)
                                    })
                            }
                        }
                    }
                }
                if (visible.isEmpty()) Text(if (transfers.isEmpty()) "暂无传输任务" else "没有符合条件的任务",
                    Modifier.padding(vertical = 16.dp))
                LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(visible, key = { it.id }) { task ->
                        Column {
                            Text(task.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            androidx.compose.foundation.text.selection.SelectionContainer {
                                Text(task.id, style = MaterialTheme.typography.bodySmall)
                            }
                            Text("尝试 ${task.attempts} 次", style = MaterialTheme.typography.bodySmall)
                            if (!task.directoryOnly) {
                                val scope = rememberCoroutineScope()
                                var record by remember(task.id) { mutableStateOf("") }
                                var querying by remember(task.id) { mutableStateOf(false) }
                                TextButton(enabled = !querying, onClick = {
                                    querying = true
                                    scope.launch { try { record = queue.serverRecord(task) } finally { querying = false } }
                                }) { Text(if (querying) "查询中" else "查询电脑端记录") }
                                if (record.isNotEmpty()) Text(record, style = MaterialTheme.typography.bodySmall)
                            }
                            if (task.lastError.isNotBlank()) Text(
                                "最近异常 · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(task.lastErrorAt))} · ${task.lastError}",
                                style = MaterialTheme.typography.bodySmall)
                            if (task.finishedAt > 0) Text(
                                "完成 · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(task.finishedAt))}",
                                style = MaterialTheme.typography.bodySmall)
                            task.folder?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            val status = (if (task.upload) "上传" else "下载") + " · " + task.message.ifBlank { "等待中" }
                            val size = if (task.total >= 0) " / " + formatBytes(task.total) else ""
                            Text("$status · ${formatBytes(task.bytes)}$size", style = MaterialTheme.typography.bodySmall,
                                color = if (task.stage == Stage.Failed) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant)
                            if (task.stage != Stage.Done) {
                                if (task.total > 0) LinearProgressIndicator(
                                    progress = { (task.bytes.toFloat() / task.total).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                                ) else if (task.stage == Stage.Running) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
                                }
                            }
                            if (!task.upload && task.stage == Stage.Done && task.localPath != null) {
                                Text(task.localPath, style = MaterialTheme.typography.bodySmall)
                            }
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                when (task.stage) {
                                    Stage.Queued, Stage.Running -> TextButton(onClick = { queue.control(task.id, DownloadQueue.PAUSE) }) {
                                        Text("暂停")
                                    }
                                    Stage.Paused, Stage.Failed -> TextButton(onClick = { queue.control(task.id, DownloadQueue.RESUME) }) {
                                        Text(if (task.zip) "重新下载" else if (task.stage == Stage.Failed) "重试" else "继续")
                                    }
                                    Stage.Done -> if (!task.upload && task.output != null && task.localPath != null) {
                                        TextButton(onClick = { openDownloadedFile(context, task.localPath, task.output) }) {
                                            Text("打开")
                                        }
                                        TextButton(onClick = {
                                            if (task.localRevision != null) removing = task else Toast.makeText(context,
                                                "请在系统文件管理器中搜索「${task.localPath.substringAfterLast('/')}」并删除",
                                                Toast.LENGTH_LONG).show()
                                        }) { Text("删除本地副本", color = MaterialTheme.colorScheme.error) }
                                    }
                                }
                                TextButton(onClick = { queue.control(task.id, DownloadQueue.REMOVE) }) {
                                    Text(if (task.stage == Stage.Done) "移除记录" else "取消")
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    val finished = visible.filter { it.stage == Stage.Done }
                    TextButton(enabled = finished.isNotEmpty(),
                        onClick = { queue.clearFinished(finished.mapTo(hashSetOf()) { it.id }) }) { Text("清除已完成") }
                    TextButton(onClick = dismiss) { Text("关闭") }
                }
            }
        }
    }
}

@Composable
private fun LimitMenu(title: String, value: Int, options: List<Int>, label: (Int) -> String, select: (Int) -> Unit) {
    ChoiceMenu("$title · ${label(value)}", options, label, select)
}

@Composable
private fun <T> ChoiceMenu(title: String, options: List<T>, label: (T) -> String, select: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) { Text(title) }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option -> DropdownMenuItem(text = { Text(label(option)) }, onClick = {
                select(option)
                expanded = false
            }) }
        }
    }
}

@Composable
private fun FilePager(state: LanClientUiState, onSize: (Int) -> Unit, onPage: (Int) -> Unit) {
    val label: (Int) -> String = { if (it == 0) "不分页" else "每页 $it 项" }
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        ChoiceMenu(label(state.pageSize), listOf(0, 20, 50, 100), label, onSize)
        if (state.pageCount > 1) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(enabled = !state.isLoading && state.hasPreviousPage,
                    onClick = { onPage(state.filePage - 1) }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "上一页")
                }
                Text("${state.filePage} / ${state.pageCount}", style = MaterialTheme.typography.bodyMedium)
                IconButton(enabled = !state.isLoading && state.hasNextPage,
                    onClick = { onPage(state.filePage + 1) }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, "下一页")
                }
            }
        }
    }
}

@Composable
private fun SortBar(
    state: LanClientUiState,
    onSortKey: (FileSortKey) -> Unit,
    onToggleDirection: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
    ) {
        FlowRow(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FileSortKey.entries.forEach { key ->
                FilterChip(
                    selected = state.sortKey == key,
                    onClick = { onSortKey(key) },
                    label = { Text(key.label()) },
                )
            }
            TextButton(onClick = onToggleDirection) {
                Text(if (state.sortDirection == SortDirection.Asc) "升序" else "降序")
            }
        }
    }
}

@Composable
private fun FileRow(
    item: FileItem,
    isSelected: Boolean,
    canPreview: Boolean,
    thumbnail: PreviewContent?,
    cover: ImageBitmap?,
    onOpenFolder: () -> Unit,
    onPreview: () -> Unit,
    onDownload: () -> Unit,
    onSaveAs: () -> Unit,
    canMutate: Boolean,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onToggleSelection: () -> Unit,
) {
    var menuExpanded by remember(item.fileKey()) { mutableStateOf(false) }
    val rowClick = when {
        item.isFolder -> onOpenFolder
        canPreview -> onPreview
        else -> null
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = rowClick != null) { rowClick?.invoke() }
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Checkbox(
            checked = isSelected,
            onCheckedChange = { onToggleSelection() },
            modifier = Modifier.size(36.dp),
        )

        FileThumb(
            item = item,
            thumbnail = thumbnail,
            cover = cover,
            canPreview = canPreview,
        )

        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (item.isFolder) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                    append(if (item.isFolder) item.path else "${formatBytes(item.size)} · ${item.path}")
                    if (canPreview) append(" · 可预览")
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (canPreview) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (thumbnail?.kind == PreviewKind.Text && thumbnail.text.isNotBlank()) {
                Text(
                    thumbnail.text.lineSequence().firstOrNull().orEmpty().trim().take(80),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box {
            IconButton(onClick = { menuExpanded = true }) {
                Icon(Icons.Filled.MoreVert, contentDescription = "更多操作")
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                if (item.isFolder) {
                    DropdownMenuItem(
                        text = { Text("打开") },
                        onClick = {
                            menuExpanded = false
                            onOpenFolder()
                        },
                    )
                } else {
                    DropdownMenuItem(
                        text = { Text("预览") },
                        enabled = canPreview,
                        onClick = {
                            menuExpanded = false
                            onPreview()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(if (item.rights.requireApproval) "申请下载" else "下载") },
                        enabled = item.rights.download,
                        onClick = {
                            menuExpanded = false
                            onDownload()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("另存为") },
                        enabled = item.rights.download,
                        onClick = {
                            menuExpanded = false
                            onSaveAs()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("重命名") },
                    enabled = canMutate && item.canRename,
                    onClick = {
                        menuExpanded = false
                        onRename()
                    },
                )
                DropdownMenuItem(
                    text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                    enabled = canMutate && item.rights.delete,
                    onClick = {
                        menuExpanded = false
                        onDelete()
                    },
                )
            }
        }
    }
}

@Composable
private fun FileThumb(
    item: FileItem,
    thumbnail: PreviewContent?,
    cover: ImageBitmap?,
    canPreview: Boolean,
) {
    Box(
        modifier = Modifier
            .size(54.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (cover != null) {
            Image(cover, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (thumbnail != null) Text(
                if (thumbnail.kind == PreviewKind.Video) "▶" else "♫",
                modifier = Modifier.align(Alignment.BottomEnd)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(topStart = 5.dp))
                    .padding(horizontal = 4.dp),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
            )
            return@Box
        }
        Text(
            when {
                item.isFolder -> "DIR"
                thumbnail?.kind == PreviewKind.Text -> "TXT"
                thumbnail?.kind == PreviewKind.Audio || thumbnail?.kind == PreviewKind.Video ->
                    item.name.substringAfterLast('.').take(5).uppercase()
                canPreview -> item.name.substringAfterLast('.', "VIEW").take(5).uppercase()
                else -> "FILE"
            },
            style = MaterialTheme.typography.labelSmall,
            color = if (canPreview || item.isFolder) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

private fun formatBytes(size: Long): String {
    if (size < 1024) return "$size B"
    val kb = size / 1024.0
    if (kb < 1024) return "${(kb * 10).toInt() / 10.0} KB"
    val mb = kb / 1024.0
    if (mb < 1024) return "${(mb * 10).toInt() / 10.0} MB"
    val gb = mb / 1024.0
    return "${(gb * 10).toInt() / 10.0} GB"
}

private fun FileSortKey.label(): String {
    return when (this) {
        FileSortKey.Name -> "文件名"
        FileSortKey.Modified -> "时间"
        FileSortKey.Size -> "大小"
        FileSortKey.Type -> "类型"
    }
}

@Composable
private fun PreviewDialog(
    viewer: String,
    allowDownload: Boolean,
    preview: PreviewContent,
    onDownload: () -> Unit,
    onOpenSystem: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Box {
            Card(shape = RoundedCornerShape(8.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(preview.fileName, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                when (preview.kind) {
                    PreviewKind.Image, PreviewKind.Video -> Unit // handled by MediaWindow
                    PreviewKind.Pdf -> DocumentPreview(preview)
                    PreviewKind.Text -> {
                        Text(
                            preview.text,
                            modifier = Modifier
                                .fillMaxWidth()
                                .size(width = 320.dp, height = 420.dp)
                                .verticalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    PreviewKind.Audio -> {
                        StreamPlayer(
                            preview = preview,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .size(width = 320.dp, height = 224.dp),
                        )
                    }
                    PreviewKind.Office -> {
                        if (preview.fileName.substringAfterLast('.').lowercase() in
                            listOf("docx", "xlsx", "pptx", "odt", "ods", "odp")) {
                            DocumentPreview(preview)
                        } else {
                            Text("此格式需要本机办公应用。")
                        }
                        Text(
                            formatBytes(preview.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(enabled = allowDownload && viewer.isBlank() && preview.size <= 32L * 1024 * 1024, onClick = onOpenSystem) {
                            Text("系统预览")
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (allowDownload) {
                        TextButton(enabled = allowDownload, onClick = onDownload) { Text("加入下载队列") }
                    }
                    OutlinedButton(onClick = onDismiss) { Text("关闭") }
                }
            }
        }
            ViewerMark(viewer, Modifier.matchParentSize())
        }
    }
}

@Composable
internal fun MediaWindow(
    preview: PreviewContent, viewer: String, placeholder: ImageBitmap?, previous: Boolean, next: Boolean,
    onStep: (Int) -> Unit, onDownload: (() -> Unit)?, onDismiss: () -> Unit,
    protectedVideo: Boolean = true,
) {
    val photo = preview.kind == PreviewKind.Image
    val activity = LocalActivity.current as? MainActivity
    val picture = !photo && activity?.inPicture == true
    val videoBounds = remember { android.graphics.Rect() }
    var immersive by rememberSaveable { mutableStateOf(false) }
    val dismiss = { if (immersive) immersive = false else onDismiss() }
    val content: @Composable () -> Unit = {
        val view = LocalView.current
        DisposableEffect(immersive, view, picture) {
            val window = if (photo) (view.parent as? DialogWindowProvider)?.window else activity?.window
            val bars = window?.let { WindowCompat.getInsetsController(it, view) }
            if (immersive && !picture) bars?.hide(WindowInsetsCompat.Type.systemBars())
            onDispose { if (immersive && !picture) bars?.show(WindowInsetsCompat.Type.systemBars()) }
        }
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(Modifier.fillMaxSize().then(if (immersive || picture) Modifier else Modifier.safeDrawingPadding())) {
                    if (!immersive && !picture) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "关闭") }
                        Text(preview.fileName, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (onDownload != null) TextButton(onClick = onDownload) { Text("下载", color = Color.White) }
                        if (!photo && !protectedVideo && activity?.supportsPicture == true) {
                            val session = androidx.lifecycle.viewmodel.compose.viewModel<PlaybackSession>()
                            TextButton(onClick = {
                                val size = session.player?.videoSize ?: return@TextButton
                                if (!activity.startPicture(size.width, size.height, videoBounds)) {
                                    Toast.makeText(activity, "请在系统设置中允许画中画", Toast.LENGTH_SHORT).show()
                                }
                            }, enabled = session.player != null && session.failure == null) {
                                Text("画中画", color = Color.White)
                            }
                        }
                        TextButton(onClick = { immersive = true }) { Text("全屏", color = Color.White) }
                    }
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        if (photo) DocumentPreview(preview, onTap = { immersive = !immersive }, onStep = onStep, placeholder = placeholder)
                        else StreamPlayer(preview, Modifier.fillMaxSize(), immersive || picture, picture, videoBounds)
                    }
                    if (!immersive && photo && (previous || next)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            IconButton(enabled = previous, onClick = { onStep(-1) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "上一张") }
                            IconButton(enabled = next, onClick = { onStep(1) }) { Icon(Icons.AutoMirrored.Filled.ArrowForward, "下一张") }
                        }
                    }
                }
                if (immersive && !picture) IconButton(onClick = { immersive = false },
                    modifier = Modifier.align(Alignment.TopStart).safeDrawingPadding().background(Color.Black.copy(alpha = .5f))) {
                    Icon(Icons.Default.Close, "退出全屏")
                }
                ViewerMark(viewer, Modifier.matchParentSize())
            }
        }
    }
    if (photo) {
        Dialog(onDismissRequest = dismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
            content = content)
    } else {
        BackHandler(enabled = !picture, onBack = dismiss)
        content()
    }
}

@Composable
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun StreamPlayer(
    preview: PreviewContent,
    modifier: Modifier = Modifier,
    immersive: Boolean = false,
    picture: Boolean = false,
    videoBounds: android.graphics.Rect? = null,
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val session = androidx.lifecycle.viewmodel.compose.viewModel<PlaybackSession>()
    DisposableEffect(session, preview, activity) {
        session.attach(context, preview)
        onDispose {
            if (activity?.isChangingConfigurations != true) session.close()
        }
    }
    val app = context.applicationContext
    fun checkScreen() {
        val power = app.getSystemService(android.os.PowerManager::class.java)
        val keyguard = app.getSystemService(android.app.KeyguardManager::class.java)
        if (!power.isInteractive || keyguard.isKeyguardLocked) session.screenLocked()
    }
    DisposableEffect(app, session) {
        // 不把旋转引起的 Activity 重建当成锁屏。解锁后由用户决定何时继续。
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) session.screenLocked()
            }
        }
        ContextCompat.registerReceiver(app, receiver, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        checkScreen()
        onDispose { app.unregisterReceiver(receiver) }
    }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { checkScreen() }
    val player = session.player
    if (picture && player != null) {
        PictureControls(player)
        androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) {
            if (!session.allowLockedPlayback) player.pause()
        }
    }
    var showSpeed by rememberSaveable { mutableStateOf(false) }
    if (showSpeed && player != null) {
        PlaybackSpeedPicker(session.speed, { player.setPlaybackSpeed(it); showSpeed = false }, { showSpeed = false })
    }
    val waiting = session.waiting
    val failure = session.failure
    LaunchedEffect(player, waiting, failure) {
        if (player != null && waiting && failure == null) {
            delay(20000L)
            session.checkTimeout(player)
        }
    }
    Column(modifier) {
        if (!immersive) FlowRow(verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = session.software, onCheckedChange = { session.restart(context, it) })
                Text("优先本机软解", style = MaterialTheme.typography.labelSmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = session.allowLockedPlayback, onCheckedChange = { session.allowLockedPlayback = it })
                Text("允许锁屏播放", style = MaterialTheme.typography.labelSmall)
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
        val message = failure
        if (message != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(message, style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { session.restart(context) }) { Text("重试") }
            }
        } else if (player != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize().onGloballyPositioned { layout ->
                    if (videoBounds != null && !picture) {
                        val frame = layout.boundsInWindow()
                        videoBounds.set(frame.left.toInt(), frame.top.toInt(), frame.right.toInt(), frame.bottom.toInt())
                    }
                },
                factory = {
                    PlayerView(it).apply {
                        val controls = findViewById<android.widget.LinearLayout>(androidx.media3.ui.R.id.exo_basic_controls)
                        val settings = findViewById<android.view.View>(androidx.media3.ui.R.id.exo_settings)
                        if (controls != null && settings != null) {
                            val speed = android.widget.Button(it, null, android.R.attr.borderlessButtonStyle).apply {
                                tag = "media-speed"
                                contentDescription = "选择播放倍速"
                                setTextColor(android.graphics.Color.WHITE)
                                isAllCaps = false
                                textSize = 14f
                                minWidth = 0
                                minimumWidth = 0
                                setPadding(0, 0, 0, 0)
                                setOnClickListener { showSpeed = true }
                            }
                            controls.addView(speed, controls.indexOfChild(settings),
                                android.widget.LinearLayout.LayoutParams((60 * resources.displayMetrics.density).toInt(), -1))
                        }
                        if (preview.kind == PreviewKind.Audio) controllerShowTimeoutMs = 0
                    }
                },
                onRelease = { it.player = null },
                update = {
                    it.player = player
                    it.useController = !picture
                    it.findViewWithTag<android.widget.Button>("media-speed")?.text = speedLabel(session.speed)
                },
            )
            if (waiting) CircularProgressIndicator()
        } else {
            CircularProgressIndicator()
        }
        }
    }
}

private fun speedLabel(rate: Float) = rate.toString().removeSuffix(".0") + "×"

@Composable
private fun PlaybackSpeedPicker(rate: Float, choose: (Float) -> Unit, dismiss: () -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(shape = MaterialTheme.shapes.medium,
            modifier = Modifier.safeDrawingPadding().padding(12.dp).widthIn(max = 380.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("播放倍速", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = dismiss) { Icon(Icons.Default.Close, "关闭倍速选择") }
                }
                for (row in listOf(listOf(1f, 1.25f, 1.5f, 2f), listOf(.25f, .5f, .75f, 1.75f))) {
                    Row(Modifier.fillMaxWidth()) {
                        for (value in row) {
                            val modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                            if (rate == value) {
                                Button(onClick = { choose(value) }, modifier = modifier,
                                    contentPadding = PaddingValues(0.dp)) { Text(speedLabel(value)) }
                            } else {
                                TextButton(onClick = { choose(value) }, modifier = modifier,
                                    contentPadding = PaddingValues(0.dp)) { Text(speedLabel(value)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QrScannerDialog(
    onCode: (String) -> Unit,
    onDismiss: () -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val found = remember { AtomicBoolean(false) }
    val provider = remember { ProcessCameraProvider.getInstance(context) }
    val analysis = remember { ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build() }
    val cameraPreview = remember { Preview.Builder().build() }
    DisposableEffect(provider) {
        onDispose {
            found.set(true)
            analysis.clearAnalyzer()
            if (provider.isDone) runCatching { provider.get().unbind(cameraPreview, analysis) }
            executor.shutdownNow()
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Card(shape = RoundedCornerShape(8.dp)) {
            Column(
                modifier = Modifier.widthIn(max = 660.dp).safeDrawingPadding().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("扫描配对码或取件码", style = MaterialTheme.typography.titleMedium)
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .heightIn(max = 650.dp),
                    factory = { viewContext ->
                        PreviewView(viewContext).also { previewView ->
                            previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
                            fun rotate() {
                                val orientation = previewView.display?.rotation ?: return
                                cameraPreview.targetRotation = orientation
                                analysis.targetRotation = orientation
                            }
                            val displays = viewContext.getSystemService(android.hardware.display.DisplayManager::class.java)
                            val listener = object : android.hardware.display.DisplayManager.DisplayListener {
                                override fun onDisplayChanged(id: Int) = rotate()
                                override fun onDisplayAdded(id: Int) = Unit
                                override fun onDisplayRemoved(id: Int) = Unit
                            }
                            previewView.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                                override fun onViewAttachedToWindow(v: android.view.View) {
                                    displays?.registerDisplayListener(listener, null)
                                    rotate()
                                }
                                override fun onViewDetachedFromWindow(v: android.view.View) {
                                    displays?.unregisterDisplayListener(listener)
                                }
                            })
                            provider.addListener(
                                {
                                    if (!found.get()) runCatching {
                                        val cameraProvider = provider.get()
                                        rotate()
                                        cameraPreview.setSurfaceProvider(previewView.surfaceProvider)
                                        analysis.setAnalyzer(executor) { imageProxy ->
                                            if (found.get()) {
                                                imageProxy.close()
                                                return@setAnalyzer
                                            }

                                            val text = try { decodeQrCode(imageProxy) } finally { imageProxy.close() }
                                            if (text != null && found.compareAndSet(false, true)) {
                                                previewView.post { onCode(text) }
                                            }
                                        }

                                        cameraProvider.bindToLifecycle(
                                            lifecycleOwner,
                                            CameraSelector.DEFAULT_BACK_CAMERA,
                                            cameraPreview,
                                            analysis,
                                        )
                                    }.onFailure {
                                        previewView.post { onError("无法启动相机：${it.message ?: "未知错误"}") }
                                    }
                                },
                                ContextCompat.getMainExecutor(viewContext),
                            )
                        }
                    },
                )

                OutlinedButton(onClick = onDismiss) {
                    Text("取消")
                }
            }
        }
    }
}

private fun decodeQrCode(imageProxy: ImageProxy): String? {
    val plane = imageProxy.planes.firstOrNull() ?: return null
    val buffer = plane.buffer
    val rowStride = plane.rowStride
    val height = imageProxy.height
    val data = ByteArray(rowStride * height)
    val length = minOf(buffer.remaining(), data.size)
    buffer.get(data, 0, length)

    val source = PlanarYUVLuminanceSource(
        data,
        rowStride,
        height,
        0,
        0,
        imageProxy.width,
        imageProxy.height,
        false,
    )
    val binaryBitmap = BinaryBitmap(HybridBinarizer(source))
    val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
    )
    return runCatching { MultiFormatReader().decode(binaryBitmap, hints).text }.getOrNull()
}

private fun openDownloadedFile(context: Context, path: String?, uriString: String?) {
    val uri = when {
        !uriString.isNullOrBlank() && uriString.startsWith("content:") -> uriString.toUri()
        !uriString.isNullOrBlank() && uriString.startsWith("file:") && !path.isNullOrBlank() -> {
            val file = File(path)
            if (!file.exists()) {
                Toast.makeText(context, "下载文件不存在", Toast.LENGTH_SHORT).show()
                return
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
        !path.isNullOrBlank() -> {
            val file = File(path)
            if (!file.exists()) {
                Toast.makeText(context, "下载文件不存在", Toast.LENGTH_SHORT).show()
                return
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
        else -> {
            Toast.makeText(context, "没有可打开的下载文件", Toast.LENGTH_SHORT).show()
            return
        }
    }

    val name = path?.substringAfterLast('/') ?: uri.lastPathSegment ?: ""
    val mimeType = URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, mimeType)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    runCatching {
        context.startActivity(Intent.createChooser(intent, "打开文件"))
    }.onFailure {
        Toast.makeText(context, "没有可打开该文件的应用", Toast.LENGTH_SHORT).show()
    }
}

private fun openDownloadsFolder(context: Context) {
    val tree = context.getSharedPreferences("download-location", Context.MODE_PRIVATE).getString("tree", null)?.toUri()
    val intent = if (tree == null) Intent(DownloadManager.ACTION_VIEW_DOWNLOADS) else {
        val folder = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
        Intent(Intent.ACTION_VIEW).setDataAndType(folder, "vnd.android.document/directory").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(intent)
    }.onFailure {
        Toast.makeText(context, "请在文件管理器中打开所选下载目录", Toast.LENGTH_LONG).show()
    }
}

private fun savePreviewTempFile(
    context: Context,
    fileName: String,
    bytes: ByteArray,
): DownloadedFile {
    val directory = File(context.cacheDir, "preview").apply { mkdirs() }
    val isolated = File(directory, java.util.UUID.randomUUID().toString())
    check(isolated.mkdir())
    val target = File(isolated, fileName.toSafeFileName())
    require(target.canonicalFile.parentFile == isolated.canonicalFile)
    target.writeBytes(bytes)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
    return DownloadedFile(
        fileName = target.name,
        localPath = target.absolutePath,
        size = target.length(),
        contentUri = uri.toString(),
    )
}

private fun String.toSafeFileName(): String {
    val cleaned = trim().ifBlank { "download.bin" }
    return cleaned.map { char ->
        if (char in arrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')) '-' else char
    }.joinToString("")
}
