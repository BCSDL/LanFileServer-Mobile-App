import Foundation
import SwiftUI
import Combine
import UIKit
import AVFoundation
import ImageIO
import OSLog
import AVKit
import QuickLook
import PDFKit
import UniformTypeIdentifiers
import KMPObservableViewModelSwiftUI
import Shared

private struct ScreenProtection: ViewModifier {
    let enabled: Bool
    let viewer: String
    @Environment(\.scenePhase) private var phase
    @State private var captured = UIScreen.main.isCaptured

    func body(content: Content) -> some View {
        let covered = enabled && (captured || phase != .active)
        content
            .opacity(covered ? 0 : 1)
            .allowsHitTesting(!covered)
            .overlay {
                if covered {
                    Color(uiColor: .systemBackground).ignoresSafeArea()
                        .overlay(Label("已隐藏受保护内容", systemImage: "lock.fill"))
                } else if enabled {
                    TimelineView(.periodic(from: .now, by: 10)) { context in
                        Text(viewer + " · " + context.date.formatted())
                            .font(.caption).padding(5).foregroundStyle(.white)
                            .background(Color.black.opacity(0.45))
                    }.allowsHitTesting(false)
                }
            }
            .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
                captured = UIScreen.main.isCaptured
            }
    }
}

struct ListView: View {
    @StateViewModel
    var viewModel = LanFileClientViewModel(
        repository: KoinDependencies().lanClientRepository
    )
    @AppStorage("download.bookmark") private var bookmark = Data()
    @AppStorage("download.location") private var folderName = ""
    @State private var choosingDirectory = false
    @State private var scopedDirectory: URL?

    private func startDownload(_ action: () -> Void) {
        do {
            if scopedDirectory == nil && !bookmark.isEmpty {
                var stale = false
                let url = try URL(resolvingBookmarkData: bookmark, options: [.withoutUI],
                                  relativeTo: nil, bookmarkDataIsStale: &stale)
                guard !stale, url.startAccessingSecurityScopedResource() else {
                    throw mobileError("目录授权失效")
                }
                scopedDirectory = url
            }
            viewModel.setDestination(path: scopedDirectory?.path)
            action()
        } catch {
            viewModel.reportError(message: "下载目录不可用，请重新选择")
        }
    }

    private func didRemoveCopy(_ path: String, _ revision: String) {
        viewModel.localCopyRemoved(path: path, revision: revision)
    }

    private func releaseDirectory() {
        scopedDirectory?.stopAccessingSecurityScopedResource()
        scopedDirectory = nil
    }

    private var locationPanel: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("下载位置").font(.headline)
            Text(bookmark.isEmpty ? defaultDownloadLocation : folderName)
                .font(.footnote).foregroundStyle(.secondary)
            HStack {
                Button("选择目录") { choosingDirectory = true }
                if !bookmark.isEmpty {
                    Button("恢复默认") {
                        releaseDirectory()
                        bookmark = Data()
                        folderName = ""
                    }
                }
            }.buttonStyle(.bordered)
        }
        .disabled(viewModel.state.activeDownloadCount > 0)
        .fileImporter(isPresented: $choosingDirectory, allowedContentTypes: [.folder]) { result in
            do {
                let url = try result.get()
                guard url.startAccessingSecurityScopedResource() else { throw mobileError("未获目录权限") }
                defer { url.stopAccessingSecurityScopedResource() }
                let data = try url.bookmarkData(options: .minimalBookmark, includingResourceValuesForKeys: nil, relativeTo: nil)
                releaseDirectory()
                bookmark = data
                folderName = url.lastPathComponent
            } catch {
                viewModel.reportError(message: "无法保留目录授权，请重新选择")
            }
        }
    }

    @State private var showingScanner = false
    @State private var scannedCode: String?
    @State private var showingFileImporter = false
    @State private var uploadOrigin: LanClientUiState?
    @State private var pendingDeleteItems: [FileItem] = []
    @State private var pendingRenameItem: FileItem?
    @State private var renameText = ""
    @State private var exportBatch: ExportBatch?
    @State private var exportTempDirectory: URL?
    @State private var isPreparingExport = false
    @StateObject private var covers = RowCovers()
    @State private var returnToTop = 0

    var body: some View {
        let state = viewModel.state

        NavigationStack {
            FileWorkspace(state: state, returnToTop: returnToTop) {
                VStack(alignment: .leading, spacing: 14) {
                    StatusPanel(state: state, onClear: viewModel.clearMessage, onRemoved: didRemoveCopy)
                    ThemePanel(
                        state: state,
                        onThemeChange: { viewModel.updateThemeMode(mode: $0) }
                    )
                    VersionPanel(state: state, viewModel: viewModel)
                    locationPanel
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
                }
                .padding()
            } files: {
                VStack(alignment: .leading, spacing: 14) {
                    if state.retryUploadCount > 0 {
                        Button("重试失败的上传（\(state.retryUploadCount)）", action: viewModel.retryUploads)
                            .disabled(state.isLoading)
                    }
                    BrowserPanel(
                        state: state,
                        loadThumbnail: { item in try? await viewModel.rowThumbnail(item: item) },
                        onPage: { viewModel.goToPage(page: $0) },
                        onPageSize: { viewModel.updatePageSize(size: $0) },
                        onOpenFolder: { viewModel.openFolder(item: $0) },
                        onPreview: { viewModel.previewFile(item: $0) },
                        onDownload: { item in startDownload { viewModel.downloadFile(item: item) } },
                        onToggleSelection: { viewModel.toggleFileSelection(item: $0) },
                        onSelectAll: viewModel.selectAllFiles,
                        onClearSelection: viewModel.clearSelection,
                        onDownloadSelected: { startDownload { viewModel.downloadSelectedFiles() } },
                        onDownloadZip: { startDownload { viewModel.downloadSelectedZip() } },
                        onSaveSelectedAs: {
                            guard let server = state.selectedServer else { return }
                            prepareBatchExport(files: state.selectedFiles, server: server)
                        },
                        onUpload: { uploadOrigin = state; showingFileImporter = true },
                        onDeleteSelected: { pendingDeleteItems = state.selectedItems },
                        onRename: { item in
                            pendingRenameItem = item
                            renameText = item.editableName
                        },
                        onDelete: { pendingDeleteItems = [$0] },
                        isPreparingExport: isPreparingExport,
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
                            onRetry: { id in startDownload { viewModel.retryDownload(taskId: id) } },
                            onDismiss: { viewModel.dismissDownloadTask(taskId: $0) },
                            onClearHistory: viewModel.clearDownloadHistory,
                            onRemoved: didRemoveCopy
                        )
                    }
                }
                .padding()
            }
            .environmentObject(covers)
            .onChange(of: state.selectedServer) { _ in
                covers.reset()
                pendingDeleteItems = []
                pendingRenameItem = nil
            }
            .onChange(of: state.breadcrumbs) { _ in
                covers.reset()
                pendingDeleteItems = []
                pendingRenameItem = nil
            }
            .onChange(of: state.files) { files in covers.retainVisible(files) }
            .navigationTitle("LanFileServer")
            .navigationBarTitleDisplayMode(.inline)
            .onChange(of: state.activeDownloadCount) { count in
                if count == 0 { releaseDirectory() }
            }
            .sheet(isPresented: $showingScanner, onDismiss: {
                guard let text = scannedCode else { return }
                scannedCode = nil
                viewModel.applyPairingPayload(text: text)
            }) {
                QRScannerView(
                    onCode: { text in
                        scannedCode = text
                        showingScanner = false
                    },
                    onError: { message in
                        viewModel.reportError(message: message)
                        showingScanner = false
                    }
                )
                .ignoresSafeArea()
            }
            .fullScreenCover(
                isPresented: Binding(
                    get: { state.preview != nil && state.preview?.kind.name != "Video" },
                    set: { isPresented in
                        if !isPresented {
                            viewModel.closePreview()
                        }
                    }
                )
            ) {
                if let preview = viewModel.state.preview {
                    previewContent(preview, state: state)
                }
            }
            .fileImporter(
                isPresented: $showingFileImporter,
                allowedContentTypes: [.data],
                allowsMultipleSelection: true
            ) { result in
                do {
                    defer { uploadOrigin = nil }
                    let urls = try result.get()
                    guard let origin = uploadOrigin, origin.selectedServer == viewModel.state.selectedServer,
                          origin.breadcrumbs == viewModel.state.breadcrumbs, !viewModel.state.isLoading else {
                        viewModel.reportError(message: "上传目录已变化或正在刷新，请重新选择")
                        return
                    }
                    let uploadDirectory = FileManager.default.temporaryDirectory
                        .appendingPathComponent("LanFileServerUploads", isDirectory: true)
                    try? FileManager.default.removeItem(at: uploadDirectory)
                    var files: [UploadFile] = []
                    do {
                        for url in urls {
                            files.append(try loadUploadFile(url))
                        }
                    } catch {
                        try? FileManager.default.removeItem(at: uploadDirectory)
                        throw error
                    }
                    viewModel.uploadFiles(files: files)
                } catch {
                    viewModel.reportError(message: error.localizedDescription)
                }
            }
            .sheet(item: $exportBatch, onDismiss: cleanupExportDirectory) { batch in
                DocumentExporter(urls: batch.urls)
            }
            .alert(
                pendingDeleteItems.count == 1
                    ? "删除 \(pendingDeleteItems.first?.name ?? "所选项目")？"
                    : "删除 \(pendingDeleteItems.count) 项？",
                isPresented: Binding(
                    get: { !pendingDeleteItems.isEmpty },
                    set: { if !$0 { pendingDeleteItems = [] } }
                )
            ) {
                Button("取消", role: .cancel) { pendingDeleteItems = [] }
                Button("删除", role: .destructive) {
                    let deleting = pendingDeleteItems
                    pendingDeleteItems = []
                    viewModel.deleteFiles(items: deleting)
                }
            } message: {
                Text("文件夹会连同其中内容永久删除，此操作无法撤销。")
            }
            .alert(
                "重命名",
                isPresented: Binding(
                    get: { pendingRenameItem != nil },
                    set: { if !$0 { pendingRenameItem = nil } }
                )
            ) {
                TextField("新名称（后缀不变）", text: $renameText)
                Button("取消", role: .cancel) { pendingRenameItem = nil }
                Button("保存") {
                    if let item = pendingRenameItem {
                        viewModel.renameFile(item: item, newName: renameText)
                    }
                    pendingRenameItem = nil
                }
                .disabled(renameText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .toolbar {
                if state.canGoBack {
                    ToolbarItem(placement: .navigationBarLeading) {
                        Button(action: viewModel.goBack) { Image(systemName: "chevron.backward") }
                            .accessibilityLabel("返回上一级")
                    }
                }
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    if state.canBrowse {
                        Button { returnToTop &+= 1 } label: { Image(systemName: "arrow.up.to.line") }
                            .accessibilityLabel("回到文件列表顶部")
                    }
                    Button {
                        viewModel.loadCurrentFolder()
                        covers.retryMissing()
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(state.selectedServerId == nil || state.isLoading)
                }
            }
        }
        .background {
            NativeVideo(preview: state.preview?.kind.name == "Video" ? state.preview : nil,
                        protectedVideo: state.protectedView, viewer: state.viewerLabel,
                        close: viewModel.closePreview)
                .allowsHitTesting(false)
        }
        .preferredColorScheme(state.themeMode.colorScheme)
        .modifier(ScreenProtection(enabled: state.protectedView, viewer: state.viewerLabel))
    }

    @ViewBuilder
    private func previewContent(_ preview: PreviewContent, state: LanClientUiState) -> some View {
        let item = state.files.first { $0.rootId == preview.rootId && $0.path == preview.path }
        let rights = item?.rights
        Group {
            if preview.kind.name == "Image" {
                let next = viewModel.adjacentPhoto(step: 1)
                PhotoViewer(preview: preview, previous: viewModel.adjacentPhoto(step: -1), next: next,
                            move: { viewModel.previewFile(item: $0) }, close: viewModel.closePreview,
                            placeholder: item.flatMap { covers.get($0) })
                    .task(id: next) {
                        if let next, !state.protectedView { await prefetchPhoto(next) }
                    }
            } else if preview.kind.name != "Video" {
                PreviewSheet(preview: preview,
                             allowExternal: rights?.download == true && rights?.requireApproval == false && !state.protectedView,
                             onClose: viewModel.closePreview)
            }
        }
        .modifier(ScreenProtection(enabled: state.protectedView, viewer: state.viewerLabel))
        .preferredColorScheme(state.themeMode.colorScheme)
    }

    @MainActor
    private func prefetchPhoto(_ next: FileItem) async {
        guard next.size <= 6_291_456, next.rights.preview, covers.get(next) == nil else { return }
        let revision = covers.revision
        do {
            try await Task.sleep(nanoseconds: 500_000_000)
            guard let result = try await viewModel.rowThumbnail(item: next),
                  let data = CoverBridge().data(preview: result),
                  let image = try await MediaStream.imageCover(data: data),
                  !Task.isCancelled, revision == covers.revision,
                  !viewModel.state.protectedView, viewModel.state.files.contains(next) else { return }
            covers.put(UIImage(cgImage: image), next)
        } catch { return }
    }

    private func prepareBatchExport(files: [FileItem], server: PairedServer) {
        guard !files.isEmpty else {
            viewModel.reportError(message: "请选择要另存为的文件")
            return
        }
        guard !isPreparingExport else { return }
        isPreparingExport = true

        Task {
            var preparedDirectory: URL?
            do {
                let directory = try makeCleanTemporaryDirectory(name: "LanFileServerExport")
                preparedDirectory = directory
                var urls: [URL] = []
                for item in files {
                    let path = try await viewModel.exportFile(server: server, item: item, directory: directory.path)
                    urls.append(URL(fileURLWithPath: path))
                }
                await MainActor.run {
                    exportTempDirectory = directory
                    exportBatch = ExportBatch(urls: urls)
                    isPreparingExport = false
                    viewModel.clearMessage()
                }
            } catch {
                if let preparedDirectory {
                    try? FileManager.default.removeItem(at: preparedDirectory)
                }
                await MainActor.run {
                    isPreparingExport = false
                    viewModel.reportError(message: error.localizedDescription)
                }
            }
        }
    }

    private func cleanupExportDirectory() {
        if let directory = exportTempDirectory {
            try? FileManager.default.removeItem(at: directory)
        }
        exportTempDirectory = nil
    }
}

/// 按当前窗口而非设备型号判断；分屏窄窗口沿用单列。
private struct FileWorkspace<Settings: View, Files: View>: View {
    let state: LanClientUiState
    let returnToTop: Int
    @ViewBuilder let settings: () -> Settings
    @ViewBuilder let files: () -> Files

    var body: some View {
        ScrollViewReader { reader in
            GeometryReader { bounds in
                if bounds.size.width >= 900 && bounds.size.width > bounds.size.height {
                    HStack(alignment: .top, spacing: 0) {
                        ScrollView { settings() }
                            .frame(width: min(420, max(350, bounds.size.width * 0.36)))
                        Divider()
                        ScrollView { files().id("file-browser") }
                            .frame(maxWidth: .infinity)
                    }
                } else {
                    ScrollView {
                        VStack(spacing: 0) {
                            settings()
                            files().id("file-browser")
                        }
                    }
                }
            }
            .onChange(of: returnToTop) { _ in
                withAnimation { reader.scrollTo("file-browser", anchor: .top) }
            }
            .onChange(of: state.breadcrumbs.map { $0.path }) { _ in
                reader.scrollTo("file-browser", anchor: .top)
            }
            .onChange(of: [state.filePage, state.pageSize]) { _ in
                reader.scrollTo("file-page", anchor: .top)
            }
        }
    }
}

private struct StatusPanel: View {
    let state: LanClientUiState
    let onClear: () -> Void
    let onRemoved: (String, String) -> Void

    var body: some View {
        if let error = state.error, !error.isEmpty {
            MessageCard(text: error, path: nil, revision: nil, isError: true, onClear: onClear, onRemoved: onRemoved)
        } else if !state.message.isEmpty || state.lastDownloadedPath != nil {
            MessageCard(text: state.message, path: state.lastDownloadedPath, revision: state.lastDownloadedRevision,
                        isError: false, onClear: onClear, onRemoved: onRemoved)
        }
    }
}

private struct MessageCard: View {
    let text: String
    let path: String?
    let revision: String?
    let isError: Bool
    let onClear: () -> Void
    let onRemoved: (String, String) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if !text.isEmpty {
                Text(text)
                    .font(.subheadline)
            }
            if let path, !path.isEmpty {
                DownloadActions(path: path, revision: revision, onRemoved: onRemoved, showLocation: true)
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

private extension ThemeMode {
    var colorScheme: ColorScheme? {
        if self == .light { return .light }
        if self == .dark { return .dark }
        return nil
    }
}

private struct VersionPanel: View {
    let state: LanClientUiState
    let viewModel: LanFileClientViewModel
    @State private var channel = ""
    @Environment(\.scenePhase) private var phase

    var body: some View {
        let settings = state.updates
        SectionCard(title: "版本更新 · " + settings.current) {
            if settings.available, let page = URL(string: settings.page) {
                Text("可更新至 " + settings.latest + " · " + (page.host ?? ""))
                    .font(.subheadline)
                HStack {
                    Link("查看发布页", destination: page)
                    Spacer()
                    Button("跳过此版") { viewModel.skipUpdate() }.disabled(state.checkingUpdates)
                }
            }
            DisclosureGroup("更新设置") {
                Toggle("每天自动检查", isOn: Binding(get: { settings.enabled }, set: {
                    viewModel.saveUpdates(enabled: $0, channel: settings.channel)
                }))
                TextField("HTTPS 清单，留空使用官方 GitHub", text: $channel)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    .keyboardType(.URL).textFieldStyle(.roundedBorder)
                HStack {
                    Button("保存渠道") {
                        channel = channel.trimmingCharacters(in: .whitespacesAndNewlines)
                        viewModel.saveUpdates(enabled: settings.enabled, channel: channel)
                    }.disabled(channel == settings.channel)
                    Spacer()
                    Button(state.checkingUpdates ? "正在检查" : "立即检查") {
                        viewModel.checkUpdates(manual: true)
                    }.disabled(state.checkingUpdates || channel != settings.channel)
                }
                if !state.updateMessage.isEmpty { Text(state.updateMessage).font(.caption) }
            }
        }
        .onAppear { channel = settings.channel }
        .onChange(of: phase) { value in
            if value == .active { viewModel.checkUpdates(manual: false) }
        }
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
                TextField("配对码 / 安全码", text: pairCodeBinding)
                    .keyboardType(.asciiCapable)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .textFieldStyle(.roundedBorder)
            }

            TextField("客户端名称", text: clientNameBinding)
                .textFieldStyle(.roundedBorder)

            ViewThatFits(in: .horizontal) {
                HStack { pairingActions }.fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading) { pairingActions }
            }

            if state.pendingRequestId != nil {
                Button(action: onRefreshPairing) {
                    Label("刷新审批", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.bordered)
                .disabled(state.isLoading)
            }

            if let device = state.discoveredDevice {
                Text("\(device.deviceName) · \(device.deviceId) · \(state.manualHost)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
                SecurityNotice(
                    title: device.preferredAppBaseUrl.lowercased().hasPrefix("https://")
                        ? "HTTPS 身份校验已准备"
                        : "当前可能使用 HTTP 明文访问",
                    message: securityBody(
                        baseUrl: device.preferredAppBaseUrl.isEmpty
                            ? (device.http?.baseUrl ?? "")
                            : device.preferredAppBaseUrl,
                        fingerprint: (device.certificateFingerprint ?? "").isEmpty
                            ? (device.https?.certificateFingerprint ?? "")
                            : (device.certificateFingerprint ?? "")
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

    @ViewBuilder private var pairingActions: some View {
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
                            message: securityBody(baseUrl: server.baseUrl, fingerprint: server.certificateFingerprint),
                            warning: !server.baseUrl.lowercased().hasPrefix("https://")
                        )
                        if let expiry = tokenExpiryBody(server.tokenExpiresAt) {
                            Text(expiry)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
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
    let message: String
    let warning: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title)
                .font(.caption)
                .fontWeight(.semibold)
            Text(message)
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
    let loadThumbnail: (FileItem) async -> PreviewContent?
    let onPage: (Int32) -> Void
    let onPageSize: (Int32) -> Void
    let onOpenFolder: (FileItem) -> Void
    let onPreview: (FileItem) -> Void
    let onDownload: (FileItem) -> Void
    let onToggleSelection: (FileItem) -> Void
    let onSelectAll: () -> Void
    let onClearSelection: () -> Void
    let onDownloadSelected: () -> Void
    let onDownloadZip: () -> Void
    let onSaveSelectedAs: () -> Void
    let onUpload: () -> Void
    let onDeleteSelected: () -> Void
    let onRename: (FileItem) -> Void
    let onDelete: (FileItem) -> Void
    let isPreparingExport: Bool
    let onSortName: () -> Void
    let onSortModified: () -> Void
    let onSortSize: () -> Void
    let onSortType: () -> Void
    let onToggleSortDirection: () -> Void
    let onBreadcrumb: (Int) -> Void

    var body: some View {
        SectionCard(title: "文件") {
            HStack {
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

            HStack {
                Button(action: onUpload) {
                    Label("上传文件", systemImage: "square.and.arrow.up")
                }
                .buttonStyle(.bordered)
                .disabled(!state.canUpload || state.isLoading)

                if state.currentRootId != nil && !state.canMutateCurrentFolder {
                    Text("当前客户端或共享目录为只读")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }

            if state.selectedServerId != nil && state.selectedItems.isEmpty {
                Button(state.pageSize > 0 ? "全选本页" : "全选", action: onSelectAll)
                    .buttonStyle(.bordered)
                    .disabled(state.files.isEmpty)
            } else if state.selectedServerId != nil {
                SelectionPanel(
                    state: state,
                    onSelectAll: onSelectAll,
                    onClearSelection: onClearSelection,
                    onDownloadSelected: onDownloadSelected,
                    onDownloadZip: onDownloadZip,
                    onSaveSelectedAs: onSaveSelectedAs,
                    onDeleteSelected: onDeleteSelected,
                    isPreparingExport: isPreparingExport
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

            if state.canBrowse {
                FilePager(state: state, onPage: onPage, onPageSize: onPageSize)
                    .id("file-page")
            }
            LazyVStack(spacing: 0) {
                ForEach(state.files, id: \.self) { item in
                    FileRow(
                        item: item,
                        isSelected: state.selectedFileKeys.contains(fileKey(item)),
                        loadThumbnail: { await loadThumbnail(item) },
                        onOpenFolder: { onOpenFolder(item) },
                        onPreview: { onPreview(item) },
                        onDownload: { onDownload(item) },
                        canPreview: state.previewableFileKeys.contains(fileKey(item)),
                        canMutate: state.canMutateCurrentFolder && item.path != "/",
                        onRename: { onRename(item) },
                        onDelete: { onDelete(item) },
                        onToggleSelection: { onToggleSelection(item) }
                    )
                    .id([state.selectedServerId ?? "", fileKey(item), item.etag, String(item.modifiedTime),
                         String(item.size), String(item.rights.preview)])
                    Divider()
                }
            }
            if state.pageSize > 0 && state.pageCount > 1 {
                FilePager(state: state, onPage: onPage, onPageSize: onPageSize)
            }
        }
    }
}

private struct FilePager: View {
    let state: LanClientUiState
    let onPage: (Int32) -> Void
    let onPageSize: (Int32) -> Void
    private let sizes: [Int32] = [0, 20, 50, 100]

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack { options; Spacer(); arrows }
            VStack(alignment: .leading, spacing: 4) { options; arrows }
        }
        .font(.subheadline)
        .disabled(state.isLoading)
    }

    private var options: some View {
        Menu {
            Picker("分页", selection: Binding(get: { state.pageSize }, set: onPageSize)) {
                ForEach(sizes, id: \.self) { size in
                    Text(size == 0 ? "不分页" : "每页 \(size) 项").tag(size)
                }
            }
        } label: {
            Label(state.pageSize == 0 ? "不分页" : "每页 \(state.pageSize) 项", systemImage: "list.bullet")
        }
        .fixedSize()
    }

    private var arrows: some View {
        HStack(spacing: 4) {
            if state.pageCount > 1 {
                Button { onPage(state.filePage - 1) } label: {
                    Image(systemName: "chevron.left").frame(width: 40, height: 44)
                }.disabled(!state.hasPreviousPage).accessibilityLabel("上一页")
                Text("\(state.filePage) / \(state.pageCount)").monospacedDigit()
                Button { onPage(state.filePage + 1) } label: {
                    Image(systemName: "chevron.right").frame(width: 40, height: 44)
                }.disabled(!state.hasNextPage).accessibilityLabel("下一页")
            } else {
                Text("共 \(state.totalFiles) 项").foregroundStyle(.secondary)
            }
        }.fixedSize()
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
    let onSaveSelectedAs: () -> Void
    let onDeleteSelected: () -> Void
    let isPreparingExport: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(selectionText)
                .font(.caption)
                .foregroundStyle(.secondary)

            LazyVGrid(columns: [GridItem(.adaptive(minimum: 92), spacing: 8)], alignment: .leading, spacing: 8) {
                Button(state.pageSize > 0 ? "全选本页" : "全选", action: onSelectAll)
                    .buttonStyle(.bordered)
                    .disabled(state.files.isEmpty)
                Button("取消选择", action: onClearSelection)
                    .buttonStyle(.bordered)
                    .disabled(state.selectedItems.isEmpty)
                Button("批量下载", action: onDownloadSelected)
                    .buttonStyle(.borderedProminent)
                    .disabled(!state.canDownloadSelected || state.selectedFiles.isEmpty || state.isLoading)
                Button("打包 ZIP", action: onDownloadZip)
                    .buttonStyle(.borderedProminent)
                    .disabled(!state.canDownloadZip || state.selectedItems.isEmpty || state.isLoading)
                Button("批量另存为", action: onSaveSelectedAs)
                    .buttonStyle(.bordered)
                    .disabled(!state.canDownloadSelected || state.selectedFiles.isEmpty || state.isLoading || isPreparingExport)
                Button("删除所选", role: .destructive, action: onDeleteSelected)
                    .buttonStyle(.bordered)
                    .disabled(
                        state.selectedItems.isEmpty ||
                        !state.canDeleteSelected ||
                        state.selectedItems.contains(where: { $0.path == "/" }) ||
                        state.isLoading
                    )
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
    let loadThumbnail: () async -> PreviewContent?
    let onOpenFolder: () -> Void
    let onPreview: () -> Void
    let onDownload: () -> Void
    let canPreview: Bool
    let canMutate: Bool
    let onRename: () -> Void
    let onDelete: () -> Void
    let onToggleSelection: () -> Void

    var body: some View {
        HStack(spacing: 10) {
            Button(action: onToggleSelection) {
                Image(systemName: isSelected ? "checkmark.square.fill" : "square")
            }
            .buttonStyle(.plain)
            .foregroundStyle(isSelected ? .teal : .secondary)

            FileThumb(item: item, load: loadThumbnail)

            VStack(alignment: .leading, spacing: 2) {
                Text(item.name)
                    .lineLimit(2)
                Text(metadata)
                    .font(.caption)
                    .foregroundStyle(canPreview ? .teal : .secondary)
                    .lineLimit(1)
            }

            Spacer()

            Menu {
                if item.type == "folder" {
                    Button(action: onOpenFolder) {
                        Label("打开", systemImage: "folder")
                    }
                } else {
                    Button(action: onPreview) {
                        Label("预览", systemImage: "eye")
                    }
                        .disabled(!canPreview)
                    Button(action: onDownload) {
                        Label(item.rights.requireApproval ? "申请下载" : "下载", systemImage: "arrow.down.circle")
                    }.disabled(!item.rights.download)
                }
                Divider()
                Button(action: onRename) {
                    Label("重命名", systemImage: "pencil")
                }
                    .disabled(!canMutate || !item.canRename)
                Button(role: .destructive, action: onDelete) {
                    Label("删除", systemImage: "trash")
                }
                    .disabled(!canMutate || !item.canDelete)
            } label: {
                Image(systemName: "ellipsis.circle")
                    .font(.title3)
            }
        }
        .padding(.vertical, 9)
        .contentShape(Rectangle())
        .onTapGesture {
            if item.type == "folder" {
                onOpenFolder()
            } else if canPreview {
                onPreview()
            }
        }
    }

    private var metadata: String {
        let base = item.type == "folder" ? item.path : "\(formatBytes(item.size)) · \(item.path)"
        return canPreview ? "\(base) · 可预览" : base
    }
}

private struct FileThumb: View {
    @EnvironmentObject private var covers: RowCovers
    let item: FileItem
    let load: () async -> PreviewContent?
    @State private var thumbnail: UIImage?
    @State private var kind: String?
    private static let log = Logger(subsystem: "LanFileServer", category: "Thumbnail")

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8)
                .fill(Color(.tertiarySystemBackground))
                .frame(width: 48, height: 48)

            if item.rights.preview, let image = thumbnail {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFill()
                    .frame(width: 48, height: 48)
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                if kind == "Video" || kind == "Audio" {
                    Image(systemName: kind == "Video" ? "play.fill" : "music.note")
                        .font(.system(size: 9, weight: .bold))
                        .foregroundStyle(.white).frame(width: 16, height: 16)
                        .background(.black.opacity(0.68), in: Circle()).offset(x: 13, y: 13)
                }
            } else {
                Image(systemName: symbol)
                    .font(.title3)
                    .foregroundStyle(.teal)
            }
        }
        .frame(width: 48, height: 48)
        .accessibilityHidden(true)
        .task(id: covers.revision) { await loadCover() }
    }

    @MainActor
    private func loadCover() async {
        guard item.type != "folder", item.rights.preview else { thumbnail = nil; return }
        if let cached = covers.entry(item) {
            kind = cached.kind
            thumbnail = cached.image
            return
        }
        let revision = covers.revision
        do { try await Task.sleep(nanoseconds: 130_000_000) } catch { return }
        guard let source = await load() else {
            if !Task.isCancelled { Self.log.info("LFS-THUMB no-source") }
            return
        }
        guard !Task.isCancelled, revision == covers.revision else { return }
        let type = source.kind.name
        kind = type
        let frame: CGImage?
        if type == "Image", let data = CoverBridge().data(preview: source) {
            Self.log.info("LFS-THUMB image-data")
            frame = try? await MediaStream.imageCover(data: data)
        } else if (type == "Video" || type == "Audio"), let url = URL(string: source.streamUrl) {
            Self.log.info("LFS-THUMB media-source")
            frame = try? await MediaStream.cover(url: url, fileName: source.fileName,
                token: source.bearerToken, fingerprint: source.certificateFingerprint, video: type == "Video")
        } else { return }
        guard !Task.isCancelled, revision == covers.revision else { return }
        guard let frame else { Self.log.info("LFS-THUMB decode-miss"); return }
        let image = UIImage(cgImage: frame)
        covers.put(image, item, kind: type)
        thumbnail = image
        Self.log.info("LFS-THUMB ready")
    }

    private var symbol: String {
        if item.type == "folder" { return "folder.fill" }
        switch kind {
        case "Video": return "film"
        case "Audio": return "music.note"
        case "Text": return "doc.text"
        case "Image": return "photo"
        default: return "doc"
        }
    }
}

private struct DownloadPanel: View {
    let state: LanClientUiState
    let onRetry: (String) -> Void
    let onDismiss: (String) -> Void
    let onClearHistory: () -> Void
    let onRemoved: (String, String) -> Void
    @State private var expanded = false

    var body: some View {
        SectionCard(title: "下载") {
            if state.downloadQueue.contains(where: { $0.items.contains(where: { $0.rights.requireApproval }) }) {
                Text("受限下载需管理员逐项批准，最长等待 5 分钟").font(.caption)
            }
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
                        if let path = task.localPath, !path.isEmpty {
                            DownloadActions(path: path, revision: task.localRevision, onRemoved: onRemoved)
                        }
                        Button("移除记录") { onDismiss(task.id) }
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
                    if state.downloadHistory.count > 6 {
                        Button(expanded ? "收起" : "全部") { expanded.toggle() }
                    }
                    Button("清空记录", action: onClearHistory)
                        .font(.caption)
                }
                ForEach(Array(state.downloadHistory.prefix(expanded ? state.downloadHistory.count : 6)), id: \.id) { item in
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(item.title)
                                .font(.subheadline)
                                .lineLimit(1)
                            Text("\(item.summary) · \(formatBytes(item.size))")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                        Spacer()
                        if let path = item.localPath, !path.isEmpty {
                            DownloadActions(path: path, revision: item.localRevision, onRemoved: onRemoved)
                        }
                    }
                }
            }
        }

    }
}

// 标题栏独立于 Quick Look 和播放器，不随全屏内容的工具栏一起隐藏。
private struct PreviewFrame<Content: View>: View {
    let title: String
    let onClose: () -> Void
    @ViewBuilder let content: () -> Content

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                Button(action: onClose) {
                    Label("关闭", systemImage: "xmark")
                        .font(.body.weight(.medium))
                        .fixedSize()
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .layoutPriority(1)
                .keyboardShortcut(.cancelAction)
                Text(title)
                    .font(.headline)
                    .lineLimit(1)
                    .truncationMode(.middle)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 4)
            .background(.bar)
            .contentShape(Rectangle())
            .simultaneousGesture(
                DragGesture(minimumDistance: 20).onEnded { drag in
                    let delta = drag.translation
                    if delta.height >= 64 && delta.height > abs(delta.width) {
                        onClose()
                    }
                }
            )
            .zIndex(1)
            Divider()
            content()
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .clipped()
        }
        .presentationDragIndicator(.visible)
        .interactiveDismissDisabled(false)
        .accessibilityAction(.escape, onClose)
    }
}

/// One zoom surface per original, fitted to the available viewport even after rotation.
private struct ZoomPhoto: UIViewRepresentable {
    let image: UIImage
    let step: (Int32) -> Void
    let toggle: () -> Void

    func makeUIView(context: Context) -> ZoomSurface { ZoomSurface() }
    func updateUIView(_ view: ZoomSurface, context: Context) {
        view.step = step
        view.toggle = toggle
        view.show(image)
    }

    final class ZoomSurface: UIScrollView, UIScrollViewDelegate {
        private let photo = UIImageView()
        private var fitted = CGSize.zero
        var step: ((Int32) -> Void)?
        var toggle: (() -> Void)?

        override init(frame: CGRect) {
            super.init(frame: frame)
            delegate = self
            maximumZoomScale = 6
            showsHorizontalScrollIndicator = false
            showsVerticalScrollIndicator = false
            contentInsetAdjustmentBehavior = .never
            photo.contentMode = .scaleAspectFit
            addSubview(photo)
            let double = UITapGestureRecognizer(target: self, action: #selector(enlarge(_:)))
            double.numberOfTapsRequired = 2
            let single = UITapGestureRecognizer(target: self, action: #selector(tap))
            single.require(toFail: double)
            addGestureRecognizer(single)
            addGestureRecognizer(double)
            for direction: UISwipeGestureRecognizer.Direction in [.left, .right] {
                let swipe = UISwipeGestureRecognizer(target: self, action: #selector(changePhoto(_:)))
                swipe.direction = direction
                addGestureRecognizer(swipe)
            }
        }
        required init?(coder: NSCoder) { fatalError() }

        func show(_ image: UIImage) {
            guard photo.image !== image else { return }
            photo.image = image
            fitted = .zero
            setNeedsLayout()
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            guard let size = photo.image?.size, size.width > 0, size.height > 0, bounds.width > 0,
                  bounds.height > 0, fitted != bounds.size else { return }
            fitted = bounds.size
            setZoomScale(1, animated: false)
            let factor = min(bounds.width / size.width, bounds.height / size.height)
            photo.frame = CGRect(x: 0, y: 0, width: size.width * factor, height: size.height * factor)
            contentSize = photo.frame.size
            scrollViewDidZoom(self)
            contentOffset = CGPoint(x: -contentInset.left, y: -contentInset.top)
        }
        func viewForZooming(in scrollView: UIScrollView) -> UIView? { photo }
        func scrollViewDidZoom(_ scrollView: UIScrollView) {
            let x = max(0, (bounds.width - photo.frame.width) / 2)
            let y = max(0, (bounds.height - photo.frame.height) / 2)
            contentInset = UIEdgeInsets(top: y, left: x, bottom: y, right: x)
            panGestureRecognizer.isEnabled = zoomScale > 1
        }
        @objc private func tap() { toggle?() }
        @objc private func changePhoto(_ gesture: UISwipeGestureRecognizer) {
            if zoomScale <= 1 { step?(gesture.direction == .left ? 1 : -1) }
        }
        @objc private func enlarge(_ gesture: UITapGestureRecognizer) {
            if zoomScale > 1 { setZoomScale(1, animated: true); return }
            let point = gesture.location(in: photo)
            let size = CGSize(width: bounds.width / 2.5, height: bounds.height / 2.5)
            zoom(to: CGRect(x: point.x - size.width / 2, y: point.y - size.height / 2,
                            width: size.width, height: size.height), animated: true)
        }
    }
}

private struct PhotoViewer: View {
    let preview: PreviewContent
    let previous: FileItem?
    let next: FileItem?
    let move: (FileItem) -> Void
    let close: () -> Void
    let placeholder: UIImage?
    @State private var immersive = false

    private func step(_ direction: Int32) {
        if let item = direction == 1 ? next : previous { move(item) }
    }

    var body: some View {
        VStack(spacing: 0) {
            if !immersive {
                HStack {
                    Button(action: close) { Image(systemName: "xmark").frame(width: 44, height: 44) }
                        .accessibilityLabel("关闭").keyboardShortcut(.cancelAction)
                    Text(preview.fileName).font(.headline).lineLimit(1).truncationMode(.middle)
                    Spacer()
                    Button { immersive = true } label: {
                        Image(systemName: "arrow.up.left.and.arrow.down.right").frame(width: 44, height: 44)
                    }.accessibilityLabel("全屏")
                }.padding(.horizontal, 8)
            }
            AuthenticatedDocumentPreview(preview: preview, placeholder: placeholder, step: step,
                                         toggle: { immersive.toggle() })
                .id(preview.streamUrl)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            if !immersive && (previous != nil || next != nil) {
                HStack(spacing: 48) {
                    Button { step(-1) } label: { Image(systemName: "chevron.left").frame(width: 44, height: 44) }
                        .disabled(previous == nil).accessibilityLabel("上一张")
                    Button { step(1) } label: { Image(systemName: "chevron.right").frame(width: 44, height: 44) }
                        .disabled(next == nil).accessibilityLabel("下一张")
                }
            }
        }
        .background(Color.black.ignoresSafeArea()).foregroundStyle(.white).tint(.white)
        .overlay(alignment: .topLeading) {
            if immersive {
                Button { immersive = false } label: {
                    Image(systemName: "arrow.down.right.and.arrow.up.left")
                        .frame(width: 44, height: 44).background(.black.opacity(0.6), in: Circle())
                }.tint(.white).accessibilityLabel("退出全屏").padding(6)
            }
        }
        .statusBarHidden(immersive)
        .accessibilityAction(.escape, close)
    }
}

private final class RowCovers: ObservableObject {
    final class Entry {
        let image: UIImage
        let kind: String
        init(_ image: UIImage, _ kind: String) { self.image = image; self.kind = kind }
    }
    @Published private(set) var revision = 0
    private let images = NSCache<FileItem, Entry>()
    private var visible = Set<FileItem>()
    init() {
        images.countLimit = 72
        images.totalCostLimit = 12 * 1024 * 1024
    }
    func reset() {
        images.removeAllObjects()
        visible.removeAll()
        retryMissing()
    }
    func retryMissing() { revision &+= 1 }
    func retainVisible(_ files: [FileItem]) {
        let allowed = Set(files.filter { $0.rights.preview })
        for item in visible.subtracting(allowed) { images.removeObject(forKey: item) }
        visible = allowed
    }
    func entry(_ item: FileItem) -> Entry? { item.rights.preview ? images.object(forKey: item) : nil }
    func get(_ item: FileItem) -> UIImage? { entry(item)?.image }
    func put(_ image: UIImage, _ item: FileItem, kind: String = "Image") {
        guard item.rights.preview else { return }
        visible.insert(item)
        images.setObject(Entry(image, kind), forKey: item, cost: Int(image.size.width * image.size.height) * 4)
    }
}

private struct PreviewSheet: View {
    let preview: PreviewContent
    let allowExternal: Bool
    let onClose: () -> Void

    var body: some View {
        PreviewFrame(title: preview.fileName, onClose: onClose) {
            Group {
                if preview.kind.name == "Audio" {
                    AudioPreview(preview: preview)
                        .id(preview.streamUrl)
                } else if preview.kind.name == "Pdf" || preview.kind.name == "Office" ||
                            (preview.kind.name == "Image" && !preview.streamUrl.isEmpty) {
                    if preview.kind.name == "Office" && !allowExternal {
                        Text("当前授权不允许将办公文件交给系统预览，请联系管理员。")
                    } else {
                        AuthenticatedDocumentPreview(preview: preview)
                    }
                } else {
                    ScrollView {
                        Text(preview.text)
                            .font(.system(.body, design: .monospaced))
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding()
                    }
                }
            }
        }
    }
}

private struct ReadOnlyPDF: UIViewRepresentable {
    let url: URL

    func makeUIView(context: Context) -> PDFView {
        let view = PDFView()
        view.document = PDFDocument(url: url)
        view.autoScales = true
        view.displayMode = .singlePageContinuous
        return view
    }

    func updateUIView(_ view: PDFView, context: Context) {}
}

private struct AuthenticatedDocumentPreview: View {
    let preview: PreviewContent
    var placeholder: UIImage? = nil
    var step: (Int32) -> Void = { _ in }
    var toggle: () -> Void = {}
    @State private var photo: UIImage?
    @State private var localURL: URL?
    @State private var temporaryDirectory: URL?
    @State private var errorMessage: String?

    var body: some View {
        Group {
            if let localURL {
                if preview.kind.name == "Pdf" {
                    ReadOnlyPDF(url: localURL)
                } else if preview.kind.name == "Image", let photo {
                    ZoomPhoto(image: photo, step: step, toggle: toggle)
                } else if preview.kind.name == "Office" {
                    QuickLookPreview(url: localURL)
                } else {
                    Text("此设备无法解码该图片")
                }
            } else if let errorMessage {
                VStack(spacing: 10) {
                    Image(systemName: "exclamationmark.triangle")
                        .font(.title)
                        .foregroundStyle(.orange)
                    Text("无法预览文件")
                        .font(.headline)
                    Text(errorMessage)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                }
                .padding()
            } else if let placeholder {
                Image(uiImage: placeholder).resizable().scaledToFit().overlay { ProgressView().tint(.white) }
            } else {
                VStack(spacing: 12) {
                    ProgressView()
                    Text("正在安全下载预览文件")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
        }
        .task(id: preview.streamUrl) {
            do {
                guard let remoteURL = URL(string: preview.streamUrl) else {
                    throw mobileError("预览地址无效")
                }
                let directory = try makeCleanTemporaryDirectory(name: "LanFileServerPreview-\(UUID().uuidString)")
                defer { if localURL == nil { try? FileManager.default.removeItem(at: directory) } }
                let downloader = PinnedDocumentDownloader(
                    bearerToken: preview.bearerToken,
                    certificateFingerprint: preview.certificateFingerprint
                )
                let downloaded = try await downloader.download(
                    remoteURL: remoteURL,
                    fileName: preview.fileName,
                    destinationDirectory: directory
                )
                try Task.checkCancellation()
                try FileManager.default.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: downloaded.path)
                let size = try downloaded.resourceValues(forKeys: [.fileSizeKey]).fileSize
                guard size.map({ Int64($0) }) == preview.size else {
                    throw mobileError("文件已更改，请刷新目录")
                }
                if preview.kind.name == "Pdf" {
                    guard let pdf = PDFDocument(url: downloaded), !pdf.isLocked, pdf.pageCount > 0 else {
                        throw mobileError("PDF 已加密或无法读取")
                    }
                }
                if preview.kind.name == "Office" && !QLPreviewController.canPreview(downloaded as NSURL) {
                    throw mobileError("此设备不支持该格式")
                }
                if preview.kind.name == "Image" {
                    let frame = try await Task.detached(priority: .userInitiated) { () throws -> CGImage in
                        let options: [CFString: Any] = [
                            kCGImageSourceThumbnailMaxPixelSize: 4096,
                            kCGImageSourceCreateThumbnailFromImageAlways: true,
                            kCGImageSourceCreateThumbnailWithTransform: true,
                            kCGImageSourceShouldCacheImmediately: true
                        ]
                        guard let source = CGImageSourceCreateWithURL(downloaded as CFURL, nil),
                              let bitmap = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
                            throw mobileError("此设备无法解码该图片")
                        }
                        return bitmap
                    }.value
                    try Task.checkCancellation()
                    photo = UIImage(cgImage: frame)
                }
                temporaryDirectory = directory
                localURL = downloaded
            } catch is CancellationError {
                return
            } catch {
                errorMessage = error.localizedDescription
            }
        }
        .onDisappear {
            if let temporaryDirectory {
                try? FileManager.default.removeItem(at: temporaryDirectory)
            }
        }
    }
}

private struct QuickLookPreview: UIViewControllerRepresentable {
    let url: URL

    func makeCoordinator() -> Coordinator {
        Coordinator(url: url)
    }

    func makeUIViewController(context: Context) -> QLPreviewController {
        let controller = QLPreviewController()
        controller.dataSource = context.coordinator
        return controller
    }

    func updateUIViewController(_ controller: QLPreviewController, context: Context) {
    }

    final class Coordinator: NSObject, QLPreviewControllerDataSource {
        private let url: NSURL

        init(url: URL) {
            self.url = url as NSURL
        }

        func numberOfPreviewItems(in controller: QLPreviewController) -> Int {
            1
        }

        func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> QLPreviewItem {
            url
        }
    }
}

private struct DocumentExporter: UIViewControllerRepresentable {
    let urls: [URL]

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        UIDocumentPickerViewController(forExporting: urls, asCopy: true)
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {
    }
}

private var defaultDownloadLocation: String {
    let device = UIDevice.current.userInterfaceIdiom == .pad ? "我的 iPad" : "我的 iPhone"
    let app = Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String
        ?? Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String ?? "LanFileServer"
    return "文件 / \(device) / \(app) / LanFileServer"
}

private struct DownloadActions: View {
    let path: String
    let revision: String?
    let onRemoved: (String, String) -> Void
    var showLocation = false
    @State private var confirmingRemoval = false
    @AppStorage("download.bookmark") private var bookmark = Data()
    @State private var action: Action?
    @State private var directory: URL?
    @State private var failed = false

    private enum Action: String, Identifiable {
        case open, share, export
        var id: String { rawValue }
    }

    private var file: URL { URL(fileURLWithPath: path) }
    private var location: String {
        let parent = file.deletingLastPathComponent()
        let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
        if parent.deletingLastPathComponent().standardizedFileURL == documents?.standardizedFileURL {
            return "\(defaultDownloadLocation) / \(file.lastPathComponent)"
        }
        return "\(parent.lastPathComponent) / \(file.lastPathComponent)"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if showLocation {
                Text(location).foregroundStyle(.secondary).lineLimit(2).truncationMode(.middle)
            }
            HStack {
                Button("打开") { present(.open) }
                if showLocation {
                    Button("分享") { present(.share) }
                    Button(role: .destructive) { confirmingRemoval = true } label: {
                        Label("删除本地副本", systemImage: "trash")
                    }
                } else {
                    Menu {
                        Button("导出") { present(.export) }
                        Button("删除本地副本", role: .destructive) { confirmingRemoval = true }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                    }
                    .accessibilityLabel("下载文件操作")
                }
            }
            .buttonStyle(.bordered)
        }
        .font(.caption)
        .alert("删除本地副本？", isPresented: $confirmingRemoval) {
            Button("取消", role: .cancel) {}
            Button("删除本地副本", role: .destructive) {
                acquire()
                defer { release() }
                guard let revision, IosLocalCopy.shared.remove(path: path, revision: revision) else {
                    failed = true
                    return
                }
                onRemoved(path, revision)
            }
        } message: {
            Text("\(location)\n仅删除此副本，服务器原件不变。若保存在同步目录，其他设备上的同步副本也会受影响。")
        }
        .alert("文件已变更或无法访问", isPresented: $failed) {
            Button("好", role: .cancel) {}
        } message: {
            Text("请在「文件」中搜索「\(file.lastPathComponent)」，或重新选择下载目录。")
        }
        .sheet(item: $action, onDismiss: release) { selected in
            switch selected {
            case .open:
                PreviewFrame(title: file.lastPathComponent, onClose: { action = nil }) {
                    QuickLookPreview(url: file)
                }
            case .export:
                DocumentExporter(urls: [file])
            case .share:
                FileShareSheet(url: file)
            }
        }
        .onDisappear { if action == nil { release() } }
    }

    private func acquire() {
        if !bookmark.isEmpty && directory == nil {
            var stale = false
            if let folder = try? URL(resolvingBookmarkData: bookmark, options: [.withoutUI],
                                     relativeTo: nil, bookmarkDataIsStale: &stale),
               !stale, folder.standardizedFileURL.path == file.deletingLastPathComponent().standardizedFileURL.path,
               folder.startAccessingSecurityScopedResource() {
                directory = folder
            }
        }
    }

    private func present(_ selected: Action) {
        acquire()
        guard FileManager.default.isReadableFile(atPath: path) else {
            release()
            failed = true
            return
        }
        action = selected
    }

    private func release() {
        directory?.stopAccessingSecurityScopedResource()
        directory = nil
    }
}

private struct FileShareSheet: UIViewControllerRepresentable {
    let url: URL
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [url], applicationActivities: nil)
    }
    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}

private struct ExportBatch: Identifiable {
    let id = UUID()
    let urls: [URL]
}

private struct PinnedDocumentDownloader {
    private let bearerToken: String
    private let expectedFingerprint: String

    init(bearerToken: String, certificateFingerprint: String) {
        self.bearerToken = bearerToken
        self.expectedFingerprint = certificateFingerprint
    }

    func download(remoteURL: URL, fileName: String, destinationDirectory: URL) async throws -> URL {
        guard remoteURL.scheme == "https" else { throw mobileError("文件读取需要 HTTPS") }
        var request = URLRequest(url: remoteURL)
        if !bearerToken.isEmpty {
            request.setValue("Bearer \(bearerToken)", forHTTPHeaderField: "Authorization")
        }

        let security = PairedFileSession(url: remoteURL, fingerprint: expectedFingerprint)
        let session = URLSession(configuration: .ephemeral, delegate: security, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        let (temporaryURL, response) = try await session.download(for: request)
        guard let httpResponse = response as? HTTPURLResponse,
              (200..<300).contains(httpResponse.statusCode) else {
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            throw mobileError(status == 401 ? "服务器授权已失效，请重新配对" : "文件下载失败（HTTP \(status)）")
        }

        try FileManager.default.createDirectory(
            at: destinationDirectory,
            withIntermediateDirectories: true,
            attributes: nil
        )
        let destination = uniqueDestination(
            directory: destinationDirectory,
            fileName: safeFileName(fileName)
        )
        try FileManager.default.moveItem(at: temporaryURL, to: destination)
        return destination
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

private func loadUploadFile(_ url: URL) throws -> UploadFile {
    let hasAccess = url.startAccessingSecurityScopedResource()
    defer {
        if hasAccess {
            url.stopAccessingSecurityScopedResource()
        }
    }

    let uploadDirectory = FileManager.default.temporaryDirectory
        .appendingPathComponent("LanFileServerUploads", isDirectory: true)
    try FileManager.default.createDirectory(
        at: uploadDirectory,
        withIntermediateDirectories: true,
        attributes: nil
    )
    let stagedURL = uploadDirectory.appendingPathComponent("\(UUID().uuidString)-\(safeFileName(url.lastPathComponent))")
    do {
        try FileManager.default.copyItem(at: url, to: stagedURL)
    } catch {
        try? FileManager.default.removeItem(at: stagedURL)
        throw error
    }
    let attributes = try FileManager.default.attributesOfItem(atPath: stagedURL.path)
    let size = (attributes[.size] as? NSNumber)?.int64Value ?? 0
    let contentType = UTType(filenameExtension: url.pathExtension)?.preferredMIMEType
        ?? "application/octet-stream"
    return UploadFile(
        name: url.lastPathComponent,
        localPath: stagedURL.path,
        size: size,
        contentType: contentType
    )
}

private func makeCleanTemporaryDirectory(name: String) throws -> URL {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(name, isDirectory: true)
    if FileManager.default.fileExists(atPath: directory.path) {
        try FileManager.default.removeItem(at: directory)
    }
    try FileManager.default.createDirectory(
        at: directory,
        withIntermediateDirectories: true,
        attributes: nil
    )
    return directory
}

private func uniqueDestination(directory: URL, fileName: String) -> URL {
    let manager = FileManager.default
    let base = (fileName as NSString).deletingPathExtension
    let extensionName = (fileName as NSString).pathExtension
    var destination = directory.appendingPathComponent(fileName)
    var index = 1
    while manager.fileExists(atPath: destination.path) {
        let nextName = extensionName.isEmpty ? "\(base)-\(index)" : "\(base)-\(index).\(extensionName)"
        destination = directory.appendingPathComponent(nextName)
        index += 1
    }
    return destination
}

private func safeFileName(_ value: String) -> String {
    let invalid = CharacterSet(charactersIn: "\\/:*?\"<>|")
    let cleaned = value.components(separatedBy: invalid).joined(separator: "-")
    return cleaned.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "download.bin" : cleaned
}


private func mobileError(_ message: String) -> NSError {
    NSError(domain: "LanFileServer.Mobile", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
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
    [item.rootId, item.path, item.name, item.type, item.etag].joined(separator: "|")
}

private func securityBody(baseUrl: String, fingerprint: String) -> String {
    let trimmedBaseUrl = baseUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    let fingerprintText = shortFingerprint(fingerprint)
    if trimmedBaseUrl.lowercased().hasPrefix("https://"), !fingerprintText.isEmpty {
        return "\(trimmedBaseUrl)\n证书 SHA-256：\(fingerprintText)"
    }
    if trimmedBaseUrl.lowercased().hasPrefix("https://") {
        return "\(trimmedBaseUrl)\n使用系统证书链与域名校验；不会回退到 HTTP。"
    }
    if trimmedBaseUrl.lowercased().hasPrefix("http://") {
        return "\(trimmedBaseUrl)\nHTTP 是明文访问，局域网内可能被嗅探；建议修复 HTTPS 端口或证书后重新检测。"
    }
    if !trimmedBaseUrl.isEmpty {
        return "\(trimmedBaseUrl)\n未知协议，请确认服务器地址是否正确。"
    }
    return "尚未收到服务器访问地址。"
}

private func tokenExpiryBody(_ expiresAt: String) -> String? {
    let value = expiresAt.trimmingCharacters(in: .whitespacesAndNewlines)
    guard value.count >= 10 else { return nil }
    return "访问凭据签发时有效至 \(value.prefix(10))；实际状态以服务器授权为准。"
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

/// A single AVKit presentation, owned by the file list. There is no inline player to resume.
private struct NativeVideo: UIViewControllerRepresentable {
    let preview: PreviewContent?
    let protectedVideo: Bool
    let viewer: String
    let close: () -> Void

    func makeUIViewController(context: Context) -> Presenter { Presenter() }

    func updateUIViewController(_ host: Presenter, context: Context) {
        host.close = close
        host.update(preview: preview, protectedVideo: protectedVideo, viewer: viewer)
    }

    static func dismantleUIViewController(_ host: Presenter, coordinator: ()) {
        host.close = nil
        host.finish()
    }

    @MainActor
    final class Presenter: UIViewController, AVPlayerViewControllerDelegate, UIAdaptivePresentationControllerDelegate {
        var close: (() -> Void)?
        private var preview: PreviewContent?
        private var controller: AVPlayerViewController?
        private var playback: VideoPlayback?
        private var protection: UIHostingController<AnyView>?
        private var label: String?
        private var protectedVideo = false
        private var viewer = ""
        private var inPicture = false
        private var restoringPicture = false
        private var previousAudio: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            guard !inPicture else { return }
            // A full-screen UIKit dismissal (including Done) exposes the presenting view again.
            if let controller, controller.presentingViewController == nil || controller.isBeingDismissed {
                finish()
            } else {
                presentIfNeeded()
            }
        }

        func update(preview next: PreviewContent?, protectedVideo: Bool, viewer: String) {
            if protectedVideo && inPicture {
                finish()
                return
            }
            self.protectedVideo = protectedVideo
            self.viewer = viewer
            guard let next else {
                if preview != nil { finish(notify: false) }
                return
            }
            if let previous = preview, previous.streamUrl != next.streamUrl ||
                previous.bearerToken != next.bearerToken ||
                previous.certificateFingerprint != next.certificateFingerprint {
                finish(notify: false)
            }
            preview = next
            if let controller {
                applyProtection(to: controller)
            } else {
                presentIfNeeded()
            }
        }

        private func presentIfNeeded() {
            guard let preview, controller == nil, viewIfLoaded?.window != nil,
                  presentedViewController == nil else { return }
            let video = AVPlayerViewController()
            video.modalPresentationStyle = .fullScreen
            video.showsPlaybackControls = true
            video.videoGravity = .resizeAspect
            video.speeds = VideoPlayback.speeds.map {
                AVPlaybackSpeed(rate: $0, localizedName: String(format: "%g×", $0))
            }
            video.delegate = self
            controller = video
            let audio = AVAudioSession.sharedInstance()
            previousAudio = (audio.category, audio.mode, audio.categoryOptions)
            do {
                try audio.setCategory(.playback, mode: .moviePlayback)
                try audio.setActive(true)
            } catch {
                // 音频路由不可用时仍允许系统按原配置播放。
                if let saved = previousAudio {
                    try? audio.setCategory(saved.0, mode: saved.1, options: saved.2)
                }
                previousAudio = nil
            }
            let session = VideoPlayback()
            playback = session
            video.player = session.player
            applyProtection(to: video)
            present(video, animated: true)
            video.presentationController?.delegate = self
            session.onFailure = { [weak self] message in self?.showFailure(message) }
            session.start(url: preview.streamUrl, fileName: preview.fileName,
                          token: preview.bearerToken, fingerprint: preview.certificateFingerprint)
        }

        private func showFailure(_ message: String) {
            guard let video = controller, !video.isBeingDismissed else { return }
            if let transition = video.transitionCoordinator {
                if transition.animate(alongsideTransition: nil, completion: { [weak self, weak video] _ in
                    DispatchQueue.main.async {
                        guard let self, let video, self.controller === video else { return }
                        self.showFailure(message)
                    }
                }) { return }
            }
            guard video.presentedViewController == nil else { return }
            let alert = UIAlertController(title: "无法播放", message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "重试", style: .default) { [weak self] _ in
                guard let self, let preview = self.preview else { return }
                self.playback?.start(url: preview.streamUrl, fileName: preview.fileName,
                                     token: preview.bearerToken, fingerprint: preview.certificateFingerprint)
            })
            alert.addAction(UIAlertAction(title: "关闭", style: .cancel) { [weak self] _ in self?.finish() })
            video.present(alert, animated: true)
        }

        func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
            if !inPicture && presentationController.presentedViewController === controller { finish() }
        }

        // 保留原控制器，恢复全屏时复用同一条已认证的播放流。
        nonisolated func playerViewControllerShouldAutomaticallyDismissAtPictureInPictureStart(
            _ playerViewController: AVPlayerViewController
        ) -> Bool { false }

        func playerViewControllerWillStartPictureInPicture(_ video: AVPlayerViewController) {
            guard video === controller else { return }
            inPicture = true
            restoringPicture = false
        }

        func playerViewController(_ video: AVPlayerViewController,
                                  failedToStartPictureInPictureWithError error: Error) {
            if video === controller { inPicture = false }
        }

        func playerViewController(_ video: AVPlayerViewController,
                                  restoreUserInterfaceForPictureInPictureStopWithCompletionHandler done: @escaping @Sendable (Bool) -> Void) {
            guard video === controller, !protectedVideo, preview != nil else { done(false); return }
            restoringPicture = true
            if video.presentingViewController != nil {
                done(true)
            } else if viewIfLoaded?.window != nil && presentedViewController == nil {
                present(video, animated: false) { done(true) }
            } else {
                restoringPicture = false
                done(false)
            }
        }

        func playerViewControllerDidStopPictureInPicture(_ video: AVPlayerViewController) {
            guard video === controller else { return }
            inPicture = false
            if !restoringPicture { finish() }
            restoringPicture = false
        }

        func finish(notify: Bool = true) {
            inPicture = false
            restoringPicture = false
            let video = controller
            controller = nil
            preview = nil
            playback?.stop()
            playback = nil
            video?.delegate = nil
            video?.presentationController?.delegate = nil
            video?.player = nil
            if let saved = previousAudio {
                previousAudio = nil
                let audio = AVAudioSession.sharedInstance()
                try? audio.setActive(false, options: .notifyOthersOnDeactivation)
                try? audio.setCategory(saved.0, mode: saved.1, options: saved.2)
            }
            protection?.view.removeFromSuperview()
            protection = nil
            label = nil
            if let video, let presenter = video.presentingViewController, !video.isBeingDismissed {
                presenter.dismiss(animated: false)
            }
            if notify { close?() }
        }

        private func applyProtection(to video: AVPlayerViewController) {
            video.allowsPictureInPicturePlayback = !protectedVideo
            video.player?.allowsExternalPlayback = !protectedVideo
            guard let overlay = video.contentOverlayView else { return }
            guard protectedVideo else {
                protection?.view.removeFromSuperview()
                protection = nil
                label = nil
                return
            }
            if protection?.view.superview === overlay && label == viewer { return }
            protection?.view.removeFromSuperview()
            let shield = Color.clear.modifier(ScreenProtection(enabled: true, viewer: viewer))
            let host = UIHostingController(rootView: AnyView(shield))
            host.view.backgroundColor = .clear
            host.view.isUserInteractionEnabled = false
            host.view.frame = overlay.bounds
            host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            overlay.addSubview(host.view)
            protection = host
            label = viewer
        }
    }
}

private struct AudioPreview: View {
    let preview: PreviewContent
    @State private var position: Double = 0
    @State private var shouldPlay = true
    @State private var restoring = false
    @State private var speed: Float = 1
    @State private var stream: MediaStream?
    @State private var player: AVPlayer?
    @State private var errorMessage: String?
    @State private var buffering = true
    @State private var watchdog: Task<Void, Never>?
    @State private var observation: NSKeyValueObservation?
    @State private var playback: NSKeyValueObservation?

    var body: some View {
        VStack(spacing: 8) {
            HStack(spacing: 8) {
                Text("原片").font(.caption).foregroundStyle(.secondary)
                Spacer(minLength: 0)
                Picker("倍速", selection: $speed) {
                    ForEach([Float(0.5), 1, 1.25, 1.5, 2], id: \.self) { Text("\($0, specifier: "%g")×").tag($0) }
                }.fixedSize()
            }
            .padding(.horizontal, 16)
            .fixedSize(horizontal: false, vertical: true)
            .zIndex(1)
            ZStack {
                if let errorMessage {
                    VStack(spacing: 14) {
                        Image(systemName: "exclamationmark.triangle").font(.title)
                        Text(errorMessage).multilineTextAlignment(.center)
                        Button("重试", action: start).buttonStyle(.borderedProminent)
                    }.padding()
                } else if let player {
                    VideoPlayer(player: player)
                    Image(systemName: "waveform").font(.largeTitle).foregroundStyle(.white)
                        .offset(y: -65).allowsHitTesting(false)
                    if buffering { ProgressView().tint(.white).allowsHitTesting(false) }
                } else {
                    ProgressView("正在准备媒体")
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .clipped()
            .contentShape(Rectangle())
        }
        .foregroundStyle(Color.primary)
        .tint(Color.accentColor)
        .onChange(of: speed) { value in
            player?.defaultRate = value
            if player?.timeControlStatus == .playing { player?.rate = value }
        }
        .onAppear { if player == nil && errorMessage == nil { start() } }
        .onDisappear { stop() }
        .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemFailedToPlayToEndTime)) { note in
            guard let item = note.object as? AVPlayerItem, player?.currentItem === item else { return }
            fail(note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error)
        }
        .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemPlaybackStalled)) { note in
            guard let item = note.object as? AVPlayerItem, let player, player.currentItem === item else { return }
            watch(player)
        }
    }

    private func start() {
        stop()
        errorMessage = nil
        do {
            guard let url = URL(string: preview.streamUrl) else { throw MediaFailure("播放地址无效") }
            let source = try MediaStream(url: url, fileName: preview.fileName, token: preview.bearerToken,
                                         fingerprint: preview.certificateFingerprint)
            stream = source
            play(AVPlayerItem(asset: source.asset))
        } catch { fail(error) }
    }

    private func play(_ item: AVPlayerItem) {
            let next = AVPlayer(playerItem: item)
            next.defaultRate = speed
            player = next
            restoring = true
            observation = item.observe(\.status, options: [.initial, .new]) { [weak next] item, _ in
                DispatchQueue.main.async {
                    guard let next, self.player?.currentItem === item else { return }
                    if item.status == .failed { self.fail(item.error); return }
                    guard item.status == .readyToPlay, self.restoring else { return }
                    if self.position > 0 {
                        next.seek(to: CMTime(seconds: self.position, preferredTimescale: 600),
                                  toleranceBefore: .zero, toleranceAfter: .zero) { _ in
                            DispatchQueue.main.async { self.resume(next) }
                        }
                    } else { self.resume(next) }
                }
            }
            playback = next.observe(\.timeControlStatus, options: [.new]) { current, _ in
                DispatchQueue.main.async {
                    guard self.player === current, !self.restoring else { return }
                    if current.timeControlStatus == .waitingToPlayAtSpecifiedRate {
                        self.watch(current)
                    } else if current.timeControlStatus == .playing || current.currentItem?.status == .readyToPlay {
                        self.watchdog?.cancel()
                        self.buffering = false
                    }
                }
            }
            watch(next)
    }

    private func resume(_ current: AVPlayer) {
        guard player === current else { return }
        restoring = false
        watchdog?.cancel()
        buffering = false
        if shouldPlay { current.play() }
    }

    private func watch(_ current: AVPlayer) {
        watchdog?.cancel()
        buffering = true
        watchdog = Task { @MainActor in
            do { try await Task.sleep(nanoseconds: 20_000_000_000) } catch { return }
            guard !Task.isCancelled, player === current, buffering,
                  restoring || current.timeControlStatus == .waitingToPlayAtSpecifiedRate else { return }
            fail(URLError(.timedOut))
        }
    }

    private func fail(_ error: Error?) {
        errorMessage = stream?.lastFailure ?? MediaFailure.describe(error ?? mobileError("播放失败"))
        stop()
    }

    private func stop() {
        if !restoring, let player, player.currentItem?.status == .readyToPlay {
            let seconds = player.currentTime().seconds
            if seconds.isFinite {
                position = max(0, seconds)
                shouldPlay = player.timeControlStatus != .paused
            }
        }
        watchdog?.cancel()
        watchdog = nil
        observation?.invalidate()
        observation = nil
        playback?.invalidate()
        playback = nil
        player?.pause()
        player?.replaceCurrentItem(with: nil)
        player = nil
        stream?.stop()
        stream = nil
    }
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
        guard let orientation = view.window?.windowScene?.interfaceOrientation,
              let connection = previewLayer?.connection, connection.isVideoOrientationSupported else { return }
        switch orientation {
        case .landscapeLeft: connection.videoOrientation = .landscapeLeft
        case .landscapeRight: connection.videoOrientation = .landscapeRight
        case .portraitUpsideDown: connection.videoOrientation = .portraitUpsideDown
        case .portrait: connection.videoOrientation = .portrait
        default: break
        }
    }

    private func startScanning() {
        guard let device = AVCaptureDevice.default(for: .video) else {
            onError?("未找到摄像头")
            return
        }

        do {
            let input = try AVCaptureDeviceInput(device: device)
            guard session.canAddInput(input) else {
                onError?("摄像头不可用，请检查相机权限后重试")
                return
            }
            session.addInput(input)

            let output = AVCaptureMetadataOutput()
            guard session.canAddOutput(output) else {
                onError?("无法启动二维码识别，请重试")
                return
            }
            session.addOutput(output)
            guard output.availableMetadataObjectTypes.contains(.qr) else {
                onError?("当前摄像头不支持二维码识别")
                return
            }
            output.setMetadataObjectsDelegate(self, queue: .main)
            output.metadataObjectTypes = [.qr]

            let layer = AVCaptureVideoPreviewLayer(session: session)
            layer.videoGravity = .resizeAspectFill
            view.layer.addSublayer(layer)
            previewLayer = layer
            view.setNeedsLayout()

            sessionQueue.async { [session] in session.startRunning() }
        } catch {
            onError?("无法启动扫码：\(error.localizedDescription)")
        }
    }

    private let sessionQueue = DispatchQueue(label: "LanFileServer.QRSession", qos: .userInitiated)

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        sessionQueue.async { [session] in session.stopRunning() }
    }

    func metadataOutput(
        _ output: AVCaptureMetadataOutput,
        didOutput metadataObjects: [AVMetadataObject],
        from connection: AVCaptureConnection
    ) {
        guard !didReturnCode, view.window != nil,
              let value = metadataObjects.compactMap({ ($0 as? AVMetadataMachineReadableCodeObject)?.stringValue })
                .first(where: { !$0.isEmpty }) else {
            return
        }

        didReturnCode = true
        onCode?(value)
    }
}
