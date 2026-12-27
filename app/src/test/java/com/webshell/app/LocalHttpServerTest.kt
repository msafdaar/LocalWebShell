package com.webshell.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LocalHttpServerTest {

    private lateinit var tempRoot: File
    private lateinit var parentSecret: File
    private lateinit var server: LocalHttpServer

    @Before
    fun setUp() {
        val outer = Files.createTempDirectory("webshell_test_outer_").toFile()
        parentSecret = File(outer, "secret.txt").apply { writeText("TOP_SECRET") }
        tempRoot = File(outer, "site").apply { mkdirs() }

        File(tempRoot, "index.html").writeText("<h1>Hello WebShell</h1><script type=\"module\" src=\"./app.js\"></script>")
        File(tempRoot, "style.css").writeText("body { color: #38bdf8; }")
        File(tempRoot, "app.js").writeText("export const ok = true;")
        File(tempRoot, "data.json").writeText("{\"status\":\"ok\"}")

        val assets = File(tempRoot, "assets").apply { mkdirs() }
        File(assets, "my file+1.txt").writeText("plus-and-space")
        File(assets, "video.bin").writeText("0123456789ABCDEF")
        File(assets, "module.mjs").writeText("export default 42;")

        val sub = File(tempRoot, "sub").apply { mkdirs() }
        File(sub, "index.html").writeText("<h2>Subpage</h2>")

        val listingDir = File(tempRoot, "files").apply { mkdirs() }
        File(listingDir, "note.txt").writeText("hello")

        server = LocalHttpServer(
            provider = FileResourceProvider(tempRoot, "TestSite"),
            config = ServerConfig(spaFallback = false, directoryListing = true),
            preferredPort = 0
        )
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        tempRoot.parentFile?.deleteRecursively()
    }

    private fun open(path: String, method: String = "GET"): HttpURLConnection {
        val conn = URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        return conn
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
    }

    @Test
    fun servesIndexHtmlWithCorsAndNoCacheHeaders() {
        val conn = open("/")
        assertEquals(200, conn.responseCode)
        assertTrue(conn.contentType.startsWith("text/html"))
        assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
        assertTrue(conn.getHeaderField("Cache-Control").contains("no-store"))
        assertEquals("cross-origin", conn.getHeaderField("Cross-Origin-Resource-Policy"))
        assertTrue(readBody(conn).contains("Hello WebShell"))
        conn.disconnect()
    }

    @Test
    fun servesCssJsMjsAndJsonWithCorrectMimeTypes() {
        val cases = listOf(
            "/style.css" to "text/css",
            "/app.js?v=123" to "text/javascript",
            "/assets/module.mjs" to "text/javascript",
            "/data.json" to "application/json"
        )
        for ((path, expectedPrefix) in cases) {
            val conn = open(path)
            assertEquals("Expected 200 for $path", 200, conn.responseCode)
            assertTrue(
                "Expected $expectedPrefix for $path, got ${conn.contentType}",
                conn.contentType.startsWith(expectedPrefix)
            )
            assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
            conn.disconnect()
        }
    }

    @Test
    fun handlesCorsPreflightOptionsRequest() {
        val conn = open("/data.json", method = "OPTIONS")
        conn.setRequestProperty("Origin", "https://example.com")
        conn.setRequestProperty("Access-Control-Request-Method", "GET")
        assertEquals(204, conn.responseCode)
        assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
        assertNotNull(conn.getHeaderField("Access-Control-Allow-Methods"))
        assertEquals("*", conn.getHeaderField("Access-Control-Allow-Headers"))
        conn.disconnect()
    }

    @Test
    fun reflectsLiveFileEditsAndNewlyAddedFilesImmediately() {
        File(tempRoot, "index.html").writeText("<h1>Updated Live!</h1>")
        val conn1 = open("/")
        assertEquals(200, conn1.responseCode)
        assertTrue(readBody(conn1).contains("Updated Live!"))
        conn1.disconnect()

        File(tempRoot, "added.js").writeText("console.log('new file');")
        val conn2 = open("/added.js")
        assertEquals(200, conn2.responseCode)
        assertEquals("console.log('new file');", readBody(conn2))
        conn2.disconnect()
    }

    @Test
    fun decodesSpacesAndPreservesLiteralPlusInPath() {
        val conn = open("/assets/my%20file+1.txt")
        assertEquals(200, conn.responseCode)
        assertEquals("plus-and-space", readBody(conn))
        conn.disconnect()
    }

    @Test
    fun redirectsDirectoryWithoutTrailingSlashAndServesSubIndex() {
        val connRedirect = open("/sub?tab=2")
        assertEquals(302, connRedirect.responseCode)
        assertEquals("/sub/?tab=2", connRedirect.getHeaderField("Location"))
        connRedirect.disconnect()

        val connSub = open("/sub/")
        assertEquals(200, connSub.responseCode)
        assertTrue(readBody(connSub).contains("Subpage"))
        connSub.disconnect()
    }

    @Test
    fun servesDirectoryListingWhenNoIndexPresent() {
        val conn = open("/files/")
        assertEquals(200, conn.responseCode)
        val body = readBody(conn)
        assertTrue(body.contains("note.txt"))
        conn.disconnect()
    }

    @Test
    fun supportsByteRangeRequestsAndRejectsInvalidRange() {
        val connOk = open("/assets/video.bin")
        connOk.setRequestProperty("Range", "bytes=4-9")
        assertEquals(206, connOk.responseCode)
        assertEquals("bytes 4-9/16", connOk.getHeaderField("Content-Range"))
        assertEquals("456789", readBody(connOk))
        connOk.disconnect()

        val connBad = open("/assets/video.bin")
        connBad.setRequestProperty("Range", "bytes=50-60")
        assertEquals(416, connBad.responseCode)
        connBad.disconnect()
    }

    @Test
    fun blocksPathTraversalAttempts() {
        // Send raw HTTP requests because URL normalizes ".." client-side
        val payloads = listOf("/../secret.txt", "/%2e%2e/secret.txt", "/sub/../../secret.txt")
        for (target in payloads) {
            Socket("127.0.0.1", server.port).use { socket ->
                val raw = "GET $target HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(raw.toByteArray())
                socket.getOutputStream().flush()
                val response = socket.getInputStream().bufferedReader().readText()
                assertTrue("Expected 403 for $target, got: $response", response.startsWith("HTTP/1.1 403"))
                assertFalse("Must never leak secret.txt!", response.contains("TOP_SECRET"))
            }
        }
    }

    @Test
    fun supportsHeadWithoutBody() {
        val conn = open("/index.html", method = "HEAD")
        assertEquals(200, conn.responseCode)
        assertEquals("", readBody(conn))
        assertTrue(conn.getHeaderField("Content-Length").toLong() > 0)
        conn.disconnect()
    }

    @Test
    fun supportsOptionalSpaFallbackRouting() {
        val conn404 = open("/dashboard/settings")
        assertEquals(404, conn404.responseCode)
        conn404.disconnect()

        server.config = ServerConfig(spaFallback = true, directoryListing = true)
        val connSpa = open("/dashboard/settings")
        assertEquals(200, connSpa.responseCode)
        assertTrue(readBody(connSpa).contains("Hello WebShell"))
        connSpa.disconnect()
    }

    @Test
    fun folderWatcherDetectsEditsAutomatically() {
        val changed = CountDownLatch(1)
        val provider = FileResourceProvider(tempRoot, "TestSite")
        val watcher = FolderWatcher(
            providerSupplier = { provider },
            onChanged = { changed.countDown() },
            intervalMs = 150L
        )
        watcher.start()
        try {
            Thread.sleep(250L)
            File(tempRoot, "new_script.js").writeText("export const live = true;")
            assertTrue("Expected FolderWatcher to detect new file", changed.await(2, TimeUnit.SECONDS))
        } finally {
            watcher.stop()
        }
    }
}
