package com.jetbrains.kmpapp.downloads

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.net.toUri
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.jetbrains.kmpapp.LanFileServerApp
import com.jetbrains.kmpapp.MainActivity
import com.jetbrains.kmpapp.data.LanApiException
import com.jetbrains.kmpapp.data.LanClientStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.IOException
import javax.net.ssl.SSLException

class TransferReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        val action = intent.action ?: return
        val pending = goAsync()
        (context.applicationContext as LanFileServerApp).downloads.control(id, action) { pending.finish() }
    }
}

class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params), KoinComponent {
    private val storage: LanClientStorage by inject()
    private val queue get() = (applicationContext as LanFileServerApp).downloads
    private val alerts = DownloadAlerts(context)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            serial.withLock { drain() }
        } catch (_: IOException) {
            // 队列日志本身无法写入时不要继续发布文件。
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    /** WorkManager 管理一个前台服务；各通道只领取未被其他通道占用的任务。 */
    private suspend fun drain(): Result = coroutineScope {
        val deferred = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        coroutineScope { repeat(4) { launch(Dispatchers.IO) { lane(deferred) } } }
        if (deferred.isEmpty()) Result.success() else Result.retry()
    }

    private suspend fun lane(deferred: MutableSet<String>) {
        while (true) {
            val job = currentCoroutineContext()
            job.ensureActive()
            val task = queue.claim(deferred)
            if (task == null) {
                if (queue.tasks.value.none { it.stage == Stage.Running }) return
                delay(160)
                continue
            }
            val file = queue.part(task.id)
            try {
                setForeground(alerts.foreground())
                alerts.progress(task)
                val server = storage.servers().firstOrNull { it.serverId == task.serverId }
                    ?: throw LanApiException(401, "请重新配对")
                val client = transferClient(server)
                var tick = 0L
                if (task.upload) {
                    val result = UploadEngine(client, server, queue.up).send(task, {
                        val uri = requireNotNull(task.sourceUri).toUri()
                        applicationContext.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
                    }, { queue.register(task.id, it) }, {
                        job.ensureActive()
                        queue.running(task.id)
                    }) { progress, persist ->
                        queue.update(progress, persist)
                        val now = SystemClock.elapsedRealtime()
                        if (persist || now - tick >= 500) {
                            alerts.progress(progress)
                            tick = now
                        }
                    }
                    queue.complete(result)
                    queue.reportOutcome(result)
                    alerts.finished(task, "上传完成")
                    continue
                }
                var current: Transfer = task
                val engine = TransferEngine(client, server, queue.down) { size ->
                    job.ensureActive()
                    current = current.copy(bytes = size, total = size, message = "正在校验")
                    queue.update(current)
                    alerts.progress(current)
                }
                val size = engine.fetch(task, file, { queue.register(task.id, it) }, { started ->
                    current = started.copy(message = if (task.zip) "正在打包下载" else "下载中")
                    queue.update(current)
                }) { bytes ->
                    job.ensureActive()
                    val now = SystemClock.elapsedRealtime()
                    if (now - tick >= 500) {
                        current = current.copy(bytes = bytes)
                        queue.update(current, persist = false)
                        alerts.progress(current)
                        tick = now
                    }
                }
                current = current.copy(bytes = size, total = size, message = "正在保存")
                queue.update(current)
                val result = publish(applicationContext, file, current) {
                    job.ensureActive()
                    queue.running(task.id)
                }
                val saved = current.copy(stage = Stage.Done, message = "已保存",
                    output = result.contentUri, localPath = result.localPath, localRevision = result.localRevision)
                queue.complete(saved)
                queue.reportOutcome(saved)
                alerts.finished(task, "下载完成")
            } catch (e: CancellationException) {
                throw e
            } catch (_: InterruptedTask) {
                // 用户已暂停或移除任务。
            } catch (e: Exception) {
                job.ensureActive()
                val latest = queue.tasks.value.firstOrNull { it.id == task.id && it.stage == Stage.Running } ?: continue
                val code = (e as? LanApiException)?.statusCode
                val retry = (e is IOException && e !is SSLException && e !is java.io.FileNotFoundException ||
                    (!task.upload && code == 422) || code in listOf(408, 429, 500, 502, 503, 504)) &&
                    latest.failures < 3
                val reason = when {
                    code == 401 -> "配对已失效，请重新配对后重试"
                    task.upload && code == 403 -> "无上传权限，请检查共享目录授权"
                    task.upload && code == 404 -> "上传目录或会话不可用，请检查服务端版本"
                    task.upload && code == 409 -> "目标已存在或续传位置冲突，请检查后重试"
                    task.upload && code == 413 -> "文件超过服务端上传限制"
                    task.upload && code == 507 -> "服务器磁盘可用空间不足，释放空间后重试"
                    task.upload && (code == 422 || e is SourceChanged) -> "源文件已改变或校验失败，请取消后重新选择"
                    task.upload && (e is SecurityException || e is java.io.FileNotFoundException) -> "无法读取源文件，请重新选择"
                    code == 403 -> "无权下载该文件"
                    code == 422 -> "下载校验失败，已清空损坏的暂存文件"
                    code == 412 -> "源文件已变更，请刷新后重试"
                    code == 404 -> "找不到文件，请刷新目录"
                    e is SSLException -> "服务器证书校验失败"
                    e is IllegalArgumentException -> "配对地址或证书信息无效，请检查 HTTPS 配置"
                    e is SecurityException -> "没有保存权限，请重新选择位置"
                    code != null -> "服务器返回 $code"
                    e is java.net.SocketTimeoutException -> "网络请求超时"
                    e is java.net.ConnectException -> "无法连接服务器"
                    !task.upload && latest.message == "正在保存" -> "手机保存文件失败，请检查目标目录和可用空间"
                    e is IOException -> "传输中断，请检查网络和可用空间"
                    else -> "传输未完成，请重试"
                }
                try {
                    val message = if (retry) "$reason，等待自动重试（${latest.failures + 1}/3）" else reason
                    val category = when {
                        e is SSLException -> "certificate"
                        code == 401 || code == 403 || e is SecurityException -> "permission"
                        task.upload && (e is java.io.FileNotFoundException || e is SourceChanged || code == 422) -> "source"
                        code == 422 -> "integrity"
                        code == 412 -> "source"
                        code != null -> "server"
                        !task.upload && latest.message == "正在保存" -> "storage"
                        e is IOException -> "network"
                        else -> "other"
                    }
                    val failed = latest.copy(stage = if (retry) Stage.Queued else Stage.Failed, message = message, failureCategory = category,
                        lastError = reason, lastErrorAt = System.currentTimeMillis(),
                        bytes = if (task.upload) latest.bytes else file.length(), failures = latest.failures + 1)
                    queue.update(failed)
                    queue.reportOutcome(failed)
                } catch (_: InterruptedTask) {
                    continue
                }
                if (retry) {
                    deferred += task.id
                    continue
                }
                alerts.finished(task, reason)
            } finally {
                alerts.removeProgress(task)
                queue.release(task.id)
            }
        }
    }

    private companion object { val serial = Mutex() }
}

private class DownloadAlerts(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .setAction("com.jetbrains.kmpapp.DOWNLOADS"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    init {
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "后台传输", NotificationManager.IMPORTANCE_LOW))
            manager.createNotificationChannel(NotificationChannel(RESULTS, "传输结果", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private fun action(task: Transfer, type: String) = PendingIntent.getBroadcast(
        context, task.id.hashCode(), Intent(context, TransferReceiver::class.java).setAction(type).putExtra("id", task.id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun ongoing(task: Transfer): android.app.Notification {
        val percent = if (task.total > 0) (100.0 * task.bytes / task.total).toInt().coerceIn(0, 100) else 0
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(if (task.upload) android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download)
            .setContentTitle((if (task.upload) "上传 · " else "下载 · ") + task.name)
            .setContentText(if (task.total > 0) "$percent% · ${task.message}" else task.message)
            .setProgress(100, percent, task.total <= 0)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true).setOngoing(true).setContentIntent(open)
            .addAction(android.R.drawable.ic_media_pause, "暂停", action(task, DownloadQueue.PAUSE))
            .addAction(android.R.drawable.ic_delete, "取消", action(task, DownloadQueue.REMOVE))
            .build()
    }

    fun foreground() = ForegroundInfo(ONGOING, NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("后台传输")
        .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true).build(),
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)

    fun removeProgress(task: Transfer) = manager.cancel(task.id, ONGOING)

    fun progress(task: Transfer) {
        if (Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            manager.notify(task.id, ONGOING, ongoing(task))
        }
    }

    fun finished(task: Transfer, status: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val result = NotificationCompat.Builder(context, RESULTS)
            .setSmallIcon(when (status) {
                "下载完成" -> android.R.drawable.stat_sys_download_done
                "上传完成" -> android.R.drawable.stat_sys_upload_done
                else -> android.R.drawable.stat_notify_error
            })
            .setContentTitle(status).setContentText(task.name).setContentIntent(open).setAutoCancel(true).build()
        manager.notify(task.id, 1, result)
    }

    companion object {
        const val ONGOING = 7081
        const val CHANNEL = "lan_active"
        const val RESULTS = "lan_file_server_downloads"
    }
}
