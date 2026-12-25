package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNavigationTest {
    private val server = PairedServer("demo", "demo", "localhost", 5443,
        baseUrl = "https://localhost:5443", token = "test")

    @Test
    fun expiredSessionKeepsOtherServerAndRenewedPairing() {
        val other = server.copy(serverId = "other", token = "other-token")
        val item = FileItem("root", "v.txt", "/v.txt", etag = "old")
        val task = DownloadTask("a", server.serverId, "a", listOf(item), DownloadTaskKind.Files)
        val second = task.copy(id = "b", serverId = other.serverId)
        val state = LanClientUiState(servers = listOf(server, other), selectedServerId = other.serverId,
            files = listOf(item), selectedFileKeys = setOf(item.fileKey()), filePage = 2,
            downloadQueue = listOf(task, second))
        assertEquals(state, state.withoutSession(server.copy(token = "obsolete"), "expired"))
        val remaining = state.withoutSession(server, "expired")
        assertEquals(other, remaining.selectedServer)
        assertEquals(2, remaining.filePage)
        assertEquals(listOf(item), remaining.selectedItems)
        assertEquals(DownloadTaskStatus.Failed, remaining.downloadQueue.first().status)
        assertEquals(second, remaining.downloadQueue.last())
        assertTrue(state.copy(files = listOf(item.copy(etag = "new"))).selectedItems.isEmpty())
        assertTrue(state.withoutSession(other, "expired").files.isEmpty())
    }

    @Test
    fun mutationRequestsCarryListingVersionAndDecodeFailures() = runBlocking {
        val item = FileItem("root", "v.txt", "/v.txt", etag = "5-42")
        val engine = MockEngine { request ->
            val json = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
            assertTrue(json.contains("\"etag\":\"5-42\""))
            respond("""{"results":[{"rootId":"root","path":"/v.txt","status":"failed"}]}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = HttpClient(engine) { install(ContentNegotiation) { json() } }
        try {
            val api = LanFileServerApi(client, Json)
            assertEquals("failed", api.deleteFiles(server, listOf(item)).results.single().status)
            api.renameFile(server, item, "b.txt")
            assertEquals(2, engine.requestHistory.size)
        } finally {
            client.close()
            engine.close()
        }
    }

    @Test
    fun backRestoresParentPageAndStopsAtServerRoot() {
        val root = LanClientUiState(servers = listOf(server), selectedServerId = server.serverId,
            pageSize = 20, filePage = 2, pageCount = 3)
        assertFalse(root.canGoBack)
        assertTrue(root.hasNextPage && root.hasPreviousPage)
        val first = root.enteringFolder(root.breadcrumbs + Breadcrumb("share", "r", "/", parentPage = 2))
        val child = first.enteringFolder(first.breadcrumbs + Breadcrumb("more", "r", "/more", parentPage = 5))
            .copy(selectedFileKeys = setOf("selected"), files = listOf(FileItem(name = "test")))
        assertTrue(child.canGoBack)
        val back = child.parentFolder(1)
        assertEquals(5, back.filePage)
        assertEquals("r", back.currentRootId)
        assertTrue(back.selectedItems.isEmpty() && back.selectedFileKeys.isEmpty() && back.files.isEmpty())
        assertEquals(2, child.parentFolder(0).filePage)
        assertFalse(back.parentFolder(0).canGoBack)
        assertEquals(root, root.parentFolder(-1))
        assertEquals(1, child.copy(pageSize = 0).parentFolder(1).filePage)
    }

    @Test
    fun listAndPageRequestsKeepSortingAndRecoverAfterLastPageDeletion() = runBlocking {
        val requests = mutableListOf<String?>()
        val engine = MockEngine { request ->
            val params = request.url.parameters
            assertEquals("/api/files", request.url.encodedPath)
            assertEquals("Bearer test", request.headers[HttpHeaders.Authorization])
            assertEquals("modified", params["sort"])
            assertEquals("desc", params["direction"])
            val number = params["page"]
            requests += number
            val body = if (number == null) {
                assertNull(params["paged"])
                assertNull(params["pageSize"])
                assertNull(params["rootId"])
                """[{"name":"share","type":"folder"}]"""
            } else {
                assertEquals("true", params["paged"])
                assertEquals("20", params["pageSize"])
                assertEquals("r", params["rootId"])
                assertEquals("/a b", params["path"])
                val items = if (number == "2") """[{"name":"last"}]""" else "[]"
                """{"items":$items,"page":$number,"pageSize":20,"total":21,"totalPages":2}"""
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val format = Json { ignoreUnknownKeys = true }
        val client = HttpClient(engine) { install(ContentNegotiation) { json(format) } }
        try {
            val api = LanFileServerApi(client, format)
            val roots = api.listPage(server, null, "/", FileSortKey.Modified, SortDirection.Desc, 1, 0)
            assertEquals(1, roots.total)
            assertTrue(roots.items.single().isFolder)
            val last = api.listPage(server, "r", "/a b", FileSortKey.Modified, SortDirection.Desc, 3, 20)
            assertEquals(2, last.page)
            assertEquals(21, last.total)
            assertEquals("last", last.items.single().name)
            assertEquals(listOf(null, "3", "2"), requests)
        } finally {
            client.close()
            engine.close()
        }
    }
}
