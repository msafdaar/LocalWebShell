package com.webshell.app

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile

data class ResourceEntry(
    val name: String,
    val isDirectory: Boolean,
    val length: Long,
    val lastModified: Long
)

interface WebResource {
    val name: String
    val isDirectory: Boolean
    val length: Long
    val lastModified: Long

    fun openStream(): InputStream
    fun openRangeStream(start: Long, lengthToRead: Long): InputStream
    fun listEntries(): List<ResourceEntry>
}

interface ResourceProvider {
    val displayName: String
    val modeLabel: String

    fun isAccessible(): Boolean

    /**
     * Resolve a normalized relative path (e.g. "", "index.html", "assets/app.js").
     * Returns null if the resource does not exist or escapes the root directory.
     */
    fun resolve(relativePath: String): WebResource?

    /**
     * Lightweight snapshot of file metadata used for live auto-reload detection.
     * Returns null if snapshotting is unavailable or skipped.
     */
    fun takeSnapshot(maxEntries: Int = 500): Map<String, String>?
}

/**
 * High-performance provider backed directly by java.io.File.
 * Used whenever direct filesystem access is granted (default on Android with All Files Access).
 */
class FileResourceProvider(
    private val rootDir: File,
    override val displayName: String = rootDir.name.ifBlank { rootDir.absolutePath }
) : ResourceProvider {

    private val canonicalRoot: File by lazy { rootDir.canonicalFile }

    override val modeLabel: String = "Direct storage"

    override fun isAccessible(): Boolean =
        rootDir.exists() && rootDir.isDirectory && rootDir.canRead()

    override fun resolve(relativePath: String): WebResource? {
        if (relativePath.contains('\u0000')) return null
        val cleaned = relativePath.trimStart('/')
        val candidate = if (cleaned.isEmpty()) canonicalRoot else File(canonicalRoot, cleaned)
        val canonicalCandidate = try {
            candidate.canonicalFile
        } catch (_: Exception) {
            return null
        }

        // Strict path traversal guard: must equal root or live strictly inside root/.
        val rootPrefix = canonicalRoot.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        if (canonicalCandidate.path != canonicalRoot.path && !canonicalCandidate.path.startsWith(rootPrefix)) {
            return null
        }
        if (!canonicalCandidate.exists() || !canonicalCandidate.canRead()) {
            return null
        }
        return FileWebResource(canonicalCandidate)
    }

    override fun takeSnapshot(maxEntries: Int): Map<String, String>? {
        if (!isAccessible()) return null
        val snapshot = HashMap<String, String>()
        val rootPrefix = canonicalRoot.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        val stack = ArrayDeque<File>()
        stack.add(canonicalRoot)
        var count = 0

        while (stack.isNotEmpty() && count < maxEntries) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (count >= maxEntries) break
                val name = child.name
                if (name == ".git" || name == "node_modules") continue
                if (child.isDirectory) {
                    stack.add(child)
                } else if (child.isFile) {
                    val rel = child.path.removePrefix(rootPrefix)
                    snapshot[rel] = "${child.length()}:${child.lastModified()}"
                    count++
                }
            }
        }
        return snapshot
    }

    private class FileWebResource(private val file: File) : WebResource {
        override val name: String get() = file.name
        override val isDirectory: Boolean get() = file.isDirectory
        override val length: Long get() = if (file.isFile) file.length() else 0L
        override val lastModified: Long get() = file.lastModified()

        override fun openStream(): InputStream = FileInputStream(file)

        override fun openRangeStream(start: Long, lengthToRead: Long): InputStream {
            val raf = RandomAccessFile(file, "r")
            raf.seek(start)
            return BoundedRandomAccessInputStream(raf, lengthToRead)
        }

        override fun listEntries(): List<ResourceEntry> {
            val children = file.listFiles() ?: return emptyList()
            return children
                .filter { it.canRead() }
                .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
                .map {
                    ResourceEntry(
                        name = it.name,
                        isDirectory = it.isDirectory,
                        length = if (it.isFile) it.length() else 0L,
                        lastModified = it.lastModified()
                    )
                }
        }
    }

    private class BoundedRandomAccessInputStream(
        private val raf: RandomAccessFile,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = raf.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = raf.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {
            raf.close()
        }
    }
}

/**
 * Storage Access Framework (SAF) provider backed by DocumentsContract & ContentResolver.
 * Ensures the app still works seamlessly on Android 11+ even if the user opts out of
 * All Files Access or selects a folder from an SD card / third-party document provider.
 */
class SafResourceProvider(
    context: Context,
    private val treeUri: Uri,
    override val displayName: String
) : ResourceProvider {

    private val resolver: ContentResolver = context.applicationContext.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)

    override val modeLabel: String = "SAF folder access"

    override fun isAccessible(): Boolean {
        return try {
            queryDocument(rootDocId)?.isDirectory == true
        } catch (_: Exception) {
            false
        }
    }

    override fun resolve(relativePath: String): WebResource? {
        if (relativePath.contains('\u0000')) return null
        val segments = relativePath.trimStart('/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." }

        if (segments.any { it == ".." }) return null

        var current = queryDocument(rootDocId) ?: return null
        for (segment in segments) {
            if (!current.isDirectory) return null
            current = findChild(current.documentId, segment) ?: return null
        }
        return SafWebResource(resolver, treeUri, current)
    }

    override fun takeSnapshot(maxEntries: Int): Map<String, String>? {
        val snapshot = HashMap<String, String>()
        val stack = ArrayDeque<Pair<String, String>>()
        stack.add(rootDocId to "")
        var count = 0

        try {
            while (stack.isNotEmpty() && count < maxEntries) {
                val (dirId, prefix) = stack.removeLast()
                for (child in listChildren(dirId)) {
                    if (count >= maxEntries) break
                    if (child.name == ".git" || child.name == "node_modules") continue
                    val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                    if (child.isDirectory) {
                        stack.add(child.documentId to rel)
                    } else {
                        snapshot[rel] = "${child.length}:${child.lastModified}"
                        count++
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }
        return snapshot
    }

    private data class DocMeta(
        val documentId: String,
        val name: String,
        val isDirectory: Boolean,
        val length: Long,
        val lastModified: Long
    )

    private fun queryDocument(documentId: String): DocMeta? {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        resolver.query(docUri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val id = cursor.getString(0) ?: return null
            val name = cursor.getString(1) ?: ""
            val mime = cursor.getString(2) ?: ""
            val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
            val mod = if (cursor.isNull(4)) 0L else cursor.getLong(4)
            return DocMeta(
                documentId = id,
                name = name,
                isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                length = size,
                lastModified = mod
            )
        }
        return null
    }

    private fun findChild(parentDocId: String, targetName: String): DocMeta? {
        return listChildren(parentDocId).firstOrNull { it.name == targetName }
    }

    private fun listChildren(parentDocId: String): List<DocMeta> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val results = mutableListOf<DocMeta>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2) ?: ""
                val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                val mod = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                results.add(
                    DocMeta(
                        documentId = id,
                        name = name,
                        isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        length = size,
                        lastModified = mod
                    )
                )
            }
        }
        return results
    }

    private inner class SafWebResource(
        private val resolver: ContentResolver,
        private val treeUri: Uri,
        private val meta: DocMeta
    ) : WebResource {
        override val name: String get() = meta.name
        override val isDirectory: Boolean get() = meta.isDirectory
        override val length: Long get() = meta.length
        override val lastModified: Long get() = meta.lastModified

        private val docUri: Uri
            get() = DocumentsContract.buildDocumentUriUsingTree(treeUri, meta.documentId)

        override fun openStream(): InputStream =
            resolver.openInputStream(docUri)
                ?: throw IllegalStateException("Cannot open stream for $name")

        override fun openRangeStream(start: Long, lengthToRead: Long): InputStream {
            val stream = openStream()
            var skipped = 0L
            while (skipped < start) {
                val n = stream.skip(start - skipped)
                if (n <= 0) {
                    if (stream.read() == -1) break
                    skipped++
                } else {
                    skipped += n
                }
            }
            return BoundedInputStream(stream, lengthToRead)
        }

        override fun listEntries(): List<ResourceEntry> {
            return listChildren(meta.documentId)
                .sortedWith(compareBy<DocMeta>({ !it.isDirectory }, { it.name.lowercase() }))
                .map {
                    ResourceEntry(
                        name = it.name,
                        isDirectory = it.isDirectory,
                        length = it.length,
                        lastModified = it.lastModified
                    )
                }
        }
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = delegate.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {
            delegate.close()
        }
    }
}
