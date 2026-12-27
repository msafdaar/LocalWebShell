package com.webshell.app

import android.content.Context
import android.net.Uri

class Prefs(context: Context) {

    private val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var folderPath: String?
        get() = sp.getString(KEY_FOLDER_PATH, null)
        set(value) = sp.edit().putString(KEY_FOLDER_PATH, value).apply()

    var treeUriString: String?
        get() = sp.getString(KEY_TREE_URI, null)
        set(value) = sp.edit().putString(KEY_TREE_URI, value).apply()

    val treeUri: Uri?
        get() = treeUriString?.let { Uri.parse(it) }

    var folderDisplayName: String?
        get() = sp.getString(KEY_FOLDER_NAME, null)
        set(value) = sp.edit().putString(KEY_FOLDER_NAME, value).apply()

    var preferredPort: Int
        get() = sp.getInt(KEY_PORT, DEFAULT_PORT)
        set(value) = sp.edit().putInt(KEY_PORT, value).apply()

    var autoReload: Boolean
        get() = sp.getBoolean(KEY_AUTO_RELOAD, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_RELOAD, value).apply()

    var spaFallback: Boolean
        get() = sp.getBoolean(KEY_SPA_FALLBACK, false)
        set(value) = sp.edit().putBoolean(KEY_SPA_FALLBACK, value).apply()

    var directoryListing: Boolean
        get() = sp.getBoolean(KEY_DIR_LISTING, true)
        set(value) = sp.edit().putBoolean(KEY_DIR_LISTING, value).apply()

    var showMenuButton: Boolean
        get() = sp.getBoolean(KEY_SHOW_MENU_BUTTON, true)
        set(value) = sp.edit().putBoolean(KEY_SHOW_MENU_BUTTON, value).apply()

    var keepScreenOn: Boolean
        get() = sp.getBoolean(KEY_KEEP_SCREEN_ON, false)
        set(value) = sp.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()

    val hasConfiguredFolder: Boolean
        get() = !folderPath.isNullOrBlank() || !treeUriString.isNullOrBlank()

    fun saveFolder(path: String?, treeUri: Uri?, displayName: String) {
        sp.edit()
            .putString(KEY_FOLDER_PATH, path)
            .putString(KEY_TREE_URI, treeUri?.toString())
            .putString(KEY_FOLDER_NAME, displayName)
            .apply()
    }

    fun clearFolder() {
        sp.edit()
            .remove(KEY_FOLDER_PATH)
            .remove(KEY_TREE_URI)
            .remove(KEY_FOLDER_NAME)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "webshell_prefs"
        private const val KEY_FOLDER_PATH = "folder_path"
        private const val KEY_TREE_URI = "tree_uri"
        private const val KEY_FOLDER_NAME = "folder_name"
        private const val KEY_PORT = "preferred_port"
        private const val KEY_AUTO_RELOAD = "auto_reload"
        private const val KEY_SPA_FALLBACK = "spa_fallback"
        private const val KEY_DIR_LISTING = "dir_listing"
        private const val KEY_SHOW_MENU_BUTTON = "show_menu_button"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"

        const val DEFAULT_PORT = 8080
    }
}
