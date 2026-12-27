package com.webshell.app

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class ServerConfig(
    val spaFallback: Boolean = false,
    val directoryListing: Boolean = true
)

/**
 * Pure-Kotlin embedded HTTP/1.1 server bound strictly to 127.0.0.1.
 *
 * Features:
 * - True HTTP origin so ES modules, fetch(), dynamic imports, CSS @import, localStorage,
 *   IndexedDB, and Web Workers work identically to a real web server.
 * - Permissive CORS headers on every response + 204 handling for OPTIONS preflight requests.
 * - Zero-cache headers so live edits on device storage appear immediately upon reload.
 * - Byte-range (HTTP 206) support for smooth HTML5 video/audio seeking.
 * - Directory index resolution (index.html / index.htm), trailing-slash redirects,
 *   optional directory listing, and optional SPA fallback.
 * - Strict path-traversal protection and RFC 3986 path decoding (preserving literal '+').
 */
class LocalHttpServer(
    @Volatile var provider: ResourceProvider,
    @Volatile var config: ServerConfig = ServerConfig(),
    private val preferredPort: Int = DEFAULT_PORT,
    private val onLog: ((String) -> Unit)? = null
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var executor: ExecutorService? = null

    @Volatile
    var port: Int = -1
        private set

    val isRunning: Boolean
        get() = running.get() && serverSocket?.isClosed == false

    val baseUrl: String
        get() = if (port > 0) "http://127.0.0.1:$port/" else ""

    @Synchronized
    fun start(): Int {
        if (isRunning) return port

        val socket = bindLoopbackSocket(preferredPort)
        serverSocket = socket
        port = socket.localPort
        running.set(true)
        executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "WebShell-HTTP-Worker").apply { isDaemon = true }
        }

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = socket.accept()
                    client.tcpNoDelay = true
                    client.soTimeout = SOCKET_TIMEOUT_MS
                    executor?.execute { handleClient(client) }
                } catch (e: SocketException) {
                    if (running.get()) {
                        onLog?.invoke("Accept error: ${e.message}")
                    }
                    break
                } catch (e: IOException) {
                    if (running.get()) {
                        onLog?.invoke("I/O error: ${e.message}")
                    }
                }
            }
        }, "WebShell-HTTP-Accept").apply {
            isDaemon = true
            start()
        }

        return port
    }

    @Synchronized
    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        executor?.shutdownNow()
        executor = null
        port = -1
    }

    private fun bindLoopbackSocket(preferred: Int): ServerSocket {
        val loopback = InetAddress.getByName("127.0.0.1")
        if (preferred in 1024..65535) {
            val candidates = (preferred..minOf(preferred + 20, 65535))
            for (candidate in candidates) {
                try {
                    return ServerSocket(candidate, 64, loopback).apply {
                        reuseAddress = true
                    }
                } catch (_: IOException) {
                    // Try next port
                }
            }
        }
        return ServerSocket(0, 64, loopback).apply {
            reuseAddress = true
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                val input = BufferedInputStream(client.getInputStream(), IO_BUFFER_SIZE)
                val output = BufferedOutputStream(client.getOutputStream(), IO_BUFFER_SIZE)

                val requestLine = readLineAscii(input) ?: return
                if (requestLine.isBlank()) return

                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    sendSimpleResponse(output, 400, "Bad Request", "Malformed HTTP request line.", false)
                    return
                }

                val method = parts[0].uppercase(Locale.US)
                val rawTarget = parts[1]

                // Read headers
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLineAscii(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase(Locale.US)
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                    }
                }

                // Always answer CORS preflight immediately
                if (method == "OPTIONS") {
                    sendPreflightResponse(output)
                    return
                }

                if (method != "GET" && method != "HEAD") {
                    sendSimpleResponse(output, 405, "Method Not Allowed", "Method $method is not supported.", false)
                    return
                }

                val isHead = method == "HEAD"

                // Strip fragment and query string
                val pathWithoutFragment = rawTarget.substringBefore('#')
                val rawPath = pathWithoutFragment.substringBefore('?')
                val queryString = pathWithoutFragment.substringAfter('?', "")

                // Guard against scheme-absolute targets and malformed encodings
                val decodedPath = decodeUriPath(rawPath)
                if (decodedPath == null || decodedPath.contains('\u0000')) {
                    sendSimpleResponse(output, 400, "Bad Request", "Invalid request path.", isHead)
                    return
                }

                val normalizedSegments = normalizeSegments(decodedPath)
                if (normalizedSegments == null) {
                    sendSimpleResponse(output, 403, "Forbidden", "Path traversal is not allowed.", isHead)
                    return
                }

                val relativePath = normalizedSegments.joinToString("/")
                val currentProvider = provider
                val currentConfig = config

                val resource = currentProvider.resolve(relativePath)
                if (resource == null) {
                    // Optional SPA fallback for extensionless routes (e.g., /dashboard, /users/42)
                    if (currentConfig.spaFallback && !looksLikeStaticAsset(relativePath)) {
                        val spaIndex = findIndexFile(currentProvider, "")
                        if (spaIndex != null) {
                            serveFile(output, spaIndex, headers["range"], isHead)
                            return
                        }
                    }
                    sendNotFoundPage(output, decodedPath, currentProvider.displayName, isHead)
                    return
                }

                if (resource.isDirectory) {
                    // Ensure trailing slash so relative CSS/JS/img links inside directory/index.html resolve correctly
                    if (!rawPath.endsWith("/")) {
                        val location = rawPath + "/" + if (queryString.isNotEmpty()) "?$queryString" else ""
                        sendRedirect(output, location, isHead)
                        return
                    }

                    val indexResource = findIndexFile(currentProvider, relativePath)
                    if (indexResource != null) {
                        serveFile(output, indexResource, headers["range"], isHead)
                        return
                    }

                    if (currentConfig.directoryListing) {
                        sendDirectoryListing(output, decodedPath, resource.listEntries(), currentProvider.displayName, isHead)
                        return
                    }

                    sendNotFoundPage(output, decodedPath, currentProvider.displayName, isHead,
                        hint = "No index.html found in this folder.")
                    return
                }

                serveFile(output, resource, headers["range"], isHead)
            } catch (_: IOException) {
                // Client closed connection early (common when WebView cancels or seeks media)
            } catch (e: Exception) {
                onLog?.invoke("Request error: ${e.message}")
            }
        }
    }

    private fun findIndexFile(provider: ResourceProvider, dirRelativePath: String): WebResource? {
        val prefix = if (dirRelativePath.isEmpty()) "" else "$dirRelativePath/"
        val candidates = listOf("index.html", "index.htm")
        for (name in candidates) {
            val res = provider.resolve(prefix + name)
            if (res != null && !res.isDirectory) return res
        }
        return null
    }

    private fun looksLikeStaticAsset(relativePath: String): Boolean {
        val lastSegment = relativePath.substringAfterLast('/')
        return lastSegment.contains('.')
    }

    private fun serveFile(
        output: BufferedOutputStream,
        resource: WebResource,
        rangeHeader: String?,
        isHead: Boolean
    ) {
        val totalLength = resource.length
        val mimeType = guessMimeType(resource.name)

        // Parse optional Range header: "bytes=start-end"
        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLength > 0) {
            val rangeSpec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val parsed = parseByteRange(rangeSpec, totalLength)
            if (parsed == null) {
                writeHeaders(
                    output = output,
                    statusCode = 416,
                    statusText = "Range Not Satisfiable",
                    contentType = "text/plain; charset=utf-8",
                    contentLength = 0,
                    extraHeaders = listOf("Content-Range: bytes */$totalLength")
                )
                output.flush()
                return
            }

            val (start, end) = parsed
            val chunkLength = end - start + 1
            writeHeaders(
                output = output,
                statusCode = 206,
                statusText = "Partial Content",
                contentType = mimeType,
                contentLength = chunkLength,
                extraHeaders = listOf(
                    "Accept-Ranges: bytes",
                    "Content-Range: bytes $start-$end/$totalLength",
                    "Last-Modified: ${httpDate(resource.lastModified)}"
                )
            )
            if (!isHead) {
                resource.openRangeStream(start, chunkLength).use { copyStream(it, output) }
            }
            output.flush()
            return
        }

        val extra = mutableListOf<String>()
        if (totalLength >= 0) {
            extra.add("Accept-Ranges: bytes")
        }
        if (resource.lastModified > 0) {
            extra.add("Last-Modified: ${httpDate(resource.lastModified)}")
        }

        writeHeaders(
            output = output,
            statusCode = 200,
            statusText = "OK",
            contentType = mimeType,
            contentLength = totalLength,
            extraHeaders = extra
        )
        if (!isHead) {
            resource.openStream().use { copyStream(it, output) }
        }
        output.flush()
    }

    private fun parseByteRange(spec: String, totalLength: Long): Pair<Long, Long>? {
        val dash = spec.indexOf('-')
        if (dash < 0) return null

        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()

        return try {
            when {
                startStr.isEmpty() && endStr.isNotEmpty() -> {
                    val suffix = endStr.toLong()
                    if (suffix <= 0) return null
                    val start = maxOf(0L, totalLength - suffix)
                    start to (totalLength - 1)
                }
                startStr.isNotEmpty() && endStr.isEmpty() -> {
                    val start = startStr.toLong()
                    if (start < 0 || start >= totalLength) return null
                    start to (totalLength - 1)
                }
                startStr.isNotEmpty() && endStr.isNotEmpty() -> {
                    val start = startStr.toLong()
                    val end = endStr.toLong()
                    if (start < 0 || end < start || start >= totalLength) return null
                    start to minOf(end, totalLength - 1)
                }
                else -> null
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun sendPreflightResponse(output: BufferedOutputStream) {
        writeHeaders(
            output = output,
            statusCode = 204,
            statusText = "No Content",
            contentType = null,
            contentLength = 0,
            extraHeaders = listOf("Access-Control-Max-Age: 86400")
        )
        output.flush()
    }

    private fun sendRedirect(output: BufferedOutputStream, location: String, isHead: Boolean) {
        val body = "Redirecting to $location".toByteArray(Charsets.UTF_8)
        writeHeaders(
            output = output,
            statusCode = 302,
            statusText = "Found",
            contentType = "text/plain; charset=utf-8",
            contentLength = body.size.toLong(),
            extraHeaders = listOf("Location: $location")
        )
        if (!isHead) {
            output.write(body)
        }
        output.flush()
    }

    private fun sendSimpleResponse(
        output: BufferedOutputStream,
        statusCode: Int,
        statusText: String,
        message: String,
        isHead: Boolean
    ) {
        val body = message.toByteArray(Charsets.UTF_8)
        writeHeaders(
            output = output,
            statusCode = statusCode,
            statusText = statusText,
            contentType = "text/plain; charset=utf-8",
            contentLength = body.size.toLong()
        )
        if (!isHead) {
            output.write(body)
        }
        output.flush()
    }

    private fun sendNotFoundPage(
        output: BufferedOutputStream,
        requestedPath: String,
        rootName: String,
        isHead: Boolean,
        hint: String? = null
    ) {
        val safePath = escapeHtml(requestedPath)
        val safeRoot = escapeHtml(rootName)
        val hintHtml = if (hint != null) "<p class=\"hint\">${escapeHtml(hint)}</p>" else ""

        val html = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>404 — Not Found</title>
              <style>
                :root {
                  color-scheme: light dark;
                  --bg: #f8fafc; --card: #ffffff; --border: #e2e8f0; --text: #0f172a;
                  --muted: #475569; --code-bg: #f1f5f9; --code-fg: #0369a1;
                  --badge-bg: #fee2e2; --badge-fg: #dc2626; --hint: #b45309;
                  --btn-bg: #0284c7; --btn-fg: #ffffff; --btn2-bg: #e2e8f0; --btn2-fg: #0f172a;
                }
                @media (prefers-color-scheme: dark) {
                  :root {
                    --bg: #0f172a; --card: #1e293b; --border: #334155; --text: #f8fafc;
                    --muted: #94a3b8; --code-bg: #0f172a; --code-fg: #7dd3fc;
                    --badge-bg: rgba(248,113,113,.15); --badge-fg: #fca5a5; --hint: #fde68a;
                    --btn-bg: #38bdf8; --btn-fg: #0f172a; --btn2-bg: #334155; --btn2-fg: #f1f5f9;
                  }
                }
                * { box-sizing: border-box; }
                body {
                  margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
                  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                  background: var(--bg); color: var(--text); padding: 24px;
                }
                .card {
                  max-width: 460px; width: 100%; background: var(--card); border: 1px solid var(--border);
                  border-radius: 16px; padding: 28px; box-shadow: 0 12px 32px rgba(15,23,42,.08);
                }
                .badge {
                  display: inline-block; padding: 4px 10px; border-radius: 999px;
                  background: var(--badge-bg); color: var(--badge-fg); font-weight: 600; font-size: 13px;
                }
                h1 { margin: 14px 0 8px; font-size: 22px; color: var(--text); }
                code {
                  display: block; margin: 12px 0; padding: 10px 12px; border-radius: 8px;
                  background: var(--code-bg); color: var(--code-fg); font-size: 13px; word-break: break-all;
                }
                p { margin: 8px 0; color: var(--muted); font-size: 14px; line-height: 1.5; }
                .hint { color: var(--hint); }
                .actions { display: flex; gap: 10px; margin-top: 20px; }
                a, button {
                  padding: 10px 16px; border-radius: 10px; border: none; font-weight: 600;
                  font-size: 14px; cursor: pointer; text-decoration: none;
                }
                .primary { background: var(--btn-bg); color: var(--btn-fg); }
                .secondary { background: var(--btn2-bg); color: var(--btn2-fg); }
              </style>
            </head>
            <body>
              <div class="card">
                <span class="badge">HTTP 404</span>
                <h1>File Not Found</h1>
                <p>The local server could not find this path inside <strong>$safeRoot</strong>:</p>
                <code>$safePath</code>
                $hintHtml
                <p>Check that <code>index.html</code> exists and file names match exact letter case.</p>
                <div class="actions">
                  <button class="primary" onclick="location.reload()">Reload</button>
                  <a class="secondary" href="/">Go Home</a>
                </div>
              </div>
            </body>
            </html>
        """.trimIndent()

        val bytes = html.toByteArray(Charsets.UTF_8)
        writeHeaders(
            output = output,
            statusCode = 404,
            statusText = "Not Found",
            contentType = "text/html; charset=utf-8",
            contentLength = bytes.size.toLong()
        )
        if (!isHead) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun sendDirectoryListing(
        output: BufferedOutputStream,
        decodedPath: String,
        entries: List<ResourceEntry>,
        rootName: String,
        isHead: Boolean
    ) {
        val safePath = escapeHtml(decodedPath.ifEmpty { "/" })
        val safeRoot = escapeHtml(rootName)
        val rows = StringBuilder()

        if (decodedPath != "/" && decodedPath.isNotEmpty()) {
            rows.append("""<li><a href="../">📁 .. (Parent folder)</a><span class="meta">dir</span></li>""")
        }

        for (entry in entries) {
            val encodedName = encodePathSegment(entry.name)
            val href = if (entry.isDirectory) "$encodedName/" else encodedName
            val icon = if (entry.isDirectory) "📁" else "📄"
            val meta = if (entry.isDirectory) "dir" else formatBytes(entry.length)
            rows.append(
                """<li><a href="$href">$icon ${escapeHtml(entry.name)}${if (entry.isDirectory) "/" else ""}</a><span class="meta">$meta</span></li>"""
            )
        }

        val html = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>Index of $safePath</title>
              <style>
                :root {
                  color-scheme: light dark;
                  --bg: #f8fafc; --card: #ffffff; --border: #e2e8f0;
                  --text: #0f172a; --muted: #64748b; --link: #0284c7;
                }
                @media (prefers-color-scheme: dark) {
                  :root {
                    --bg: #0f172a; --card: #1e293b; --border: #334155;
                    --text: #e2e8f0; --muted: #94a3b8; --link: #7dd3fc;
                  }
                }
                body {
                  margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                  background: var(--bg); color: var(--text); padding: 20px;
                }
                .wrap { max-width: 720px; margin: 0 auto; }
                h1 { font-size: 20px; margin: 0 0 6px; word-break: break-all; }
                .sub { color: var(--muted); font-size: 13px; margin-bottom: 18px; }
                ul {
                  list-style: none; padding: 0; margin: 0; background: var(--card);
                  border: 1px solid var(--border); border-radius: 14px; overflow: hidden;
                }
                li {
                  display: flex; align-items: center; justify-content: space-between;
                  padding: 12px 16px; border-bottom: 1px solid var(--border); gap: 12px;
                }
                li:last-child { border-bottom: none; }
                a { color: var(--link); text-decoration: none; font-weight: 500; word-break: break-all; }
                a:hover { text-decoration: underline; }
                .meta { color: var(--muted); font-size: 12px; white-space: nowrap; }
              </style>
            </head>
            <body>
              <div class="wrap">
                <h1>Index of $safePath</h1>
                <div class="sub">Serving $safeRoot · No index.html found in this directory</div>
                <ul>$rows</ul>
              </div>
            </body>
            </html>
        """.trimIndent()

        val bytes = html.toByteArray(Charsets.UTF_8)
        writeHeaders(
            output = output,
            statusCode = 200,
            statusText = "OK",
            contentType = "text/html; charset=utf-8",
            contentLength = bytes.size.toLong()
        )
        if (!isHead) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun writeHeaders(
        output: OutputStream,
        statusCode: Int,
        statusText: String,
        contentType: String?,
        contentLength: Long,
        extraHeaders: List<String> = emptyList()
    ) {
        val sb = StringBuilder(384)
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
        if (contentType != null) {
            sb.append("Content-Type: ").append(contentType).append("\r\n")
        }
        if (contentLength >= 0) {
            sb.append("Content-Length: ").append(contentLength).append("\r\n")
        }
        // Permissive CORS headers on every response so module scripts, fetch(), XHR, fonts, canvas, etc. never hit CORS errors
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Methods: GET, HEAD, POST, PUT, DELETE, PATCH, OPTIONS\r\n")
        sb.append("Access-Control-Allow-Headers: *\r\n")
        sb.append("Access-Control-Expose-Headers: *\r\n")
        sb.append("Cross-Origin-Resource-Policy: cross-origin\r\n")
        // Always serve fresh files from device storage
        sb.append("Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n")
        sb.append("Pragma: no-cache\r\n")
        sb.append("Expires: 0\r\n")
        sb.append("Date: ").append(httpDate(System.currentTimeMillis())).append("\r\n")
        for (h in extraHeaders) {
            sb.append(h).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
        }
    }

    private fun readLineAscii(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var gotAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (gotAny) baos.toString("ISO-8859-1") else null
            }
            gotAny = true
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            baos.write(b)
            if (baos.size() > MAX_HEADER_LINE_LENGTH) {
                throw IOException("Header line too long")
            }
        }
    }

    private fun httpDate(epochMillis: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date(if (epochMillis > 0) epochMillis else System.currentTimeMillis()))
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        }
    }

    companion object {
        const val DEFAULT_PORT = 8080
        private const val IO_BUFFER_SIZE = 16 * 1024
        private const val SOCKET_TIMEOUT_MS = 15_000
        private const val MAX_HEADER_LINE_LENGTH = 8192

        /**
         * RFC 3986 percent-decoder that preserves literal '+' characters in file names.
         */
        internal fun decodeUriPath(rawPath: String): String? {
            val out = ByteArrayOutputStream(rawPath.length)
            var i = 0
            while (i < rawPath.length) {
                val c = rawPath[i]
                if (c == '%') {
                    if (i + 2 >= rawPath.length) return null
                    val hi = rawPath[i + 1].digitToIntOrNull(16) ?: return null
                    val lo = rawPath[i + 2].digitToIntOrNull(16) ?: return null
                    out.write((hi shl 4) or lo)
                    i += 3
                } else {
                    val bytes = c.toString().toByteArray(Charsets.UTF_8)
                    out.write(bytes)
                    i++
                }
            }
            return out.toString("UTF-8")
        }

        internal fun encodePathSegment(segment: String): String {
            val sb = StringBuilder()
            for (b in segment.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xFF
                val unreserved = (c in 'a'.code..'z'.code) ||
                    (c in 'A'.code..'Z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
                if (unreserved) {
                    sb.append(c.toChar())
                } else {
                    sb.append(String.format(Locale.US, "%%%02X", c))
                }
            }
            return sb.toString()
        }

        internal fun normalizeSegments(decodedPath: String): List<String>? {
            val parts = decodedPath.replace('\\', '/').split('/')
            val stack = ArrayList<String>(parts.size)
            for (part in parts) {
                when {
                    part.isEmpty() || part == "." -> continue
                    part == ".." -> {
                        // Reject escaping above document root
                        return null
                    }
                    else -> stack.add(part)
                }
            }
            return stack
        }

        internal fun escapeHtml(text: String): String =
            text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;")

        internal fun guessMimeType(filename: String): String {
            val ext = filename.substringAfterLast('.', "").lowercase(Locale.US)
            return MIME_TYPES[ext] ?: "application/octet-stream"
        }

        private val MIME_TYPES = mapOf(
            // Web core
            "html" to "text/html; charset=utf-8",
            "htm" to "text/html; charset=utf-8",
            "xhtml" to "application/xhtml+xml; charset=utf-8",
            "css" to "text/css; charset=utf-8",
            "js" to "text/javascript; charset=utf-8",
            "mjs" to "text/javascript; charset=utf-8",
            "cjs" to "text/javascript; charset=utf-8",
            "jsx" to "text/javascript; charset=utf-8",
            "json" to "application/json; charset=utf-8",
            "map" to "application/json; charset=utf-8",
            "webmanifest" to "application/manifest+json; charset=utf-8",
            "manifest" to "application/manifest+json; charset=utf-8",
            "wasm" to "application/wasm",
            "xml" to "application/xml; charset=utf-8",
            "txt" to "text/plain; charset=utf-8",
            "md" to "text/markdown; charset=utf-8",
            "csv" to "text/csv; charset=utf-8",
            "tsv" to "text/tab-separated-values; charset=utf-8",
            "ics" to "text/calendar; charset=utf-8",
            "yaml" to "text/yaml; charset=utf-8",
            "yml" to "text/yaml; charset=utf-8",
            "vtt" to "text/vtt; charset=utf-8",
            // Images
            "svg" to "image/svg+xml",
            "svgz" to "image/svg+xml",
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "jfif" to "image/jpeg",
            "gif" to "image/gif",
            "webp" to "image/webp",
            "avif" to "image/avif",
            "bmp" to "image/bmp",
            "ico" to "image/x-icon",
            "tif" to "image/tiff",
            "tiff" to "image/tiff",
            // Fonts
            "woff" to "font/woff",
            "woff2" to "font/woff2",
            "ttf" to "font/ttf",
            "otf" to "font/otf",
            "eot" to "application/vnd.ms-fontobject",
            // Audio
            "mp3" to "audio/mpeg",
            "wav" to "audio/wav",
            "ogg" to "audio/ogg",
            "oga" to "audio/ogg",
            "opus" to "audio/opus",
            "m4a" to "audio/mp4",
            "aac" to "audio/aac",
            "flac" to "audio/flac",
            "weba" to "audio/webm",
            "mid" to "audio/midi",
            "midi" to "audio/midi",
            // Video
            "mp4" to "video/mp4",
            "m4v" to "video/mp4",
            "webm" to "video/webm",
            "ogv" to "video/ogg",
            "mov" to "video/quicktime",
            "mkv" to "video/x-matroska",
            "avi" to "video/x-msvideo",
            // Documents & archives
            "pdf" to "application/pdf",
            "zip" to "application/zip",
            "gz" to "application/gzip",
            "glb" to "model/gltf-binary",
            "gltf" to "model/gltf+json",
            "obj" to "text/plain; charset=utf-8",
            "glsl" to "text/plain; charset=utf-8",
            "frag" to "text/plain; charset=utf-8",
            "vert" to "text/plain; charset=utf-8"
        )
    }
}
