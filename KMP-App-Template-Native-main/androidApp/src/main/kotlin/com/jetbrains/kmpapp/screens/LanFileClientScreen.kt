package com.jetbrains.kmpapp.screens

import android.Manifest
import android.app.DownloadManager
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.saveable.rememberSaveable
import com.jetbrains.kmpapp.LanFileServerApp
import com.jetbrains.kmpapp.MainActivity
import androidx.activity.compose.LocalActivity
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
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.runtime.DisposableEffect
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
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
import android.util.Base64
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
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val uiScope = rememberCoroutineScope()
    var showScanner by remember { mutableStateOf(false) }
    var pickupLink by remember { mutableStateOf<Uri?>(null) }
    val queue = (context.applicationContext as LanFileServerApp).downloads
    val transfers by queue.tasks.collectAsStateWithLifecycle()
    val queueError by queue.error.collectAsStateWithLifecycle()
    LaunchedEffect(queueError) { queueError?.let(viewModel::reportError) }
    val activity = LocalActivity.current as? MainActivity
    var showDownloads by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(activity?.openDownloads) {
        if (activity?.openDownloads == true) {
            showDownloads = true
            activity.openDownloads = false
        }
    }
    val picker = androidx.lifecycle.viewmodel.compose.viewModel<DownloadPicker>()
    var pendingDeleteItems by remember { mutableStateOf<List<FileItem>>(emptyList()) }
    var pendingRenameItem by remember { mutableStateOf<FileItem?>(null) }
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
        val task = Transfer("", serverId, items, zip, tree = tree)
        if (saveAs) {
            picker.pending = task
            when {
                tree -> saveFolder.launch(null)
                zip -> saveZip.launch(task.name)
                else -> saveFile.launch(task.name)
            }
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
    LanFileTheme(state.themeMode) {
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
            val previewItem = state.files.firstOrNull { it.path == preview.path && it.rootId == preview.rootId } ?: return@let
            PreviewDialog(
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
                val contentMaxWidth = if (maxWidth > 900.dp) 1120.dp else maxWidth
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        top = scaffoldPadding.calculateTopPadding() + 8.dp,
                        end = 16.dp,
                        bottom = safePadding.calculateBottomPadding() + 16.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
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
                    items(state.files, key = { "file:${state.selectedServerId}:${it.fileKey()}" }) { item ->
                        val key = item.fileKey()
                        var thumb by remember(state.selectedServerId, item) { mutableStateOf<PreviewContent?>(null) }
                        var cover by remember(state.selectedServerId, item) { mutableStateOf<ImageBitmap?>(null) }
                        LaunchedEffect(state.selectedServerId, item) {
                            if (item.isFolder) return@LaunchedEffect
                            delay(130)
                            val result = viewModel.rowThumbnail(item) ?: return@LaunchedEffect
                            if (result.kind == PreviewKind.Video || result.kind == PreviewKind.Audio) {
                                thumb = PreviewContent(item.name, result.kind)
                                cover = mediaCover(result)?.asImageBitmap()
                            } else {
                                thumb = result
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
                }
            }
        }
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
                Text(
                    "自动同步已启用，文件列表会跟随服务器变化刷新",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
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
                                    selectedItemCount == 0 -> "可点文件自动预览，勾选后可批量处理"
                                    selectedFolderCount == 0 -> "已选 $selectedFileCount 个文件"
                                    selectedFileCount == 0 -> "已选 $selectedFolderCount 个文件夹"
                                    else -> "已选 $selectedFileCount 个文件、$selectedFolderCount 个文件夹"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedButton(
                                enabled = state.canUpload && !state.isLoading,
                                onClick = { onUpload(false) },
                            ) {
                                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("上传文件")
                            }
                            OutlinedButton(enabled = state.canCreateFolder && !state.isLoading,
                                onClick = { onUpload(true) }) { Text("上传文件夹") }
                            OutlinedButton(
                                enabled = state.files.isNotEmpty(),
                                onClick = onSelectAll,
                            ) {
                                Text("全选")
                            }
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
                                enabled = selectedItemCount > 0 && state.canDownloadSelected && !state.isLoading,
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
                                enabled = selectedItemCount > 0 && state.canDownloadSelected && !state.isLoading,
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
                        Text(
                            when {
                                state.canMutateCurrentFolder ->
                                    "默认下载保存到 Downloads/LanFileServer；删除文件夹会同时删除其中内容。"
                                state.currentRootId != null ->
                                    "当前客户端或共享目录为只读；上传、重命名和删除不可用。"
                                else -> "进入共享目录后可上传文件；下载内容保存在 Downloads/LanFileServer。"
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
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                when (task.stage) {
                                    Stage.Queued, Stage.Running -> TextButton(onClick = { queue.control(task.id, DownloadQueue.PAUSE) }) {
                                        Text("暂停")
                                    }
                                    Stage.Paused, Stage.Failed -> TextButton(onClick = { queue.control(task.id, DownloadQueue.RESUME) }) {
                                        Text(if (task.zip) "重新下载" else if (task.stage == Stage.Failed) "重试" else "继续")
                                    }
                                    Stage.Done -> if (!task.upload) TextButton(onClick = {
                                        openDownloadedFile(context, task.localPath, task.output)
                                    }) { Text("打开") }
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
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "排序",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedButton(onClick = onToggleDirection) {
                    Text(if (state.sortDirection == SortDirection.Asc) "升序" else "降序")
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FileSortKey.entries.forEach { key ->
                    FilterChip(
                        selected = state.sortKey == key,
                        onClick = { onSortKey(key) },
                        label = { Text(key.label()) },
                    )
                }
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
                        text = { Text("下载") },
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
            Text(
                if (thumbnail?.kind == PreviewKind.Video) "▶" else "♫",
                modifier = Modifier.align(Alignment.BottomEnd)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(topStart = 5.dp))
                    .padding(horizontal = 4.dp),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
            )
            return@Box
        }
        if (thumbnail?.kind == PreviewKind.Image && thumbnail.imageBase64.isNotBlank()) {
            val imageBitmap = remember(thumbnail.imageBase64) {
                val bytes = Base64.decode(thumbnail.imageBase64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }
            if (imageBitmap != null) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = item.name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
                return@Box
            }
        }

        Text(
            when {
                item.isFolder -> "DIR"
                thumbnail?.kind == PreviewKind.Text -> "TXT"
                thumbnail?.kind == PreviewKind.Audio || thumbnail?.kind == PreviewKind.Video ->
                    item.name.substringAfterLast('.').take(5).uppercase()
                canPreview -> "VIEW"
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
    allowDownload: Boolean,
    preview: PreviewContent,
    onDownload: () -> Unit,
    onOpenSystem: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Card(shape = RoundedCornerShape(8.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(preview.fileName, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                when (preview.kind) {
                    PreviewKind.Image -> {
                        val imageBitmap = remember(preview.imageBase64) {
                            if (preview.imageBase64.isBlank()) return@remember null
                            val bytes = Base64.decode(preview.imageBase64, Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                        }
                        if (preview.imageBase64.isBlank() && preview.streamUrl.isNotBlank()) {
                            Text(formatBytes(preview.size), style = MaterialTheme.typography.bodySmall)
                            Button(enabled = allowDownload, onClick = onOpenSystem) { Text("系统预览原图") }
                        } else if (imageBitmap == null) {
                            Text("图片预览失败")
                        } else {
                            Image(
                                bitmap = imageBitmap,
                                contentDescription = preview.fileName,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .size(width = 320.dp, height = 420.dp),
                            )
                        }
                    }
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
                    PreviewKind.Video,
                    PreviewKind.Audio -> {
                        StreamPlayer(
                            preview = preview,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .size(width = 320.dp, height = if (preview.kind == PreviewKind.Audio) 224.dp else 320.dp),
                        )
                    }
                    PreviewKind.Pdf,
                    PreviewKind.Office -> {
                        Text(
                            if (preview.kind == PreviewKind.Pdf) {
                                "PDF 可使用系统预览打开。"
                            } else {
                                "Office 文件使用系统应用打开本地副本。"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            formatBytes(preview.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(enabled = allowDownload, onClick = onOpenSystem) {
                            Text("系统预览")
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (preview.kind == PreviewKind.Video || preview.kind == PreviewKind.Audio) {
                        TextButton(enabled = allowDownload, onClick = onDownload) { Text("加入下载队列") }
                    }
                    OutlinedButton(onClick = onDismiss) { Text("关闭") }
                }
            }
        }
    }
}

@Composable
private fun CaptionTiming(offset: Int, limit: Int, onApply: (Int) -> Unit) {
    fun label(ms: Int): String = when {
        ms == 0 -> "同步"
        ms < 0 -> "提前 ${-ms / 1000.0} 秒"
        else -> "延后 ${ms / 1000.0} 秒"
    }
    var editing by remember { mutableStateOf(false) }
    var draft by remember(offset) { androidx.compose.runtime.mutableIntStateOf(offset) }
    TextButton(onClick = { draft = offset; editing = true }) {
        Text(label(offset), maxLines = 1)
    }
    if (editing) {
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("字幕时间") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label(draft), style = MaterialTheme.typography.titleLarge)
                    Slider(value = draft.toFloat(), valueRange = -limit.toFloat()..limit.toFloat(),
                        onValueChange = { draft = Math.round(it / 100f) * 100 })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(enabled = draft > -limit, onClick = { draft -= 100 }) { Text("提前 0.1 秒") }
                        TextButton(onClick = { draft = 0 }) { Text("归零") }
                        TextButton(enabled = draft < limit, onClick = { draft += 100 }) { Text("延后 0.1 秒") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { editing = false; onApply(draft) }) { Text("应用") } },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } },
        )
    }
}

private class PlaybackBookmark {
    var position = 0L
    var playing = true
    var speed = 1f
}

@Composable
private fun TrackMenu(
    modifier: Modifier, default: String, choices: List<MediaTrack>, selected: String, onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(onClick = { open = true }) {
            Text(choices.firstOrNull { it.id == selected }?.label ?: default,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            (listOf(MediaTrack("", default)) + choices).forEach { track ->
                DropdownMenuItem(text = {
                    Text(track.label, color = if (selected == track.id) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }, onClick = { open = false; onSelect(track.id) })
            }
        }
    }
}

@Composable
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun StreamPlayer(
    preview: PreviewContent,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var attempt by remember(preview) { androidx.compose.runtime.mutableIntStateOf(0) }
    var choice by remember(preview) { mutableStateOf("自动") }
    var height by remember(preview) { androidx.compose.runtime.mutableIntStateOf(0) }
    val bookmark = remember(preview) { PlaybackBookmark() }
    var tracks by remember(preview) { mutableStateOf<MediaTracks?>(null) }
    var audio by remember(preview) { mutableStateOf("") }
    var subtitle by remember(preview) { mutableStateOf("") }
    var offset by remember(preview, subtitle) { androidx.compose.runtime.mutableIntStateOf(0) }
    DisposableEffect(preview) {
        val probe = CompatibleSession(preview, 0, false)
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate)
        val job = scope.launch {
            try {
                tracks = withContext(Dispatchers.IO) { probe.tracks() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // 旧版服务没有轨道接口，仍可直放和自动回退。
            }
        }
        onDispose { job.cancel(); probe.close() }
    }
    var fallback by remember(preview, choice, height, attempt, audio, subtitle) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val compatibility = fallback || choice == "兼容" || height > 0 ||
        (choice != "原片" && (audio.isNotEmpty() || subtitle.isNotEmpty()))
    val session = remember(preview, choice, height, fallback, attempt, audio, subtitle, offset) {
        if (compatibility) CompatibleSession(preview, height, choice == "兼容" || height > 0,
            audio.toIntOrNull(), subtitle, tracks?.revision.orEmpty(), offset) else null
    }
    var playlist by remember(session) { mutableStateOf<String?>(null) }
    var openingError by remember(session) { mutableStateOf<String?>(null) }
    DisposableEffect(session) { onDispose { session?.close() } }
    LaunchedEffect(session) {
        if (session != null) {
            try {
                playlist = withContext(Dispatchers.IO) { session.open() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                openingError = if (e is MediaStartException) {
                    e.message
                } else "无法建立兼容播放会话"
            }
        }
    }
    val result = remember(preview, session, playlist, attempt) {
        runCatching { if (compatibility && playlist == null) null else createStreamPlayer(context, preview, playlist) }
    }
    val player = result.getOrNull()
    var failure by remember(result, attempt) { mutableStateOf(result.exceptionOrNull()?.let { playbackMessage(it) }) }
    var waiting by remember(player) { mutableStateOf(true) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (choice == "自动" && !compatibility && error.errorCode in 3000..4999) {
                    fallback = true
                } else failure = playbackMessage(error)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                waiting = playbackState == Player.STATE_BUFFERING
            }
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                if (listOf(androidx.media3.common.C.TRACK_TYPE_VIDEO, androidx.media3.common.C.TRACK_TYPE_AUDIO)
                        .any { tracks.containsType(it) && !tracks.isTypeSelected(it) }) {
                    if (choice == "自动" && !compatibility) fallback = true
                    else failure = "设备不支持此编码，请切换兼容播放或下载原文件"
                    player?.stop()
                }
            }
        }
        player?.apply {
            addListener(listener)
            if (bookmark.position > 0) seekTo(bookmark.position)
            setPlaybackSpeed(bookmark.speed)
            playWhenReady = bookmark.playing
            prepare()
        }
        onDispose {
            if (player != null && player.playbackState != Player.STATE_IDLE) {
                bookmark.position = player.currentPosition.coerceAtLeast(0)
                bookmark.playing = player.playWhenReady
                bookmark.speed = player.playbackParameters.speed
            }
            player?.removeListener(listener)
            player?.release()
        }
    }
    LaunchedEffect(player, waiting, failure) {
        if (player != null && waiting && failure == null) {
            kotlinx.coroutines.delay(if (compatibility) 60000L else 20000L)
            if (player.playbackState == Player.STATE_BUFFERING) {
                failure = "缓冲超时，请检查局域网连接"
                player.stop()
            }
        }
    }
    Column(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            listOf("自动", "原片", "兼容").forEach { option ->
                FilterChip(selected = choice == option, onClick = {
                    choice = option
                    height = 0
                    attempt++
                }, label = { Text(option) })
            }
            if (preview.kind == PreviewKind.Video && choice != "原片") {
                Box {
                    TextButton(onClick = { menu = true }) { Text(if (height == 0) "画质" else "${height}p") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        listOf(0, 1080, 720, 480).forEach { h ->
                            DropdownMenuItem(text = { Text(if (h == 0) "自动画质" else "${h}p") }, onClick = {
                                menu = false
                                height = h
                            })
                        }
                    }
                }
            }
        }
        tracks?.takeIf { choice != "原片" && (it.audio.size > 1 || it.subtitles.isNotEmpty()) }?.let { list ->
            Row(Modifier.fillMaxWidth()) {
                if (list.audio.size > 1) {
                    TrackMenu(Modifier.weight(1f), "默认音轨", list.audio, audio) { audio = it }
                }
                if (list.subtitles.isNotEmpty()) {
                    TrackMenu(Modifier.weight(1f), "关闭字幕", list.subtitles, subtitle) { subtitle = it }
                    if (subtitle.isNotEmpty() && list.subtitleOffsetLimitMs >= 100) {
                        CaptionTiming(offset, list.subtitleOffsetLimitMs) { offset = it }
                    }
                }
            }
        }
        if (playlist != null) {
            Text(when (session?.mode) {
                "audio" -> "音轨转换"
                "remux" -> "无损转封装"
                else -> "视频转码"
            }, style = MaterialTheme.typography.labelSmall)
        }
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
        val message = openingError ?: failure
        if (message != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(message, style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { attempt++ }) { Text("重试") }
            }
        } else if (player != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = {
                    PlayerView(it).apply {
                        if (preview.kind == PreviewKind.Audio) controllerShowTimeoutMs = 0
                    }
                },
                update = { it.player = player },
            )
            if (waiting) CircularProgressIndicator()
        } else {
            CircularProgressIndicator()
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

    Dialog(onDismissRequest = onDismiss) {
        Card(shape = RoundedCornerShape(8.dp)) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("扫描配对码或取件码", style = MaterialTheme.typography.titleMedium)
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .size(width = 320.dp, height = 420.dp),
                    factory = { viewContext ->
                        PreviewView(viewContext).also { previewView ->
                            val cameraProviderFuture = ProcessCameraProvider.getInstance(viewContext)
                            cameraProviderFuture.addListener(
                                {
                                    runCatching {
                                        val cameraProvider = cameraProviderFuture.get()
                                        val preview = Preview.Builder().build().also {
                                            it.setSurfaceProvider(previewView.surfaceProvider)
                                        }
                                        val analyzer = ImageAnalysis.Builder()
                                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                            .build()

                                        analyzer.setAnalyzer(executor) { imageProxy ->
                                            if (found.get()) {
                                                imageProxy.close()
                                                return@setAnalyzer
                                            }

                                            val text = decodeQrCode(imageProxy)
                                            imageProxy.close()
                                            if (text != null && found.compareAndSet(false, true)) {
                                                previewView.post { onCode(text) }
                                            }
                                        }

                                        cameraProvider.unbindAll()
                                        cameraProvider.bindToLifecycle(
                                            lifecycleOwner,
                                            CameraSelector.DEFAULT_BACK_CAMERA,
                                            preview,
                                            analyzer,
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
                Text(
                    "请让二维码完整进入画面，保持清晰即可自动识别。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
    val intent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
    runCatching {
        context.startActivity(intent)
    }.onFailure {
        Toast.makeText(context, "请在文件管理器中打开 Downloads/LanFileServer", Toast.LENGTH_LONG).show()
    }
}

private fun savePreviewTempFile(
    context: Context,
    fileName: String,
    bytes: ByteArray,
): DownloadedFile {
    val directory = File(context.cacheDir, "preview").apply { mkdirs() }
    val target = File(directory, fileName.toSafeFileName())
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
