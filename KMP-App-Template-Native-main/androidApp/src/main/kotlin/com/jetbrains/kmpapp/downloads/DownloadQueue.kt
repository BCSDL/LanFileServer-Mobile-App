package com.jetbrains.kmpapp.downloads

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.core.content.edit
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.jetbrains.kmpapp.data.FileItem
import com.jetbrains.kmpapp.data.LanClientStorage
import com.jetbrains.kmpapp.data.baseUrl
import org.koin.core.context.GlobalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 队列与下载片段位于 noBackupFilesDir。任务中不保存令牌、服务器地址或证书。 */
class DownloadQueue(private val context: Context) {
    private val warning = MutableStateFlow<String?>(null)
    val error = warning.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1) +
        CoroutineExceptionHandler { _, _ ->
            if (warning.value == null) warning.value = "传输队列保存失败，请检查存储空间"
        })
    private val directory = File(context.noBackupFilesDir, "transfers").apply { mkdirs() }
    private val journal = QueueJournal(directory)
    private var readable = true
    private val mutable = MutableStateFlow(read())
    val tasks = mutable.asStateFlow()
    private val calls = mutableMapOf<String, Call?>()
    private val prefs = context.getSharedPreferences("transfer_limits", Context.MODE_PRIVATE)
    private val settings = MutableStateFlow(runCatching {
        TransferLimits(prefs.getInt("parallel", 2), prefs.getInt("up", 0), prefs.getInt("down", 0))
    }.getOrDefault(TransferLimits()))
    val limits = settings.asStateFlow()
    internal val up = Bandwidth({ settings.value.uploadKiB })
    internal val down = Bandwidth({ settings.value.downloadKiB })

    /** 最佳努力回报；手机离线或旧服务端不支持时，不能将已成功的文件传输改判为失败。 */
    internal fun reportOutcome(task: Transfer) {
        if (task.directoryOnly || task.attempts < 1) return
        val state = when {
            task.stage == Stage.Done -> "done"
            task.stage == Stage.Failed -> "failed"
            task.stage == Stage.Queued && task.failures > 0 -> "retry"
            else -> return
        }
        try {
            val server = GlobalContext.get().get<LanClientStorage>().servers().firstOrNull { it.serverId == task.serverId } ?: return
            val kind = if (task.upload) "chunk" else "download"
            val json = org.json.JSONObject().put("state", state).put("attempt", task.attempts)
            if (state != "done") json.put("cause", task.failureCategory ?: "other")
            val request = okhttp3.Request.Builder().url(server.baseUrl() + "/api/transfers/$kind/${UUID.fromString(task.id)}/outcome")
                .header("Authorization", "Bearer ${server.token}").post(json.toString().toRequestBody("application/json".toMediaType())).build()
            val call = transferClient(server).newCall(request)
            call.timeout().timeout(3, TimeUnit.SECONDS)
            call.execute().close()
        } catch (_: Exception) {
            // 保留手机队列结果，下次手动查询时补报。
        }
    }

    /** 用户按需查询本配对的服务端观测结果，不在进度更新时轮询。 */
    internal suspend fun serverRecord(task: Transfer): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        try {
            reportOutcome(task)
            val server = GlobalContext.get().get<LanClientStorage>().servers().firstOrNull { it.serverId == task.serverId }
                ?: return@withContext "配对不存在"
            val kind = if (task.upload) "chunk" else "download"
            val request = okhttp3.Request.Builder().url(server.baseUrl() + "/api/transfers/$kind/${UUID.fromString(task.id)}")
                .header("Authorization", "Bearer ${server.token}").build()
            transferClient(server).newCall(request).execute().use {
                if (it.code == 404) return@use "无服务端记录（尚未传输、已清理或服务端未升级）"
                if (!it.isSuccessful) return@use "查询失败：HTTP ${it.code}"
                val row = org.json.JSONObject(it.body.string())
                fun label(state: String) = when (state) {
                    "done" -> if (task.upload) "已接收" else "已发送"
                    "active", "receiving" -> "传输中"
                    "verifying" -> "校验中"
                    "waiting" -> "等待续传"
                    "cancelled" -> "已中断"
                    "client-done" -> "手机确认完成"
                    "client-failed" -> "手机报告失败"
                    "client-retry" -> "手机等待重试"
                    else -> "失败"
                }
                val total = if (row.isNull("total")) "?" else row.getLong("total").toString()
                val reason = if (row.isNull("lastError")) "" else "\n最近异常：" + row.getString("lastError")
                val history = row.optJSONArray("history")
                val events = (0 until (history?.length() ?: 0)).joinToString("\n") { i ->
                    val event = requireNotNull(history).getJSONObject(i)
                    val date = event.getString("at").take(19).replace('T', ' ')
                    val detail = if (event.isNull("reason")) "" else " · " + event.getString("reason")
                    "$date UTC · ${label(event.getString("status"))} · ${event.getLong("bytes")} B$detail"
                }
                "${label(row.getString("status"))} · ${row.getLong("bytes")} / $total B · 第 ${row.getInt("attempts")} 次$reason\n$events".trimEnd()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            "无法查询，请检查网络及配对证书"
        }
    }

    fun configure(value: TransferLimits) {
        settings.value = value
        prefs.edit {
            putInt("parallel", value.parallel)
            putInt("up", value.uploadKiB)
            putInt("down", value.downloadKiB)
        }
    }

    private fun read(): List<Transfer> = runCatching {
        journal.read().map {
            if (it.stage == Stage.Running) it.copy(stage = Stage.Queued) else it
        }
    }.getOrElse {
        readable = false
        warning.value = "传输队列无法读取，已保留临时文件，请重新启动应用"
        emptyList()
    }

    private fun save(next: List<Transfer>) {
        check(readable)
        try {
            journal.save(tasks.value, next)
        } catch (e: Exception) {
            warning.value = "无法写入传输队列，请检查存储空间"
            throw java.io.IOException("Queue transaction failed", e)
        }
        mutable.value = next
        warning.value = null
    }

    internal fun part(id: String): File = File(directory, "${UUID.fromString(id)}.part")

    private fun schedule() {
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        // 断网的局域网热点也必须能下载，不能要求公网网络验证通过。
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun recover() {
        if (!readable) return
        scope.launch {
            val ids = tasks.value.filter { it.stage != Stage.Done }.map { it.id }.toSet()
            directory.listFiles()?.filter { it.extension == "part" && it.nameWithoutExtension !in ids }?.forEach { it.delete() }
            if (tasks.value.any { it.active }) schedule()
        }
    }

    fun enqueue(serverId: String, items: List<FileItem>, zip: Boolean, destination: String?, tree: Boolean) {
        val batches = if (zip && items.isNotEmpty()) listOf(items) else items.filterNot { it.isFolder }.map { listOf(it) }
        if (batches.isEmpty()) return
        scope.launch {
            synchronized(this@DownloadQueue) {
                val additions = batches.map { group ->
                    Transfer(UUID.randomUUID().toString(), serverId, group, zip, destination, tree,
                        total = if (zip) -1L else group.single().size)
                }
                save(tasks.value + additions)
            }
            schedule()
        }
    }

    /** 直接持有系统选择器返回的文件，不在缓存中复制整份文件。 */
    fun enqueueUploads(serverId: String, rootId: String, path: String, uris: List<Uri>) {
        val resolver = context.contentResolver
        val selected = uris.distinct()
        selected.forEach { uri ->
            runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        scope.launch {
            val additions = selected.map { uri ->
                var name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
                var size = -1L
                val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
                runCatching {
                    resolver.query(uri, columns, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val n = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val s = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (n >= 0) name = cursor.getString(n) ?: name
                            if (s >= 0 && !cursor.isNull(s)) size = cursor.getLong(s)
                        }
                    }
                }
                val item = FileItem(rootId, name.ifBlank { "upload.bin" }, path, size = size)
                Transfer(UUID.randomUUID().toString(), serverId, listOf(item), total = size,
                    upload = true, sourceUri = uri.toString(), message = "等待上传")
            }
            synchronized(this@DownloadQueue) { save(tasks.value + additions) }
            schedule()
        }
    }

    fun enqueueFolder(server: String, root: String, destination: String, tree: Uri) {
        scope.launch {
            try {
                // 部分文档提供方只授予本次访问。任务可以先执行；重启后若授权失效，逐项报错。
                runCatching { context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                val additions = FolderUploads.scan(context.contentResolver, tree, server, root, destination)
                synchronized(this@DownloadQueue) { save(tasks.value + additions) }
                schedule()
            } catch (e: Exception) {
                synchronized(this@DownloadQueue) { releaseGrant(tree.toString()) }
                warning.value = e.message ?: "无法读取所选文件夹"
            }
        }
    }

    private fun releaseSource(item: Transfer) {
        releaseGrant(item.sourceTree ?: item.sourceUri ?: return)
    }

    private fun releaseGrant(source: String) {
        if (tasks.value.any { (it.sourceTree ?: it.sourceUri) == source }) return
        runCatching {
            context.contentResolver.releasePersistableUriPermission(source.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun control(id: String, action: String, finished: () -> Unit = {}) {
        scope.launch {
            try {
                change(id, action)
            } finally {
                finished()
            }
        }
    }

    @Synchronized
    private fun change(id: String, action: String) {
        val list = tasks.value
        val item = list.firstOrNull { it.id == id } ?: return
        when (action) {
            RESUME -> if (item.stage == Stage.Paused || item.stage == Stage.Failed) {
                replace(item.copy(stage = Stage.Queued, message = "", failures = 0))
                schedule()
            }
            PAUSE, REMOVE -> {
                if (item.stage == Stage.Done && action == PAUSE) return
                if (action == REMOVE) save(list.filterNot { it.id == id })
                else replace(item.copy(stage = Stage.Paused, message = "已暂停"))
                calls[id]?.cancel()
                if (action == REMOVE && item.upload && item.stage != Stage.Done) {
                    releaseSource(item)
                    // 离线取消时远端未完成的片段会由服务端自动过期清理。
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            val storage = GlobalContext.get().get<LanClientStorage>()
                            val server = storage.servers().first { it.serverId == item.serverId }
                            UploadEngine(transferClient(server), server).cancel(item)
                        }
                    }
                } else if (action == REMOVE) part(id).delete()
            }
        }
    }

    private fun replace(item: Transfer) {
        check(readable)
        try { journal.checkpoint(item) } catch (e: Exception) {
            warning.value = "无法写入传输队列，请检查存储空间"
            throw java.io.IOException("Queue checkpoint failed", e)
        }
        mutable.value = tasks.value.map { if (it.id == item.id) item else it }
        warning.value = null
    }

    internal suspend fun deleteLocalCopy(task: Transfer): Boolean = withContext(Dispatchers.IO) {
        if (tasks.value.none { it == task } || !deletePublishedCopy(context, task)) return@withContext false
        synchronized(this@DownloadQueue) {
            if (tasks.value.any { it == task }) {
                replace(task.copy(output = null, localPath = null, localRevision = null, message = "本地副本已删除"))
            }
        }
        true
    }

    internal fun clearFinished(ids: Set<String>) {
        scope.launch {
            synchronized(this@DownloadQueue) {
                save(tasks.value.filterNot { it.id in ids && it.stage == Stage.Done })
            }
        }
    }

    /** 按点击时的 ID 和锁内的最新状态操作，整批只写一次日志、唤醒一次后台任务。 */
    internal fun controlBatch(ids: Set<String>, action: QueueAction) {
        if (ids.isEmpty()) return
        scope.launch {
            synchronized(this@DownloadQueue) {
                val list = tasks.value
                val affected = list.filter { it.id in ids && action.accepts(it) }.mapTo(hashSetOf()) { it.id }
                if (affected.isEmpty()) return@synchronized
                save(list.map { if (it.id in affected) action.apply(it) else it })
                if (action == QueueAction.Pause) affected.forEach { calls[it]?.cancel() } else schedule()
            }
        }
    }

    @Synchronized
    internal fun claim(deferred: Set<String>): Transfer? {
        if (calls.size >= limits.value.parallel) return null
        // 两次“另存为”若指向同一个文档，必须串行写入；目录选择器会创建独立文档。
        val busyTargets = tasks.value.filter { it.id in calls && !it.tree }.mapNotNull { it.destination }.toSet()
        val item = tasks.value.firstOrNull {
            it.active && it.id !in calls && it.id !in deferred && (it.tree || it.destination !in busyTargets)
        } ?: return null
        val running = item.copy(stage = Stage.Running, attempts = item.attempts + 1, message = "正在连接")
        replace(running)
        calls[item.id] = null
        return running
    }

    @Synchronized
    internal fun running(id: String): Transfer {
        return tasks.value.firstOrNull { it.id == id && it.stage == Stage.Running } ?: throw InterruptedTask()
    }

    @Synchronized
    internal fun register(id: String, request: Call) {
        running(id)
        calls[id] = request
    }

    @Synchronized
    internal fun update(item: Transfer, persist: Boolean = true) {
        running(item.id)
        if (persist) replace(item) else mutable.value = tasks.value.map { if (it.id == item.id) item else it }
    }

    @Synchronized
    internal fun release(id: String) {
        calls.remove(id)
        val item = tasks.value.firstOrNull { it.id == id }
        if (item == null || item.stage == Stage.Done) {
            part(id).delete()
        } else if (item.stage == Stage.Paused && !item.upload) {
            // 通知每半秒更新一次，暂停后以实际写入长度为准。
            replace(item.copy(bytes = part(id).length()))
        }
    }

    @Synchronized
    internal fun complete(item: Transfer) {
        val previous = running(item.id)
        val updated = tasks.value.filterNot { it.id == item.id } + item.copy(finishedAt = System.currentTimeMillis())
        val keep = updated.filter { it.stage == Stage.Done }.takeLast(500).map { it.id }.toSet()
        save(updated.filter { it.stage != Stage.Done || it.id in keep })
        releaseSource(previous)
    }

    companion object {
        private const val WORK = "lanfile-queue"
        const val PAUSE = "pause"
        const val RESUME = "resume"
        const val REMOVE = "remove"
    }
}
