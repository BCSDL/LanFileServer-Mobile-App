package com.jetbrains.kmpapp.downloads

import com.jetbrains.kmpapp.data.FileItem
import com.jetbrains.kmpapp.data.LanApiException
import com.jetbrains.kmpapp.data.PairedServer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class TransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = PairedServer("demo", "demo", "127.0.0.1", 5443, baseUrl = "https://127.0.0.1:5443", token = "test")
    private val item = FileItem("root", "test file", "/a + #中", size = 6)
    private val task = Transfer("id", "demo", listOf(item), total = 6, tag = "\"v1\"")
    private val requests = mutableListOf<Request>()

    @Test fun queueFiltersIntersectDirectionAndState() {
        val rows = Stage.entries.flatMap { stage -> listOf(false, true).map { task.copy(stage = stage, upload = it) } }
        assertEquals(10, rows.count { it.matches(QueueDirection.All, QueueStatus.All) })
        assertEquals(listOf(Stage.Queued, Stage.Running), rows.filter {
            it.matches(QueueDirection.Up, QueueStatus.Active)
        }.map { assertTrue(it.upload); it.stage })
        assertEquals(listOf(task.copy(stage = Stage.Failed)), rows.filter {
            it.matches(QueueDirection.Down, QueueStatus.Failed)
        })
    }

    @Test fun queueActionsRecheckStateAndKeepCheckpoints() {
        val running = task.copy(stage = Stage.Running, bytes = 3, sourceHash = "digest", failures = 2)
        val paused = QueueAction.Pause.apply(running)
        assertEquals(running.copy(stage = Stage.Paused, message = "已暂停"), paused)
        assertEquals(running.copy(stage = Stage.Queued, failures = 0), QueueAction.Resume.apply(paused))
        assertEquals(paused, QueueAction.Retry.apply(paused))
        assertEquals(running.copy(stage = Stage.Queued, failures = 0), QueueAction.Retry.apply(running.copy(stage = Stage.Failed)))
        val finished = running.copy(stage = Stage.Done)
        QueueAction.entries.forEach { assertEquals(finished, it.apply(finished)) }
    }
    private val part by lazy { temp.newFile().apply { writeText("abc") } }

    private fun response(request: Request, status: Int, data: String = "", tag: String = "\"v1\""): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("test")
            .header("ETag", tag).header("Content-Length", if (request.method == "HEAD") "6" else data.length.toString())
            .apply { if (status == 206) header("Content-Range", "bytes 3-5/6") }
            .body(data.toResponseBody()).build()

    private fun run(input: Transfer = task, reply: (Request) -> Response): Long {
        val client = OkHttpClient.Builder().addInterceptor {
            requests += it.request()
            val approval = it.request().url.encodedPath == "/api/download-requests"
            assertEquals(if (approval) null else input.id, it.request().header("X-Transfer-Id"))
            reply(it.request())
        }.build()
        return TransferEngine(client, server).fetch(input, part, {}, {}, {})
    }

    @Test fun approvedResumeRequiresTicketForBothHeadAndGet() {
        val limited = task.copy(items = listOf(item.copy(rights = item.rights.copy(requireApproval = true))))
        val size = run(limited) { req ->
            assertEquals(item.path, req.url.queryParameter("path"))
            val header = req.header("X-LFS-Approval")
            if (requests.size == 1) {
                assertEquals("/api/download-requests", req.url.encodedPath)
                assertEquals(null, header)
                response(req, 202).newBuilder().header("X-LFS-Approval", "ticket").build()
            } else {
                assertEquals("ticket", header)
                when (req.method) {
                    "POST" -> response(req, 204)
                    "HEAD" -> response(req, 200)
                    else -> response(req, 206, "def")
                }
            }
        }
        assertEquals(listOf("POST", "POST", "HEAD", "GET"), requests.map { it.method })
        assertEquals(6L, size)
    }

    @Test fun resumeChecksDiskLengthAndEncodedPath() {
        val size = run {
            assertEquals(item.path, it.url.queryParameter("path"))
            if (it.method == "HEAD") response(it, 200) else {
                assertEquals("bytes=3-", it.header("Range"))
                assertEquals(task.tag, it.header("If-Range"))
                response(it, 206, "def")
            }
        }
        assertEquals(6L, size)
        assertEquals("abcdef", part.readText())
    }

    @Test fun legacyServerAndIgnoredRangeTruncateOldData() {
        run { if (it.method == "HEAD") response(it, 405) else response(it, 200, "new") }
        assertEquals("new", part.readText())
    }

    @Test fun changedVersionRestartsWithoutRange() {
        run {
            assertEquals(null, it.header("Range"))
            response(it, 200, "123456", "\"v2\"")
        }
        assertEquals("123456", part.readText())
    }

    @Test fun unsatisfiableRangeFallsBackExactlyOnce() {
        run {
            when {
                it.method == "HEAD" -> response(it, 200)
                it.header("Range") != null -> response(it, 416)
                else -> response(it, 200, "second")
            }
        }
        assertEquals(3, requests.size)
        assertEquals("second", part.readText())
    }

    @Test fun deniedPreflightDoesNotPublishCompleteCache() {
        part.writeText("abcdef")
        val error = assertThrows(LanApiException::class.java) { run { response(it, 403) } }
        assertEquals(403, error.statusCode)
        assertEquals("HEAD", requests.single().method)
    }

    @Test fun finishedPartOnlyNeedsRevalidation() {
        part.writeText("abcdef")
        assertEquals(6L, run { response(it, 200) })
        assertEquals("HEAD", requests.single().method)
    }

    private fun advertised(request: Request, status: Int = 200, body: String = "") =
        response(request, status, body).newBuilder().header("X-LFS-Verify", "sha256").build()

    @Test fun verifyIncludesResumedPrefixAndDoesNotForwardRange() {
        assertEquals(6L, run {
            assertEquals(item.path, it.url.queryParameter("path"))
            when (it.method) {
                "HEAD" -> advertised(it)
                "GET" -> advertised(it, 206, "def")
                else -> {
                    assertEquals("/api/download/verify", it.url.encodedPath)
                    assertEquals(null, it.header("Range"))
                    assertEquals(task.tag, it.header("If-Match"))
                    assertEquals("bef57ec7f53a6d40beb640a780a639c83bc29ac8a9816f1fc6c5c6dcd93c4721", it.header("X-Content-SHA256"))
                    response(it, 204)
                }
            }
        })
        assertEquals(listOf("HEAD", "GET", "POST"), requests.map { it.method })
    }

    @Test fun completeCacheRetriesWithoutDownloadingUnlessBytesAreInvalid() {
        for (code in listOf(503, 403, 200, 422, 412)) {
            part.writeText("abcdeX")
            val error = assertThrows(LanApiException::class.java) {
                run { if (it.method == "HEAD") advertised(it) else response(it, code) }
            }
            assertEquals(code, error.statusCode)
            assertEquals(if (code == 422 || code == 412) 0L else 6L, part.length())
        }
    }

    @Test fun interruptedVerifiedTaskCannotDowngradeToLegacyOnResume() {
        part.writeText("abcdef")
        assertThrows(IOException::class.java) { run(task.copy(verifyDownload = true)) { response(it, 200) } }
    }

    @Test fun zipNeverAppends() {
        run(task.copy(zip = true)) {
            assertEquals("POST", it.method)
            assertEquals(null, it.header("Range"))
            response(it, 200, "zip")
        }
        assertEquals("zip", part.readText())
        assertFalse(responsePlan(task.copy(zip = true), 0, 200, -1, task.tag, null).append)
    }

    private fun upload(
        saved: Transfer, data: String, checkpoint: (Transfer) -> Unit = {},
        reply: (Request) -> String,
    ): Transfer {
        val client = OkHttpClient.Builder().addInterceptor {
            requests += it.request()
            response(it.request(), 200, reply(it.request()))
        }.build()
        return UploadEngine(client, server).send(saved, { data.byteInputStream() }, {}, {}) { value, persist ->
            if (persist) checkpoint(value)
        }
    }

    private fun ack(offset: Long, done: Boolean = false) =
        """{"offset":$offset,"chunkBytes":4,"done":$done}"""

    @Test fun uploadResumesFromServerAfterLostResponse() {
        var saved = task.copy(upload = true, tag = null)
        assertThrows(IOException::class.java) {
            upload(saved, "abcdef", { saved = it }) {
                if (it.method == "PUT") throw IOException("lost response")
                ack(0)
            }
        }
        assertEquals(0L, saved.bytes)
        assertEquals(64, saved.sourceHash!!.length)
        val result = upload(saved, "abcdef") {
            when {
                it.method == "PUT" -> {
                    assertEquals("4", it.header("Upload-Offset"))
                    assertEquals(2L, it.body!!.contentLength())
                    assertEquals(64, it.header("X-Content-SHA256")!!.length)
                    ack(6)
                }
                it.url.encodedPath.endsWith("complete") -> {
                    assertEquals(saved.sourceHash, it.header("X-Content-SHA256"))
                    ack(6, true)
                }
                else -> ack(4)
            }
        }
        assertEquals(Stage.Done, result.stage)
        assertEquals(6L, result.bytes)
        assertEquals(null, result.sourceUri)
    }

    @Test fun uploadHandlesEmptyAndAlreadyCompletedTasks() {
        val empty = task.copy(upload = true, total = 0)
        assertEquals(Stage.Done, upload(empty, "") { ack(0, it.url.encodedPath.endsWith("complete")) }.stage)
        assertEquals(2, requests.size)
        assertEquals(Stage.Done, upload(empty, "") { ack(0, true) }.stage)
        assertEquals(3, requests.size)
        assertTrue(requests.none { it.method == "PUT" })
    }

    @Test fun uploadRejectsInvalidAckAndChangedSource() {
        assertThrows(SourceChanged::class.java) { upload(task, "too long") { ack(0) } }
        assertTrue(requests.isEmpty())
        assertThrows(IOException::class.java) { upload(task, "abcdef") { ack(9) } }
        assertThrows(IOException::class.java) { upload(task, "abcdef") { ack(0) } }
        assertFalse(requests.any { it.url.encodedPath.endsWith("complete") })
    }

    @Test fun pinnedConnectionNeverUsesPlainHttp() {
        val pinned = server.copy(baseUrl = "http://localhost:5000", certificateFingerprint = "c".repeat(64))
        assertThrows(IllegalArgumentException::class.java) { transferClient(pinned.copy(certificateFingerprint = "")) }
        assertThrows(IllegalArgumentException::class.java) { transferClient(pinned) }
        assertThrows(IllegalArgumentException::class.java) {
            transferClient(server.copy(baseUrl = "https://localhost", certificateFingerprint = "invalid"))
        }
    }

    @Test fun rejectWrongRangeOrValidator() {
        val range = "bytes 3-5/6"
        assertTrue(responsePlan(task, 3, 206, 3, task.tag, range).append)
        for (header in listOf(null, "bytes 0-2/6", "bytes 3-4/6", "bytes 3-5/7")) {
            assertThrows(IOException::class.java) { responsePlan(task, 3, 206, 3, task.tag, header) }
        }
        for (tag in listOf(null, "W/\"v1\"", "\"v2\"")) {
            assertThrows(IOException::class.java) { responsePlan(task, 3, 206, 3, tag, range) }
        }
        assertThrows(IOException::class.java) { responsePlan(task, 3, 206, 2, task.tag, range) }
    }
}
