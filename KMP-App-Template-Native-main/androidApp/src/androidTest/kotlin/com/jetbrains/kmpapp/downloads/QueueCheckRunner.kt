package com.jetbrains.kmpapp.downloads

import android.app.Activity
import android.app.Instrumentation
import android.content.ContextWrapper
import android.os.Bundle
import com.jetbrains.kmpapp.data.KeyValueStore
import com.jetbrains.kmpapp.data.secureLanClient
import com.jetbrains.kmpapp.data.FileItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import io.ktor.client.request.get

/** 真机回归仅允许独立包；后台调度器看不到此测试使用的临时队列。 */
class QueueCheckRunner : Instrumentation() {
    private var expectedPin: String? = null
    private var lab: String? = null
    private var scan: String? = null
    private var integrity = false
    private var media: String? = null
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        expectedPin = arguments?.getString("testTlsPin")
        lab = arguments?.getString("lab")
        scan = arguments?.getString("scan")
        integrity = arguments?.getString("integrity") == "server"
        media = arguments?.getString("media")
        start()
    }

    private val rotation = RotationCheck()

    override fun callActivityOnCreate(activity: Activity, icicle: Bundle?) {
        super.callActivityOnCreate(activity, icicle)
        if (media in listOf("rotation", "lock", "picture") && activity is com.jetbrains.kmpapp.MainActivity) {
            rotation.show(activity, requireNotNull(expectedPin), media == "picture")
        }
    }

    override fun onStart() {
        val report = Bundle()
        try {
            check(targetContext.packageName == "com.jetbrains.kmpapp.queuecheck")
            lab?.let { mode ->
                waitForIdleSync()
                report.putString("stream", when (mode) {
                    "local-delete" -> checkLocalDeletion(targetContext)
                    "local-ui" -> checkLocalDeletion(targetContext, prepareUi = true)
                    else -> checkLab(targetContext, mode, scan)
                })
                finish(Activity.RESULT_OK, report)
                return
            }
            if (integrity) {
                checkIntegrity(requireNotNull(expectedPin))
                report.putString("stream", "PASS: interrupted resume, mismatch rejected, retry and shared stream")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (media == "split") {
                report.putString("stream", checkSeparatedTracks(requireNotNull(expectedPin)))
                finish(Activity.RESULT_OK, report)
                return
            }
            if (media in listOf("true", "rotation", "lock", "picture")) {
                val summary = if (media == "true") checkMedia(requireNotNull(expectedPin))
                    else rotation.run(this, media == "lock", media == "picture")
                report.putString("stream", summary)
                finish(Activity.RESULT_OK, report)
                return
            }
            val sandbox = File(targetContext.cacheDir, UUID.randomUUID().toString())
            val context = object : ContextWrapper(targetContext) {
                override fun getNoBackupFilesDir() = sandbox
            }
            try {
                val f = FileItem("test", "generated.bin", "/", size = 256)
                fun row(stage: Stage, upload: Boolean = false) =
                    Transfer(UUID.randomUUID().toString(), "test", listOf(f), stage = stage, bytes = 32, total = 256, upload = upload)
                val a = row(Stage.Queued)
                val b = row(Stage.Queued)
                val up = row(Stage.Queued, true)
                val failed = row(Stage.Failed)
                val done = row(Stage.Done)
                val keep = row(Stage.Done, true)
                val journal = File(sandbox, "transfers/queue.json")
                check(journal.parentFile!!.mkdirs())
                journal.writeText(Json.encodeToString(listOf(a, b, up, failed, done, keep)))
                val queue = DownloadQueue(context)
                check(queue.claim(emptySet())?.id == a.id)
                val ids = setOf(a.id, b.id, done.id)
                runBlocking {
                    withTimeout(10000) {
                        queue.controlBatch(ids, QueueAction.Pause)
                        queue.tasks.first { rows -> rows.count { it.stage == Stage.Paused } == 2 }
                        check(queue.tasks.value.single { it.id == up.id } == up)
                        queue.release(a.id)
                        queue.controlBatch(ids, QueueAction.Resume)
                        queue.tasks.first { rows -> rows.filter { it.id in setOf(a.id, b.id) }.all { it.stage == Stage.Queued } }
                        queue.controlBatch(setOf(failed.id, keep.id), QueueAction.Retry)
                        queue.tasks.first { rows -> rows.single { it.id == failed.id }.stage == Stage.Queued }
                        queue.clearFinished(setOf(done.id, a.id))
                        queue.tasks.first { rows -> rows.none { it.id == done.id } }
                        check(queue.tasks.value.single { it.id == keep.id } == keep)
                        check(queue.tasks.value.any { it.id == a.id })
                        check(queue.tasks.value == DownloadQueue(context).tasks.value)
                    }
                }
                testVault()
                val transport = expectedPin?.let { testTls(it); "TLS pin OK and mismatch rejected; " }.orEmpty()
                report.putString("stream", "PASS: batch controls, keystore migration; " + transport + benchmark(context, f))
            } finally {
                sandbox.deleteRecursively()
            }
            finish(Activity.RESULT_OK, report)
        } catch (error: Throwable) {
            report.putString("stream", error.stackTraceToString())
            finish(Activity.RESULT_CANCELED, report)
        }
    }

    private fun checkIntegrity(pin: String) {
        val server = com.jetbrains.kmpapp.data.PairedServer("demo", "demo", "127.0.0.1", 19847,
            baseUrl = "https://127.0.0.1:19847", certificateFingerprint = pin, token = "sample-only")
        val expected = ByteArray(1024 * 1024 + 17) { it.toByte() }
        val item = FileItem("test", "test + #中.bin", "/test + #中.bin", size = expected.size.toLong())
        val engine = TransferEngine(transferClient(server), server)
        val part = File.createTempFile("integrity-", ".part", targetContext.cacheDir)
        var row = Transfer(UUID.randomUUID().toString(), server.serverId, listOf(item))
        fun fetch(stop: Boolean = false) = engine.fetch(row, part, {}, { row = it }) {
            if (stop && it >= 32768) throw InterruptedTask()
        }
        try {
            check(runCatching { fetch(true) }.exceptionOrNull() is InterruptedTask)
            val offset = part.length()
            check(row.verifyDownload && offset in 1 until item.size)
            check(fetch() == item.size && row.bytes == offset && part.readBytes().contentEquals(expected))
            java.io.RandomAccessFile(part, "rw").use { it.writeByte(42) }
            val error = runCatching { fetch() }.exceptionOrNull()
            check((error as? com.jetbrains.kmpapp.data.LanApiException)?.statusCode == 422 && part.length() == 0L)
            check(fetch() == item.size && part.readBytes().contentEquals(expected))
            val client = transferClient(server)
            val request = okhttp3.Request.Builder().url(server.baseUrl + "/api/stream?rootId=test&path=/large.bin")
                .header("Authorization", "Bearer " + server.token).header("Range", "bytes=0-33554431").build()
            val start = System.nanoTime()
            client.newCall(request).execute().use { response ->
                check(response.code == 206)
                val chunk = ByteArray(128 * 1024)
                var total = 0L
                val input = response.body.byteStream()
                while (true) {
                    val length = input.read(chunk)
                    if (length < 0) break
                    total += length
                }
                check(total == 33554432L)
                val mbps = total * 8000L / (System.nanoTime() - start)
                sendStatus(1, Bundle().apply { putString("stream", "HTTPS over ADB: $mbps Mbps\n") })
            }
            val api = com.jetbrains.kmpapp.data.LanFileServerApi(Json, com.jetbrains.kmpapp.data.lanTransports(Json))
            runBlocking {
                check(api.downloadTo(server, listOf(item), false, part.path) == item.size)
                check(part.readBytes().contentEquals(expected))
            }
        } finally {
            part.delete()
        }
    }

    private fun testVault() {
        val prefs = targetContext.getSharedPreferences("lan_file_server_client", 0)
        val synthetic = "test-" + UUID.randomUUID()
        val sealed = File(targetContext.noBackupFilesDir, "lan-pairings.v1")
        sealed.delete()
        check(prefs.edit().putString("lan.servers", synthetic).commit())
        check(KeyValueStore().getString("lan.servers") == synthetic)
        check(!prefs.contains("lan.servers") && synthetic !in sealed.readBytes().decodeToString())
        KeyValueStore().putString("lan.servers", synthetic + "2")
        check(KeyValueStore().getString("lan.servers") == synthetic + "2")
        val bytes = sealed.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        sealed.writeBytes(bytes)
        check(runCatching { KeyValueStore().getString("lan.servers") }.isFailure)
        KeyValueStore().remove("lan.servers")
        check(runCatching { secureLanClient("http://127.0.0.1", null) }.isFailure)
    }

    private fun testTls(pin: String) {
        val origin = "https://127.0.0.1:19847"
        val clients = com.jetbrains.kmpapp.data.lanTransports(Json { ignoreUnknownKeys = true })
        val url = "$origin/api/ping"
        runBlocking {
            val good = clients(origin, pin)
            try { check(good.get(url).status.value == 200) } finally { good.close() }
            val bad = clients(origin, "0".repeat(64))
            try {
                val error = runCatching { bad.get(url) }.exceptionOrNull()
                check(generateSequence(error) { it.cause }.any { it is javax.net.ssl.SSLException })
            } finally { bad.close() }
        }
    }

    /** 固定任务、检查点数与数据规模；测实际同步持久化调用，不把网络或屏幕帧率混入结果。 */
    private fun benchmark(parent: ContextWrapper, item: FileItem): String {
        val dir = File(parent.noBackupFilesDir, "benchmark")
        val context = object : ContextWrapper(parent) { override fun getNoBackupFilesDir() = dir }
        val journal = File(dir, "transfers/queue.json")
        check(journal.parentFile!!.mkdirs())
        val rows = (0..1000).map { i ->
            val size = if (i == 0) 4L shl 30 else 4096L
            Transfer(UUID(0, i.toLong()).toString(), "bench", listOf(item.copy(name = "sample-$i.bin", size = size)),
                total = size, upload = true)
        }
        journal.writeText(Json.encodeToString(rows))
        val queue = DownloadQueue(context)
        val task = checkNotNull(queue.claim(emptySet()))
        fun update(i: Int) = queue.update(task.copy(bytes = i * 4194304L, message = "上传中"))
        repeat(5) { update(it + 1) }
        fun written() = File("/proc/self/io").useLines { lines ->
            lines.first { it.startsWith("write_bytes:") }.substringAfter(':').trim().toLong()
        }
        val before = runCatching { written() }.getOrNull()
        val samples = (6..69).map { i ->
            val t = System.nanoTime()
            update(i)
            (System.nanoTime() - t) / 1000L
        }.sorted()
        val count = before?.let { written() - it }
        check(DownloadQueue(context).tasks.value.first().bytes == 69 * 4194304L)
        return "rows=1001 samples=64 medianUs=${samples[31]} p95Us=${samples[60]} maxUs=${samples.last()} processWriteBytes=$count"
    }
}
