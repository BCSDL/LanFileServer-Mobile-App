import Foundation
import SwiftUI
import UIKit
import AVFoundation
import AVKit
import KMPObservableViewModelSwiftUI
import Shared

struct ListView: View {
    @StateViewModel
    var viewModel = LanFileClientViewModel(
        repository: KoinDependencies().lanClientRepository
    )
    @State private var showingScanner = false

    var body: some View {
        let state = viewModel.state

        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    StatusPanel(state: state, onClear: viewModel.clearMessage)
                    ThemePanel(
                        state: state,
                        onThemeChange: { viewModel.updateThemeMode(mode: $0) }
                    )
                    PairingPanel(
                        state: state,
                        onHostChange: { viewModel.updateManualHost(value: $0) },
                        onPortChange: { viewModel.updateManualPort(value: $0) },
                        onPairCodeChange: { viewModel.updatePairCode(value: $0) },
                        onClientNameChange: { viewModel.updateClientName(value: $0) },
                        onScanQr: { showingScanner = true },
                        onCheckServer: viewModel.checkServer,
                        onRequestPairing: viewModel.requestPairing,
                        onRefreshPairing: viewModel.refreshPairingStatus
                    )

                    if !state.servers.isEmpty {
                        ServerPanel(
                            state: state,
                            onSelect: { viewModel.selectServer(serverId: $0) },
                            onRemove: { viewModel.removeServer(serverId: $0) }
                        )
                    }

                    BrowserPanel(
                        state: state,
                        onBack: viewModel.goBack,
                        onOpenFolder: { viewModel.openFolder(item: $0) },
                        onPreview: { viewModel.previewFile(item: $0) },
                        onDownload: { viewModel.downloadFile(item: $0) },
                        onToggleSelection: { viewModel.toggleFileSelection(item: $0) },
                        onSelectAll: viewModel.selectAllFiles,
                        onClearSelection: viewModel.clearSelection,
                        onDownloadSelected: viewModel.downloadSelectedFiles,
                        onDownloadZip: viewModel.downloadSelectedZip,
                        onSortName: viewModel.sortByName,
                        onSortModified: viewModel.sortByModified,
                        onSortSize: viewModel.sortBySize,
                        onSortType: viewModel.sortByType,
                        onToggleSortDirection: viewModel.toggleSortDirection,
                        onBreadcrumb: { viewModel.goToBreadcrumb(index: Int32($0)) }
                    )

                    if !state.downloadQueue.isEmpty || !state.downloadHistory.isEmpty {
                        DownloadPanel(
                            state: state,
                            onRetry: { viewModel.retryDownload(taskId: $0) },
                            onDismiss: { viewModel.dismissDownloadTask(taskId: $0) },
                            onClearHistory: viewModel.clearDownloadHistory
                        )
                    }
                }
                .padding()
            }
            .navigationTitle("LanFileServer")
            .sheet(isPresented: $showingScanner) {
                QRScannerView(
                    onCode: { text in
                        viewModel.applyPairingPayload(text: text)
                        showingScanner = false
                    },
                    onError: { message in
                        viewModel.reportError(message: message)
                        showingScanner = false
                    }
                )
                .ignoresSafeArea()
            }
            .sheet(
                isPresented: Binding(
                    get: { state.preview != nil },
                    set: { isPresented in
                        if !isPresented {
                            viewModel.closePreview()
                        }
                    }
                )
            ) {
                if let preview = viewModel.state.preview {
                    PreviewSheet(preview: preview, onClose: viewModel.closePreview)
                }
            }
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button(action: viewModel.loadCurrentFolder) {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(state.selectedServerId == nil || state.isLoading)
                }
            }
        }
    }
}

private struct StatusPanel: View {
    let state: LanClientUiState
    let onClear: () -> Void

    var body: some View {
        if let error = state.error, !error.isEmpty {
            MessageCard(text: error, path: nil, isError: true, onClear: onClear)
        } else if !state.message.isEmpty || state.lastDownloadedPath != nil {
            MessageCard(text: state.message, path: state.lastDownloadedPath, isError: false, onClear: onClear)
        }
    }
}

private struct MessageCard: View {
    let text: String
    let path: String?
    let isError: Bool
    let onClear: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if !text.isEmpty {
                Text(text)
                    .font(.subheadline)
            }
            if let path, !path.isEmpty {
                Text(path)
                    .font(.caption)
                    .lineLimit(2)
                    .foregroundStyle(.secondary)
                ShareLink(item: URL(fileURLWithPath: path)) {
                    Label("打开/分享下载文件", systemImage: "square.and.arrow.up")
                }
                .font(.caption)
            }
            Button("清除", action: onClear)
                .font(.caption)
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(isError ? Color.red.opacity(0.14) : Color.teal.opacity(0.14))
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }
}

private struct ThemePanel: View {
    let state: LanClientUiState
    let onThemeChange: (ThemeMode) -> Void

    var body: some View {
        SectionCard(title: "显示模式") {
            Picker("显示模式", selection: themeBinding) {
                Text("自动").tag(ThemeMode.system)
                Text("亮色").tag(ThemeMode.light)
                Text("暗色").tag(ThemeMode.dark)
            }
            .pickerStyle(.segmented)

            Text("文件列表会跟随服务器变化自动刷新。")
                .font(.caption)
                .foregroundStyle(.secondary)
        }
    }

    private var themeBinding: Binding<ThemeMode> {
        Binding(
            get: { state.themeMode },
            set: onThemeChange
        )
    }
}

private struct PairingPanel: View {
    let state: LanClientUiState
    let onHostChange: (String) -> Void
    let onPortChange: (String) -> Void
    let onPairCodeChange: (String) -> Void
    let onClientNameChange: (String) -> Void
    let onScanQr: () -> Void
    let onCheckServer: () -> Void
    let onRequestPairing: () -> Void
    let onRefreshPairing: () -> Void

    var body: some View {
        SectionCard(title: "连接与配对") {
            TextField("服务器地址", text: hostBinding)
                .textInputAutocapitalization(.never)
                .keyboardType(.URL)
                .textFieldStyle(.roundedBorder)

            HStack(spacing: 10) {
                TextField("端口", text: portBinding)
                    .keyboardType(.numberPad)
                    .textFieldStyle(.roundedBorder)
                TextField("配对码", text: pairCodeBinding)
                    .keyboardType(.numberPad)
                    .textFieldStyle(.roundedBorder)
            }

            TextField("客户端名称", text: clientNameBinding)
                .textFieldStyle(.roundedBorder)

            HStack {
                Button(action: onScanQr) {
                    Label("扫描二维码", systemImage: "qrcode.viewfinder")
                }
                .buttonStyle(.bordered)
                .disabled(state.isLoading)

                Button(action: onCheckServer) {
                    Label("检测", systemImage: "checkmark.circle")
                }
                .buttonStyle(.bordered)
                .disabled(state.isLoading)

                Button(action: onRequestPairing) {
                    Label("提交配对", systemImage: "paperplane")
                }
                .buttonStyle(.borderedProminent)
                .disabled(state.isLoading)
            }

            if state.pendingRequestId != nil {
                Button(action: onRefreshPairing) {
                    Label("刷新审批", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.bordered)
                .disabled(state.isLoading)
            }

            if let device = state.discoveredDevice {
                Text("\(device.deviceName) · \(device.deviceId) · \(device.host):\(device.port)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
                SecurityNotice(
                    title: device.preferredAppBaseUrl.lowercased().hasPrefix("https://")
                        ? "HTTPS 身份校验已准备"
                        : "当前可能使用 HTTP 明文访问",
                    body: securityBody(
                        baseUrl: device.preferredAppBaseUrl.isEmpty
                            ? (device.http?.baseUrl ?? "")
                            : device.preferredAppBaseUrl,
                        fingerprint: device.certificateFingerprint.isEmpty
                            ? (device.https?.certificateFingerprint ?? "")
                            : device.certificateFingerprint
                    ),
                    warning: !device.preferredAppBaseUrl.lowercased().hasPrefix("https://")
                )
            }

            if let pendingStatus = state.pendingStatus {
                Text("状态：\(pendingStatus)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    private var hostBinding: Binding<String> {
        Binding(
            get: { state.manualHost },
            set: onHostChange
        )
    }

    private var portBinding: Binding<String> {
        Binding(
            get: { state.manualPort },
            set: onPortChange
        )
    }

    private var pairCodeBinding: Binding<String> {
        Binding(
            get: { state.pairCode },
            set: onPairCodeChange
        )
    }

    private var clientNameBinding: Binding<String> {
        Binding(
            get: { state.clientName },
            set: onClientNameChange
        )
    }
}

private struct ServerPanel: View {
    let state: LanClientUiState
    let onSelect: (String) -> Void
    let onRemove: (String) -> Void

    var body: some View {
        SectionCard(title: "已配对服务器") {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 128), spacing: 8)], alignment: .leading, spacing: 8) {
                ForEach(state.servers, id: \.self) { server in
                    Button(action: { onSelect(server.serverId) }) {
                        Text(server.serverName.isEmpty ? server.host : server.serverName)
                            .lineLimit(1)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .tint(state.selectedServerId == server.serverId ? .teal : .secondary)
                }
            }

            if let server = state.servers.first(where: { $0.serverId == state.selectedServerId }) {
                HStack(alignment: .center) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(server.serverId)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                        Text("\(server.host):\(server.port) · \(server.permission)")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        SecurityNotice(
                            title: server.baseUrl.lowercased().hasPrefix("https://") ? "HTTPS 访问" : "HTTP 明文访问",
                            body: securityBody(baseUrl: server.baseUrl, fingerprint: server.certificateFingerprint),
                            warning: !server.baseUrl.lowercased().hasPrefix("https://")
                        )
                    }
                    Spacer()
                    Button(role: .destructive, action: { onRemove(server.serverId) }) {
                        Image(systemName: "trash")
                    }
                }
            }
        }
    }
}

private struct SecurityNotice: View {
    let title: String
    let body: String
    let warning: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title)
                .font(.caption)
                .fontWeight(.semibold)
            Text(body)
                .font(.caption2)
                .fixedSize(horizontal: false, vertical: true)
        }
        .foregroundStyle(warning ? Color.red : Color.teal)
        .padding(10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background((warning ? Color.red : Color.teal).opacity(0.12))
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }
}

private struct BrowserPanel: View {
    let state: LanClientUiState
    let onBack: () -> Void
    let onOpenFolder: (FileItem) -> Void
    let onPreview: (FileItem) -> Void
    let onDownload: (FileItem) -> Void
    let onToggleSelection: (FileItem) -> Void
    let onSelectAll: () -> Void
    let onClearSelection: () -> Void
    let onDownloadSelected: () -> Void
    let onDownloadZip: () -> Void
    let onSortName: () -> Void
    let onSortModified: () -> Void
    let onSortSize: () -> Void
    let onSortType: () -> Void
    let onToggleSortDirection: () -> Void
    let onBreadcrumb: (Int) -> Void

    var body: some View {
        SectionCard(title: "文件") {
            HStack {
                Button(action: onBack) {
                    Image(systemName: "chevron.left")
                }
                .buttonStyle(.bordered)
                .disabled(state.breadcrumbs.count <= 1 || state.isLoading)

                Text(state.breadcrumbs.map(\.label).joined(separator: " / "))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    ForEach(Array(state.breadcrumbs.enumerated()), id: \.offset) { index, breadcrumb in
                        Button(breadcrumb.label) {
                            onBreadcrumb(index)
                        }
                        .buttonStyle(.bordered)
                        .font(.caption)
                    }
                }
            }

            SortPanel(
                state: state,
                onSortName: onSortName,
                onSortModified: onSortModified,
                onSortSize: onSortSize,
                onSortType: onSortType,
                onToggleSortDirection: onToggleSortDirection
            )

            if state.selectedServerId != nil {
                SelectionPanel(
                    state: state,
                    onSelectAll: onSelectAll,
                    onClearSelection: onClearSelection,
                    onDownloadSelected: onDownloadSelected,
                    onDownloadZip: onDownloadZip
                )
            }

            if state.selectedServerId == nil {
                Text("未选择服务器")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            } else if state.isLoading && state.files.isEmpty {
                HStack {
                    ProgressView()
                    Text("加载中")
                        .font(.subheadline)
                }
            }

            VStack(spacing: 0) {
                ForEach(state.files, id: \.self) { item in
                    FileRow(
                        item: item,
                        isSelected: state.selectedFileKeys.contains(fileKey(item)),
                        thumbnail: state.thumbnailPreviews[fileKey(item)],
                        onOpenFolder: { onOpenFolder(item) },
                        onPreview: { onPreview(item) },
                        onDownload: { onDownload(item) },
                        onToggleSelection: { onToggleSelection(item) }
                    )
                    Divider()
                }
            }
        }
    }
}

private struct SortPanel: View {
    let state: LanClientUiState
    let onSortName: () -> Void
    let onSortModified: () -> Void
    let onSortSize: () -> Void
    let onSortType: () -> Void
    let onToggleSortDirection: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("排序：\(state.sortKeyLabel) · \(state.sortDirectionLabel)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Spacer()
                Button(state.sortDirectionLabel, action: onToggleSortDirection)
                    .buttonStyle(.bordered)
                    .font(.caption)
            }
            HStack(spacing: 6) {
                Button("文件名", action: onSortName)
                Button("时间", action: onSortModified)
                Button("大小", action: onSortSize)
                Button("类型", action: onSortType)
            }
            .buttonStyle(.bordered)
            .font(.caption)
        }
        .padding(10)
        .background(Color(.tertiarySystemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }
}

private struct SelectionPanel: View {
    let state: LanClientUiState
    let onSelectAll: () -> Void
    let onClearSelection: () -> Void
    let onDownloadSelected: () -> Void
    let onDownloadZip: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(selectionText)
                .font(.caption)
                .foregroundStyle(.secondary)

            HStack(spacing: 8) {
                Button("全选", action: onSelectAll)
                    .buttonStyle(.bordered)
                    .disabled(state.files.isEmpty)
                Button("取消选择", action: onClearSelection)
                    .buttonStyle(.bordered)
                    .disabled(state.selectedItems.isEmpty)
                Button("批量下载", action: onDownloadSelected)
                    .buttonStyle(.borderedProminent)
                    .disabled(state.selectedFiles.isEmpty || state.isLoading)
                Button("打包 ZIP", action: onDownloadZip)
                    .buttonStyle(.borderedProminent)
                    .disabled(state.selectedItems.isEmpty || state.isLoading)
            }
            .font(.caption)
        }
        .padding(10)
        .background(Color(.tertiarySystemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }

    private var selectionText: String {
        if state.selectedItems.isEmpty {
            return "勾选文件或文件夹后可批量处理。"
        }
        if state.selectedFolders.isEmpty {
            return "已选 \(state.selectedFiles.count) 个文件"
        }
        if state.selectedFiles.isEmpty {
            return "已选 \(state.selectedFolders.count) 个文件夹"
        }
        return "已选 \(state.selectedFiles.count) 个文件、\(state.selectedFolders.count) 个文件夹"
    }
}

private struct FileRow: View {
    let item: FileItem
    let isSelected: Bool
    let thumbnail: PreviewContent?
    let onOpenFolder: () -> Void
    let onPreview: () -> Void
    let onDownload: () -> Void
    let onToggleSelection: () -> Void

    var body: some View {
        HStack(spacing: 10) {
            Button(action: onToggleSelection) {
                Image(systemName: isSelected ? "checkmark.square.fill" : "square")
            }
            .buttonStyle(.plain)
            .foregroundStyle(isSelected ? .teal : .secondary)

            FileThumb(item: item, thumbnail: thumbnail)

            VStack(alignment: .leading, spacing: 2) {
                Text(item.name)
                    .lineLimit(1)
                Text(item.type == "folder" ? item.path : "\(formatBytes(item.size)) · \(item.path)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }

            Spacer()

            if item.type == "folder" {
                Button(action: onOpenFolder) {
                    Image(systemName: "chevron.right")
                }
            } else {
                HStack(spacing: 6) {
                    Button("预览", action: onPreview)
                        .buttonStyle(.bordered)
                    Button("下载", action: onDownload)
                        .buttonStyle(.borderedProminent)
                }
            }
        }
        .padding(.vertical, 9)
    }
}

private struct FileThumb: View {
    let item: FileItem
    let thumbnail: PreviewContent?

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8)
                .fill(Color(.tertiarySystemBackground))
                .frame(width: 48, height: 48)

            if let image = thumbnailImage {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFill()
                    .frame(width: 48, height: 48)
                    .clipShape(RoundedRectangle(cornerRadius: 8))
            } else {
                Text(label)
                    .font(.caption2)
                    .fontWeight(.semibold)
                    .foregroundStyle(.teal)
            }
        }
        .frame(width: 48, height: 48)
    }

    private var thumbnailImage: UIImage? {
        guard let thumbnail,
              !thumbnail.imageBase64.isEmpty,
              let data = Data(base64Encoded: thumbnail.imageBase64) else {
            return nil
        }
        return UIImage(data: data)
    }

    private var label: String {
        if item.type == "folder" { return "DIR" }
        if thumbnail?.kind.name == "Text" { return "TXT" }
        return "FILE"
    }
}

private struct DownloadPanel: View {
    let state: LanClientUiState
    let onRetry: (String) -> Void
    let onDismiss: (String) -> Void
    let onClearHistory: () -> Void

    var body: some View {
        SectionCard(title: "下载") {
            Text(state.activeDownloadCount > 0 ? "队列中 \(state.activeDownloadCount) 个任务" : "队列空闲")
                .font(.caption)
                .foregroundStyle(.secondary)

            ForEach(state.downloadQueue, id: \.id) { task in
                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        Text(task.title)
                            .font(.subheadline)
                            .fontWeight(.semibold)
                            .lineLimit(1)
                        Spacer()
                        Text(downloadStatusLabel(task.status))
                            .font(.caption)
                            .foregroundStyle(task.status.name == "Failed" ? .red : .secondary)
                    }
                    ProgressView(value: Double(task.completedItems), total: Double(max(task.totalItems, 1)))
                    if !task.message.isEmpty {
                        Text(task.message)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    }
                    HStack {
                        if task.canRetry {
                            Button("重试") { onRetry(task.id) }
                        }
                        Button("移除") { onDismiss(task.id) }
                            .disabled(task.status.name == "Running")
                    }
                    .font(.caption)
                }
                .padding(10)
                .background(Color(.tertiarySystemBackground))
                .clipShape(RoundedRectangle(cornerRadius: 8))
            }

            if !state.downloadHistory.isEmpty {
                HStack {
                    Text("历史")
                        .font(.subheadline)
                        .fontWeight(.semibold)
                    Spacer()
                    Button("清空", action: onClearHistory)
                        .font(.caption)
                }
                ForEach(Array(state.downloadHistory.prefix(6)), id: \.id) { item in
                    VStack(alignment: .leading, spacing: 2) {
                        Text(item.title)
                            .font(.subheadline)
                            .lineLimit(1)
                        Text("\(item.summary) · \(formatBytes(item.size))")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
            }
        }
    }
}

private struct PreviewSheet: View {
    let preview: PreviewContent
    let onClose: () -> Void

    var body: some View {
        NavigationStack {
            Group {
                if !preview.imageBase64.isEmpty,
                   let data = Data(base64Encoded: preview.imageBase64),
                   let image = UIImage(data: data) {
                    ScrollView([.horizontal, .vertical]) {
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFit()
                            .padding()
                    }
                } else if preview.kind.name == "Video" || preview.kind.name == "Audio",
                          let player = streamPlayer(preview) {
                    VideoPlayer(player: player)
                        .frame(minHeight: preview.kind.name == "Audio" ? 120 : 320)
                        .onAppear { player.play() }
                } else if preview.kind.name == "Pdf" || preview.kind.name == "Office" {
                    VStack(alignment: .leading, spacing: 12) {
                        Text(preview.kind.name == "Pdf" ? "PDF 可通过系统预览打开。" : "Office 文件可通过系统应用预览。")
                            .font(.subheadline)
                        Text(formatBytes(preview.size))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        if let url = URL(string: preview.streamUrl) {
                            Link("打开流式地址", destination: url)
                                .font(.caption)
                        }
                    }
                    .padding()
                } else {
                    ScrollView {
                        Text(preview.text)
                            .font(.system(.body, design: .monospaced))
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding()
                    }
                }
            }
            .navigationTitle(preview.fileName)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭", action: onClose)
                }
            }
        }
    }
}

private struct SectionCard<Content: View>: View {
    let title: String
    let content: Content

    init(title: String, @ViewBuilder content: () -> Content) {
        self.title = title
        self.content = content()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(title)
                .font(.headline)
            content
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.secondarySystemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }
}

private func formatBytes(_ size: Int64) -> String {
    if size < 1024 { return "\(size) B" }
    let kb = Double(size) / 1024.0
    if kb < 1024 { return String(format: "%.1f KB", kb) }
    let mb = kb / 1024.0
    if mb < 1024 { return String(format: "%.1f MB", mb) }
    return String(format: "%.1f GB", mb / 1024.0)
}

private func fileKey(_ item: FileItem) -> String {
    [item.rootId, item.path, item.name, item.type].joined(separator: "|")
}

private func securityBody(baseUrl: String, fingerprint: String) -> String {
    let trimmedBaseUrl = baseUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    let fingerprintText = shortFingerprint(fingerprint)
    if trimmedBaseUrl.lowercased().hasPrefix("https://"), !fingerprintText.isEmpty {
        return "\(trimmedBaseUrl)\n证书 SHA-256：\(fingerprintText)"
    }
    if trimmedBaseUrl.lowercased().hasPrefix("https://") {
        return "\(trimmedBaseUrl)\n未收到证书指纹，无法做服务器身份校验。"
    }
    if trimmedBaseUrl.lowercased().hasPrefix("http://") {
        return "\(trimmedBaseUrl)\nHTTP 是明文访问，局域网内可能被嗅探；建议修复 HTTPS 端口或证书后重新检测。"
    }
    if !trimmedBaseUrl.isEmpty {
        return "\(trimmedBaseUrl)\n未知协议，请确认服务器地址是否正确。"
    }
    return "尚未收到服务器访问地址。"
}

private func shortFingerprint(_ fingerprint: String) -> String {
    let compact = fingerprint
        .replacingOccurrences(of: ":", with: "")
        .replacingOccurrences(of: " ", with: "")
        .trimmingCharacters(in: .whitespacesAndNewlines)
        .uppercased()
    guard compact.count >= 16 else { return compact }
    let pairs = stride(from: 0, to: compact.count, by: 2).map { index -> String in
        let start = compact.index(compact.startIndex, offsetBy: index)
        let end = compact.index(start, offsetBy: min(2, compact.distance(from: start, to: compact.endIndex)))
        return String(compact[start..<end])
    }
    let formatted = pairs.joined(separator: ":")
    return "\(String(formatted.prefix(23)))...\(String(formatted.suffix(23)))"
}

private func streamPlayer(_ preview: PreviewContent) -> AVPlayer? {
    guard let url = URL(string: preview.streamUrl) else { return nil }
    if preview.bearerToken.isEmpty {
        return AVPlayer(url: url)
    }
    let asset = AVURLAsset(
        url: url,
        options: ["AVURLAssetHTTPHeaderFieldsKey": ["Authorization": "Bearer \(preview.bearerToken)"]]
    )
    return AVPlayer(playerItem: AVPlayerItem(asset: asset))
}

private func downloadStatusLabel(_ status: DownloadTaskStatus) -> String {
    switch status.name {
    case "Queued": return "等待"
    case "Running": return "进行中"
    case "Succeeded": return "完成"
    case "Failed": return "失败"
    default: return status.name
    }
}

private struct QRScannerView: UIViewControllerRepresentable {
    let onCode: (String) -> Void
    let onError: (String) -> Void

    func makeUIViewController(context: Context) -> QRScannerViewController {
        let controller = QRScannerViewController()
        controller.onCode = onCode
        controller.onError = onError
        return controller
    }

    func updateUIViewController(_ uiViewController: QRScannerViewController, context: Context) {
    }
}

private final class QRScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onCode: ((String) -> Void)?
    var onError: ((String) -> Void)?

    private let session = AVCaptureSession()
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var didReturnCode = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        startScanning()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
    }

    private func startScanning() {
        guard let device = AVCaptureDevice.default(for: .video) else {
            onError?("未找到摄像头")
            return
        }

        do {
            let input = try AVCaptureDeviceInput(device: device)
            if session.canAddInput(input) {
                session.addInput(input)
            }

            let output = AVCaptureMetadataOutput()
            if session.canAddOutput(output) {
                session.addOutput(output)
                output.setMetadataObjectsDelegate(self, queue: DispatchQueue.main)
                output.metadataObjectTypes = [.qr]
            }

            let layer = AVCaptureVideoPreviewLayer(session: session)
            layer.videoGravity = .resizeAspectFill
            view.layer.addSublayer(layer)
            previewLayer = layer

            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                self?.session.startRunning()
            }
        } catch {
            onError?("无法启动扫码：\(error.localizedDescription)")
        }
    }

    func metadataOutput(
        _ output: AVCaptureMetadataOutput,
        didOutput metadataObjects: [AVMetadataObject],
        from connection: AVCaptureConnection
    ) {
        guard !didReturnCode,
              let metadata = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
              let value = metadata.stringValue else {
            return
        }

        didReturnCode = true
        session.stopRunning()
        onCode?(value)
    }
}
