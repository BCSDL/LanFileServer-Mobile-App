package com.jetbrains.kmpapp.downloads

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import com.jetbrains.kmpapp.data.FileItem
import com.jetbrains.kmpapp.data.FileSortKey
import com.jetbrains.kmpapp.data.LanApiException
import com.jetbrains.kmpapp.data.LanClientRepository
import com.jetbrains.kmpapp.data.SortDirection
import com.jetbrains.kmpapp.data.secureLanClient
import com.jetbrains.kmpapp.screens.OfficeText
import com.jetbrains.kmpapp.screens.decodeCover
import com.jetbrains.kmpapp.screens.fetchDocument
import com.jetbrains.kmpapp.screens.renderPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.UUID

/** 只测试通过 adb reverse 接入的合成样本。每次运行均删除自己创建的下载副本。 */
internal fun checkLab(context: Context, mode: String, scan: String?) = runBlocking(Dispatchers.IO) {
    check(context.packageName == "com.jetbrains.kmpapp.queuecheck")
    val base = "https://127.0.0.1:15443"
    val repo = GlobalContext.get().get<LanClientRepository>()
    val initial = repo.initialState()
    val server = if (scan != null) {
        check(mode in setOf("QA-MuMu", "QA-Huawei"))
        val ticket = repo.parsePairingPayload(Base64.decode(scan, Base64.DEFAULT).decodeToString())
        check(ticket.serverName == "LFS-QA-300" && ticket.preferredAppBaseUrl == base)
        val request = repo.requestPairing(base, ticket.pairCode, initial.clientId, mode)
        withTimeout(90000) {
            var result = repo.pairStatus(base, request.requestId)
            while (result.status == "pending") {
                delay(800)
                result = repo.pairStatus(base, request.requestId)
            }
            check(result.status == "approved")
            repo.saveApprovedServer(result, base).single()
        }
    } else initial.servers.single()
    check(server.baseUrl == base && server.serverName == "LFS-QA-300")
    val files = repo.listFiles(server, "samples", "/", FileSortKey.Name, SortDirection.Asc)
    val sample = files.single { it.name == "01 QA 42.txt" }
    val rights = sample.rights
    check(!rights.renameFile && !rights.renameFolder)
    if (mode == "write") {
        check(rights.upload && rights.createFolder && !rights.requireApproval)
        return@runBlocking "PASS: write grant, rename disabled"
    }
    check(!rights.upload && !rights.delete)
    val gated = mode in setOf("allow", "deny")
    check(rights.requireApproval == gated)
    val file = File.createTempFile("lab-", ".tmp", context.cacheDir)
    try {
        if (scan != null || mode == "previews") {
            check(repo.preview(server, sample).text.contains("42"))
            for (item in files.filterNot { it.isFolder }) {
                val preview = repo.preview(server, item)
                val ext = item.name.substringAfterLast('.')
                if (ext in setOf("txt", "csv")) {
                    check(preview.text.isNotBlank())
                    continue
                }
                fetchDocument(preview, file)
                when (ext) {
                    "pdf" -> repeat(3) { page ->
                        val (bitmap, pages) = renderPage(file, page, true)
                        check(pages == 3)
                        bitmap.recycle()
                    }
                    "png", "jpg" -> {
                        renderPage(file, 0, false).first.recycle()
                        val image = checkNotNull(repo.rowThumbnail(server, item))
                        checkNotNull(decodeCover(Base64.decode(image.imageBase64, Base64.DEFAULT))).recycle()
                    }
                    "docx", "pptx", "xlsx" -> check(OfficeText.read(file, ext).isNotBlank())
                    "mp4", "mov", "mp3", "wav" -> check(file.length() > 0)
                    else -> error("Unknown fixture")
                }
            }
        }
        file.writeBytes(byteArrayOf())
        val tree = if (mode == "custom") {
            checkNotNull(context.getSharedPreferences("download-location", Context.MODE_PRIVATE).getString("tree", null))
                .also { check(DocumentsContract.getTreeDocumentId(Uri.parse(it)).endsWith("/LFS-QA-300")) }
        } else null
        val task = Transfer(UUID.randomUUID().toString(), server.serverId, listOf(sample), destination = tree, tree = tree != null)
        val engine = TransferEngine(secureLanClient(base, server.certificateFingerprint), server)
        try {
            engine.fetch(task, file, {}, {}, {})
        } catch (e: LanApiException) {
            if (mode != "deny" || !e.isPermissionDenied) throw e
            check(file.length() == 0L)
            return@runBlocking "PASS: denied, no bytes saved"
        }
        check(mode != "deny" && file.length() == sample.size && file.readText().contains("42"))
        val result = publish(context, file, task) {}
        val saved = Uri.parse(checkNotNull(result.contentUri))
        val resolver = context.contentResolver
        try {
            check(checkNotNull(resolver.openInputStream(saved)).use { it.readBytes() }.contentEquals(file.readBytes()))
        } finally {
            if (tree == null) check(resolver.delete(saved, null, null) == 1)
            else check(DocumentsContract.deleteDocument(resolver, saved))
        }
        "PASS: $mode, items=${files.size}, verified ${sample.size} bytes, copy removed"
    } finally {
        file.delete()
    }
}

/** 只删除本次新生成的测试 URI；不使用已有授权目录或业务数据。 */
internal fun checkLocalDeletion(context: Context, prepareUi: Boolean = false): String {
    check(context.packageName == "com.jetbrains.kmpapp.queuecheck")
    val file = File.createTempFile("lab-", ".txt", context.cacheDir)
    val resolver = context.contentResolver
    val id = UUID.randomUUID().toString()
    val task = Transfer(id, "test", listOf(FileItem(name = "qa-$id.txt")), stage = Stage.Done)
    val cleanup = mutableListOf<Uri>()
    try {
        file.writeText("synthetic QA")
        fun saved(): Transfer {
            val result = publish(context, file, task) {}
            val uri = Uri.parse(checkNotNull(result.contentUri))
            cleanup.add(uri)
            return task.copy(localPath = result.localPath, output = uri.toString(),
                localRevision = checkNotNull(result.localRevision), bytes = result.size)
        }
        val first = saved()
        if (prepareUi) {
            val journal = QueueJournal(File(context.noBackupFilesDir, "transfers"))
            check(journal.read().isEmpty())
            journal.save(emptyList(), listOf(first.copy(message = "已保存", total = file.length())))
            cleanup.clear()
            return "READY: qa-$id.txt"
        }
        val second = saved()
        check(first.output != second.output)
        check(!deletePublishedCopy(context, first.copy(stage = Stage.Running)))
        check(!deletePublishedCopy(context, first.copy(upload = true)))
        check(!deletePublishedCopy(context, first.copy(localRevision = null)))
        val firstUri = cleanup.first()
        check(checkNotNull(resolver.openInputStream(firstUri)).use { it.readBytes() }.contentEquals(file.readBytes()))
        check(deletePublishedCopy(context, first))
        cleanup.remove(firstUri)
        check(runCatching { resolver.openInputStream(firstUri)?.use { it.read() } }.getOrNull() == null)
        val secondUri = cleanup.single()
        checkNotNull(resolver.openOutputStream(secondUri, "wt")).use { it.write("different contents".toByteArray()) }
        check(!deletePublishedCopy(context, second))
        check(checkNotNull(resolver.openInputStream(secondUri)).use { it.readBytes().decodeToString() } == "different contents")
        return "PASS: removal, same-name isolation, stale/modified, upload and active guards"
    } finally {
        cleanup.forEach { resolver.delete(it, null, null) }
        file.delete()
    }
}
