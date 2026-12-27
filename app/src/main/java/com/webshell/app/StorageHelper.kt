package com.webshell.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File

object StorageHelper {

    fun hasStoragePermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val read = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            read
        }
    }

    fun buildManageAllFilesIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        }
    }

    fun buildManageAllFilesFallbackIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        } else {
            Intent(Settings.ACTION_SETTINGS)
        }
    }

    /**
     * Best-effort conversion of an ACTION_OPEN_DOCUMENT_TREE URI to a direct filesystem path.
     * Works for primary internal storage ("primary:path/to/folder") and standard SD card UUIDs.
     */
    fun tryResolveFileFromTreeUri(treeUri: Uri): File? {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri) ?: return null
            val parts = docId.split(":", limit = 2)
            val volume = parts[0]
            val relative = if (parts.size > 1) parts[1].trimStart('/') else ""

            val baseDir = when {
                volume.equals("primary", ignoreCase = true) ->
                    Environment.getExternalStorageDirectory()
                volume.equals("home", ignoreCase = true) ->
                    File(Environment.getExternalStorageDirectory(), "Documents")
                volume.matches(Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$")) ->
                    File("/storage/$volume")
                else -> return null
            }

            val resolved = if (relative.isEmpty()) baseDir else File(baseDir, relative)
            if (resolved.exists() && resolved.isDirectory) resolved else null
        } catch (_: Exception) {
            null
        }
    }

    fun extractDisplayName(treeUri: Uri?, file: File?): String {
        if (file != null) {
            return file.name.ifBlank { file.absolutePath }
        }
        if (treeUri != null) {
            return try {
                val docId = DocumentsContract.getTreeDocumentId(treeUri)
                val pathPart = docId.substringAfter(':', docId).trimEnd('/')
                pathPart.substringAfterLast('/').ifBlank { pathPart }
            } catch (_: Exception) {
                treeUri.lastPathSegment ?: "Selected Folder"
            }
        }
        return "Selected Folder"
    }

    fun createResourceProvider(context: Context, prefs: Prefs): ResourceProvider? {
        val savedPath = prefs.folderPath
        val savedUri = prefs.treeUri

        // Prefer direct filesystem access whenever available & readable (fastest + full Range/watcher support).
        if (!savedPath.isNullOrBlank() && hasStoragePermission(context)) {
            val dir = File(savedPath)
            if (dir.exists() && dir.isDirectory && dir.canRead()) {
                return FileResourceProvider(dir, prefs.folderDisplayName ?: dir.name)
            }
        }

        // Fall back to SAF persisted URI (works even without All Files Access!).
        if (savedUri != null) {
            val hasUriPermission = context.contentResolver.persistedUriPermissions.any {
                it.uri == savedUri && it.isReadPermission
            }
            if (hasUriPermission) {
                val name = prefs.folderDisplayName ?: extractDisplayName(savedUri, null)
                val provider = SafResourceProvider(context, savedUri, name)
                if (provider.isAccessible()) return provider
            }
        }

        return null
    }

    fun hasIndexHtml(provider: ResourceProvider): Boolean {
        val html = provider.resolve("index.html")
        if (html != null && !html.isDirectory) return true
        val htm = provider.resolve("index.htm")
        return htm != null && !htm.isDirectory
    }
}
