package com.jetbrains.kmpapp.screens

import android.Manifest
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.widget.Toast
import android.widget.MediaController
import android.widget.VideoView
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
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
import com.jetbrains.kmpapp.data.DownloadHistoryItem
import com.jetbrains.kmpapp.data.DownloadTask
import com.jetbrains.kmpapp.data.DownloadTaskKind
import com.jetbrains.kmpapp.data.DownloadTaskStatus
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
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanFileClientScreen() {
    val viewModel: LanFileClientViewModel = koinViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var showScanner by remember { mutableStateOf(false) }
    var pendingSaveAsItem by remember { mutableStateOf<FileItem?>(null) }
    var notifiedDownloadIds by remember { mutableStateOf(emptySet<String>()) }
    val saveAsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val item = pendingSaveAsItem
        pendingSaveAsItem = null
        if (uri == null || item == null) {
            return@rememberLauncherForActivityResult
        }

        viewModel.saveFileAs(item) { fileName, bytes ->
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: error("无法写入选择的位置")
                DownloadedFile(
                    fileName = fileName,
                    localPath = uri.toString(),
                    size = bytes.size.toLong(),
                    contentUri = uri.toString(),
                )
            }
        }
    }
    val saveZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) {
            return@rememberLauncherForActivityResult
        }
        viewModel.saveSelectedZipAs { fileName, bytes ->
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: error("无法写入选择的位置")
                DownloadedFile(
                    fileName = fileName,
                    localPath = uri.toString(),
                    size = bytes.size.toLong(),
                    contentUri = uri.toString(),
                )
            }
        }
    }
    val saveFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri == null) {
            return@rememberLauncherForActivityResult
        }
        viewModel.saveSelectedFilesAs { item, bytes ->
            withContext(Dispatchers.IO) {
                saveDocumentToTree(context, treeUri, item.name, bytes)
            }
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            showScanner = true
        } else {
            viewModel.reportError("需要相机权限才能扫描配对二维码")
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    LaunchedEffect(state.activeDownloadCount) {
        if (
            state.activeDownloadCount > 0 &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(state.downloadQueue) {
        val finishedTasks = state.downloadQueue.filter { task ->
            task.id !in notifiedDownloadIds &&
                (task.status == DownloadTaskStatus.Succeeded || task.status == DownloadTaskStatus.Failed)
        }
        if (finishedTasks.isNotEmpty()) {
            finishedTasks.forEach { task -> showDownloadNotification(context, task) }
            notifiedDownloadIds = notifiedDownloadIds + finishedTasks.map { it.id }
        }
    }

    LanFileTheme(state.themeMode) {
        if (showScanner) {
            QrScannerDialog(
                onCode = { qrText ->
                    showScanner = false
                    viewModel.applyPairingPayload(qrText)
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

        state.preview?.let { preview ->
            PreviewDialog(
                preview = preview,
                onOpenSystem = {
                    val previewItem = FileItem(
                        rootId = preview.rootId,
                        name = preview.fileName,
                        path = preview.path,
                        size = preview.size,
                    )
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
                            onOpenFolder = viewModel::openFolder,
                            onPreview = viewModel::previewFile,
                            onDownload = viewModel::downloadFile,
                            onSaveAs = { item ->
                                pendingSaveAsItem = item
                                saveAsLauncher.launch(item.name)
                            },
                            onToggleSelection = viewModel::toggleFileSelection,
                            onSelectAll = viewModel::selectAllFiles,
                            onClearSelection = viewModel::clearSelection,
                            onDownloadSelected = viewModel::downloadSelectedFiles,
                            onDownloadSelectedZip = viewModel::downloadSelectedZip,
                            onSaveSelectedAs = { saveFolderLauncher.launch(null) },
                            onSaveSelectedZipAs = { saveZipLauncher.launch("LanFileServer-selected.zip") },
                            onSortKey = viewModel::updateSortKey,
                            onToggleSortDirection = viewModel::toggleSortDirection,
                            onBreadcrumb = viewModel::goToBreadcrumb,
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = contentMaxWidth),
                        )
                    }

                    if (state.downloadQueue.isNotEmpty() || state.downloadHistory.isNotEmpty()) {
                        item(key = "downloads") {
                            DownloadPanel(
                                state = state,
                                onRetry = viewModel::retryDownload,
                                onDismissTask = viewModel::dismissDownloadTask,
                                onClearHistory = viewModel::clearDownloadHistory,
                                onOpen = { path, uri -> openDownloadedFile(context, path, uri) },
                                onOpenDownloads = { openDownloadsFolder(context) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .widthIn(max = contentMaxWidth),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LanFileTheme(
    mode: ThemeMode,
    content: @Composable () -> Unit,
) {
    val dark = when (mode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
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
                    label = { Text("配对码") },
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
                    onClick = onScanQr,
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("扫描二维码")
                }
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
                        "当前可能使用 HTTP 明文访问"
                    },
                    body = securityBody(
                        baseUrl = device.preferredAppBaseUrl.ifBlank { device.http?.baseUrl.orEmpty() },
                        fingerprint = device.certificateFingerprint.ifBlank { device.https?.certificateFingerprint.orEmpty() },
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
                    "HTTP 明文访问"
                },
                body = securityBody(server.baseUrl, server.certificateFingerprint),
                warning = !server.baseUrl.startsWith("https://", ignoreCase = true),
            )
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
            "$trimmedBaseUrl\n未收到证书指纹，无法做服务器身份校验。"
        trimmedBaseUrl.startsWith("http://", ignoreCase = true) ->
            "$trimmedBaseUrl\nHTTP 是明文访问，局域网内可能被嗅探；建议修复 HTTPS 端口或证书后重新检测。"
        trimmedBaseUrl.isNotEmpty() ->
            "$trimmedBaseUrl\n未知协议，请确认服务器地址是否正确。"
        else ->
            "尚未收到服务器访问地址。"
    }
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
    onOpenFolder: (FileItem) -> Unit,
    onPreview: (FileItem) -> Unit,
    onDownload: (FileItem) -> Unit,
    onSaveAs: (FileItem) -> Unit,
    onToggleSelection: (FileItem) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onDownloadSelected: () -> Unit,
    onDownloadSelectedZip: () -> Unit,
    onSaveSelectedAs: () -> Unit,
    onSaveSelectedZipAs: () -> Unit,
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
                                enabled = selectedFileCount > 0 && !state.isLoading,
                                onClick = onDownloadSelected,
                            ) {
                                Text("批量下载")
                            }
                            Button(
                                enabled = selectedItemCount > 0 && !state.isLoading,
                                onClick = onDownloadSelectedZip,
                            ) {
                                Text("打包 ZIP")
                            }
                            OutlinedButton(
                                enabled = selectedFileCount > 0 && !state.isLoading,
                                onClick = onSaveSelectedAs,
                            ) {
                                Text("批量另存为")
                            }
                            OutlinedButton(
                                enabled = selectedItemCount > 0 && !state.isLoading,
                                onClick = onSaveSelectedZipAs,
                            ) {
                                Text("另存 ZIP")
                            }
                        }
                        Text(
                            "默认下载保存到 Downloads/LanFileServer；另存为可在系统窗口处理重名。",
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

            state.files.forEach { item ->
                val key = item.fileKey()
                FileRow(
                    item = item,
                    isSelected = state.selectedFileKeys.contains(key),
                    canPreview = state.previewableFileKeys.contains(key),
                    thumbnail = state.thumbnailPreviews[key],
                    onOpenFolder = { onOpenFolder(item) },
                    onPreview = { onPreview(item) },
                    onDownload = { onDownload(item) },
                    onSaveAs = { onSaveAs(item) },
                    onToggleSelection = { onToggleSelection(item) },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            }
        }
    }
}

@Composable
private fun DownloadPanel(
    state: LanClientUiState,
    onRetry: (String) -> Unit,
    onDismissTask: (String) -> Unit,
    onClearHistory: () -> Unit,
    onOpen: (String?, String?) -> Unit,
    onOpenDownloads: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier, shape = RoundedCornerShape(8.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    SectionTitle("下载")
                    Text(
                        if (state.activeDownloadCount > 0) "队列中 ${state.activeDownloadCount} 个任务" else "队列空闲",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onOpenDownloads) {
                    Text("打开位置")
                }
            }

            state.downloadQueue.forEach { task ->
                DownloadTaskRow(
                    task = task,
                    onRetry = { onRetry(task.id) },
                    onDismiss = { onDismissTask(task.id) },
                    onOpen = { onOpen(task.localPath, task.contentUri) },
                )
            }

            if (state.downloadHistory.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("历史", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = onClearHistory) {
                        Text("清空")
                    }
                }
                state.downloadHistory.take(6).forEach { history ->
                    DownloadHistoryRow(
                        history = history,
                        onOpen = { onOpen(history.localPath, history.contentUri) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadTaskRow(
    task: DownloadTask,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    task.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    task.status.label(),
                    style = MaterialTheme.typography.labelSmall,
                    color = task.status.color(),
                )
            }
            Text(
                "${task.kind.label()} · ${task.completedItems}/${task.totalItems} · 第 ${task.attempts.coerceAtLeast(1)} 次",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (task.message.isNotBlank()) {
                Text(
                    task.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (task.status == DownloadTaskStatus.Running || task.status == DownloadTaskStatus.Queued) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    enabled = task.localPath != null || task.contentUri != null,
                    onClick = onOpen,
                ) {
                    Text("打开")
                }
                if (task.canRetry) {
                    TextButton(onClick = onRetry) {
                        Text("重试")
                    }
                }
                TextButton(
                    enabled = task.status != DownloadTaskStatus.Running,
                    onClick = onDismiss,
                ) {
                    Text("移除")
                }
            }
        }
    }
}

@Composable
private fun DownloadHistoryRow(
    history: DownloadHistoryItem,
    onOpen: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                history.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${history.summary} · ${formatBytes(history.size)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(
            enabled = history.localPath != null || history.contentUri != null,
            onClick = onOpen,
        ) {
            Text("打开")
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
    onOpenFolder: () -> Unit,
    onPreview: () -> Unit,
    onDownload: () -> Unit,
    onSaveAs: () -> Unit,
    onToggleSelection: () -> Unit,
) {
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
            canPreview = canPreview,
        )

        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    item.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (item.isFolder) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (canPreview) {
                    Text(
                        "可预览",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }
            Text(
                if (item.isFolder) item.path else "${formatBytes(item.size)} · ${item.path}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
        if (item.isFolder) {
            Icon(Icons.Filled.Add, contentDescription = null)
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.End,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.widthIn(max = 190.dp),
            ) {
                TextButton(enabled = canPreview, onClick = onPreview) {
                    Text("预览")
                }
                TextButton(onClick = onDownload) {
                    Text("下载")
                }
                TextButton(onClick = onSaveAs) {
                    Text("另存为")
                }
            }
        }
    }
}

@Composable
private fun FileThumb(
    item: FileItem,
    thumbnail: PreviewContent?,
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

private fun DownloadTaskKind.label(): String {
    return when (this) {
        DownloadTaskKind.Files -> "文件下载"
        DownloadTaskKind.Zip -> "ZIP 打包"
    }
}

private fun DownloadTaskStatus.label(): String {
    return when (this) {
        DownloadTaskStatus.Queued -> "等待"
        DownloadTaskStatus.Running -> "进行中"
        DownloadTaskStatus.Succeeded -> "完成"
        DownloadTaskStatus.Failed -> "失败"
    }
}

@Composable
private fun DownloadTaskStatus.color(): Color {
    return when (this) {
        DownloadTaskStatus.Succeeded -> MaterialTheme.colorScheme.primary
        DownloadTaskStatus.Failed -> MaterialTheme.colorScheme.error
        DownloadTaskStatus.Running -> MaterialTheme.colorScheme.secondary
        DownloadTaskStatus.Queued -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

@Composable
private fun PreviewDialog(
    preview: PreviewContent,
    onOpenSystem: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    Dialog(onDismissRequest = onDismiss) {
        Card(shape = RoundedCornerShape(8.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(preview.fileName, style = MaterialTheme.typography.titleMedium)
                when (preview.kind) {
                    PreviewKind.Image -> {
                        val imageBitmap = remember(preview.imageBase64) {
                            val bytes = Base64.decode(preview.imageBase64, Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                        }
                        if (imageBitmap == null) {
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
                                .size(width = 320.dp, height = if (preview.kind == PreviewKind.Audio) 96.dp else 320.dp),
                        )
                    }
                    PreviewKind.Pdf,
                    PreviewKind.Office -> {
                        Text(
                            if (preview.kind == PreviewKind.Pdf) {
                                "PDF 可使用系统预览打开。"
                            } else {
                                "Office 文件可调用系统应用预览或编辑。"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            formatBytes(preview.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(onClick = onOpenSystem) {
                            Text("系统预览")
                        }
                    }
                }
                if (preview.streamUrl.isNotBlank() && (preview.kind == PreviewKind.Video || preview.kind == PreviewKind.Audio)) {
                    TextButton(onClick = {
                        val intent = Intent(Intent.ACTION_VIEW)
                            .setData(Uri.parse(preview.streamUrl))
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        runCatching { context.startActivity(Intent.createChooser(intent, "打开流媒体")) }
                            .onFailure {
                                Toast.makeText(context, "没有可打开该媒体的应用", Toast.LENGTH_SHORT).show()
                            }
                    }) {
                        Text("用其它应用打开")
                    }
                }
                OutlinedButton(onClick = onDismiss) {
                    Text("关闭")
                }
            }
        }
    }
}

@Composable
private fun StreamPlayer(
    preview: PreviewContent,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            VideoView(viewContext).apply {
                val controller = MediaController(viewContext)
                controller.setAnchorView(this)
                setMediaController(controller)
                val headers = if (preview.bearerToken.isBlank()) {
                    emptyMap()
                } else {
                    mapOf("Authorization" to "Bearer ${preview.bearerToken}")
                }
                setVideoURI(Uri.parse(preview.streamUrl), headers)
                setOnPreparedListener { mediaPlayer ->
                    if (preview.kind == PreviewKind.Audio) {
                        mediaPlayer.setVolume(1f, 1f)
                    }
                    start()
                }
            }
        },
        update = { view ->
            if (!view.isPlaying) {
                runCatching { view.start() }
            }
        },
    )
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
                Text("扫描配对二维码", style = MaterialTheme.typography.titleMedium)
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
        !uriString.isNullOrBlank() && uriString.startsWith("content:") -> Uri.parse(uriString)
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

private fun showDownloadNotification(context: Context, task: DownloadTask) {
    if (
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
        return
    }

    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val channel = NotificationChannel(
            DownloadNotificationChannelId,
            "LanFileServer 下载",
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        manager.createNotificationChannel(channel)
    }

    val success = task.status == DownloadTaskStatus.Succeeded
    val notification = NotificationCompat.Builder(context, DownloadNotificationChannelId)
        .setSmallIcon(if (success) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
        .setContentTitle(if (success) "下载完成" else "下载失败")
        .setContentText(task.message.ifBlank { task.title })
        .setAutoCancel(true)
        .build()
    manager.notify(task.id.hashCode(), notification)
}

private fun saveDocumentToTree(
    context: Context,
    treeUri: Uri,
    fileName: String,
    bytes: ByteArray,
): DownloadedFile {
    val resolver = context.contentResolver
    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    runCatching { resolver.takePersistableUriPermission(treeUri, flags) }

    val parentDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
    val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocumentId)
    val safeName = fileName.toSafeFileName()
    val mimeType = URLConnection.guessContentTypeFromName(safeName) ?: "application/octet-stream"
    val targetUri = DocumentsContract.createDocument(resolver, parentUri, mimeType, safeName)
        ?: error("无法创建 $safeName")
    resolver.openOutputStream(targetUri)?.use { it.write(bytes) }
        ?: error("无法写入 $safeName")
    return DownloadedFile(
        fileName = safeName,
        localPath = targetUri.toString(),
        size = bytes.size.toLong(),
        contentUri = targetUri.toString(),
    )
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

private const val DownloadNotificationChannelId = "lan_file_server_downloads"
