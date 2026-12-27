package com.webshell.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.webshell.app.databinding.ActivityMainBinding
import com.webshell.app.databinding.SheetSettingsBinding
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs

    private var server: LocalHttpServer? = null
    private var activeProvider: ResourceProvider? = null
    private var folderWatcher: FolderWatcher? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null
    private var customVideoView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var settingsDialog: BottomSheetDialog? = null
    private var webViewInitialized = false
    private var isShowingWebView = false
    private var autoLaunchAfterPicker = false
    private var threeFingerDownAt = 0L
    private var threeFingerTriggered = false

    private val reloadRunnable = Runnable {
        if (isShowingWebView) {
            hardReloadCurrentPage(silent = true)
        }
    }

    // Legacy storage permission launcher (Android 7–10)
    private val legacyStorageLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshSetupUi()
        if (StorageHelper.hasStoragePermission(this)) {
            upgradeSavedFolderToDirectIfPossible()
            toast("Storage permission granted")
        }
    }

    // Android 11+ All Files Access settings screen launcher
    private val manageAllFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshSetupUi()
        if (StorageHelper.hasStoragePermission(this)) {
            upgradeSavedFolderToDirectIfPossible()
            toast("All Files Access granted")
        }
    }

    // System folder picker (ACTION_OPEN_DOCUMENT_TREE)
    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            handleFolderSelected(treeUri)
        }
    }

    // WebView <input type="file"> chooser launcher
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    // Runtime permission prompt for WebView camera / mic requests
    private val webMediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val request = pendingWebPermissionRequest ?: return@registerForActivityResult
        pendingWebPermissionRequest = null
        val grantedResources = mutableListOf<String>()
        if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) &&
            grants[Manifest.permission.CAMERA] == true
        ) {
            grantedResources.add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        }
        if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) &&
            grants[Manifest.permission.RECORD_AUDIO] == true
        ) {
            grantedResources.add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        }
        if (grantedResources.isNotEmpty()) {
            request.grant(grantedResources.toTypedArray())
        } else {
            request.deny()
        }
    }

    // Runtime permission prompt for WebView geolocation requests
    private val webGeoPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val callback = pendingGeoCallback
        val origin = pendingGeoOrigin
        pendingGeoCallback = null
        pendingGeoOrigin = null
        val ok = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        callback?.invoke(origin, ok, false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)

        applySystemBarInsets()
        applyKeepScreenOn(prefs.keepScreenOn)
        setupBackNavigation()
        setupSetupScreenListeners()
        setupFloatingMenuButton()

        // If already configured and accessible, immediately start server and render index.html!
        if (prefs.hasConfiguredFolder) {
            val provider = StorageHelper.createResourceProvider(this, prefs)
            if (provider != null) {
                activeProvider = provider
                launchWebShell(provider, navigateHome = true)
                return
            } else {
                showSetupScreen(
                    notice = "Could not access the previously saved folder. Please grant storage permission or choose the folder again."
                )
                return
            }
        }

        showSetupScreen()
    }

    override fun onResume() {
        super.onResume()
        if (isShowingWebView) {
            // Re-verify access in case permission was toggled while away
            if (activeProvider?.isAccessible() == false) {
                val rebuilt = StorageHelper.createResourceProvider(this, prefs)
                if (rebuilt != null) {
                    activeProvider = rebuilt
                    server?.provider = rebuilt
                    folderWatcher?.resetBaseline()
                }
            }
            if (prefs.autoReload) {
                startFolderWatcher()
            }
            binding.webView.onResume()
        } else {
            refreshSetupUi()
        }
    }

    override fun onPause() {
        super.onPause()
        stopFolderWatcher()
        if (webViewInitialized) {
            binding.webView.onPause()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(reloadRunnable)
        stopFolderWatcher()
        settingsDialog?.dismiss()
        settingsDialog = null
        server?.stop()
        server = null
        if (webViewInitialized) {
            binding.webView.apply {
                stopLoading()
                destroy()
            }
        }
        super.onDestroy()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isShowingWebView) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (ev.pointerCount == 3) {
                        threeFingerDownAt = System.currentTimeMillis()
                        threeFingerTriggered = false
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (ev.pointerCount == 3 && !threeFingerTriggered) {
                        val elapsed = System.currentTimeMillis() - threeFingerDownAt
                        if (elapsed in 0..500) {
                            threeFingerTriggered = true
                            showSettingsSheet()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    threeFingerTriggered = false
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                sysBars.left,
                sysBars.top,
                sysBars.right,
                maxOf(sysBars.bottom, ime.bottom)
            )
            insets
        }
    }

    private fun applyKeepScreenOn(keepOn: Boolean) {
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customVideoView != null) {
                    binding.webView.webChromeClient?.onHideCustomView()
                    return
                }
                if (isShowingWebView && webViewInitialized && binding.webView.canGoBack()) {
                    binding.webView.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    private fun setupSetupScreenListeners() {
        binding.btnGrantPermission.setOnClickListener {
            requestStoragePermission()
        }

        binding.btnChooseFolder.setOnClickListener {
            autoLaunchAfterPicker = true
            launchFolderPicker()
        }

        binding.btnLaunchSite.setOnClickListener {
            val provider = activeProvider ?: StorageHelper.createResourceProvider(this, prefs)
            if (provider != null) {
                activeProvider = provider
                launchWebShell(provider, navigateHome = true)
            } else {
                toast("Please select a valid folder first")
            }
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                manageAllFilesLauncher.launch(StorageHelper.buildManageAllFilesIntent(this))
            } catch (_: Exception) {
                try {
                    manageAllFilesLauncher.launch(StorageHelper.buildManageAllFilesFallbackIntent())
                } catch (_: Exception) {
                    toast("Open Settings → Apps → WebShell → Permissions to grant storage access")
                }
            }
        } else {
            val permissions = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            } else {
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            legacyStorageLauncher.launch(permissions)
        }
    }

    private fun launchFolderPicker() {
        try {
            folderPickerLauncher.launch(prefs.treeUri)
        } catch (_: Exception) {
            toast("No folder picker available on this device")
        }
    }

    private fun handleFolderSelected(treeUri: Uri) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            contentResolver.takePersistableUriPermission(treeUri, flags)
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not persist URI permission: ${e.message}")
        }

        val resolvedFile = StorageHelper.tryResolveFileFromTreeUri(treeUri)
        val displayName = StorageHelper.extractDisplayName(treeUri, resolvedFile)
        val directPath = resolvedFile?.absolutePath

        prefs.saveFolder(
            path = directPath,
            treeUri = treeUri,
            displayName = displayName
        )

        val provider = StorageHelper.createResourceProvider(this, prefs)
        if (provider == null) {
            showSetupScreen(notice = "Unable to read the selected folder. Try granting storage permission and picking it again.")
            return
        }

        activeProvider = provider
        folderWatcher?.resetBaseline()
        val hasIndex = StorageHelper.hasIndexHtml(provider)

        if (autoLaunchAfterPicker && hasIndex) {
            autoLaunchAfterPicker = false
            launchWebShell(provider, navigateHome = true)
            val url = server?.baseUrl.orEmpty()
            toast("Serving $displayName on $url")
        } else {
            autoLaunchAfterPicker = false
            showSetupScreen()
            if (!hasIndex) {
                toast("No index.html found yet — you can add it or open folder anyway")
            }
        }
    }

    private fun upgradeSavedFolderToDirectIfPossible() {
        val treeUri = prefs.treeUri ?: return
        val resolved = StorageHelper.tryResolveFileFromTreeUri(treeUri) ?: return
        if (resolved.exists() && resolved.isDirectory && resolved.canRead()) {
            prefs.folderPath = resolved.absolutePath
            activeProvider = FileResourceProvider(resolved, prefs.folderDisplayName ?: resolved.name)
            server?.provider = activeProvider!!
            folderWatcher?.resetBaseline()
            refreshSetupUi()
        }
    }

    private fun showSetupScreen(notice: String? = null) {
        isShowingWebView = false
        stopFolderWatcher()
        applySystemBarColor(ContextCompat.getColor(this, R.color.bg_primary))
        binding.webView.visibility = View.GONE
        binding.fabMenu.visibility = View.GONE
        binding.setupContainer.visibility = View.VISIBLE

        if (notice.isNullOrBlank()) {
            binding.tvSetupNotice.visibility = View.GONE
        } else {
            binding.tvSetupNotice.visibility = View.VISIBLE
            binding.tvSetupNotice.text = notice
        }

        refreshSetupUi()
    }

    private fun refreshSetupUi() {
        val hasPerm = StorageHelper.hasStoragePermission(this)
        binding.tvPermissionDesc.setText(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                R.string.step_permission_desc_r
            } else {
                R.string.step_permission_desc_legacy
            }
        )

        if (hasPerm) {
            binding.tvPermissionBadge.setText(R.string.status_granted)
            binding.tvPermissionBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
            binding.btnGrantPermission.setText(R.string.manage_permission)
        } else {
            binding.tvPermissionBadge.setText(R.string.status_required)
            binding.tvPermissionBadge.setTextColor(ContextCompat.getColor(this, R.color.warning))
            binding.btnGrantPermission.setText(R.string.grant_permission)
        }

        val provider = activeProvider ?: if (prefs.hasConfiguredFolder) {
            StorageHelper.createResourceProvider(this, prefs)?.also { activeProvider = it }
        } else {
            null
        }

        if (provider != null && provider.isAccessible()) {
            val hasIndex = StorageHelper.hasIndexHtml(provider)
            binding.layoutSelectedFolder.visibility = View.VISIBLE
            binding.tvSelectedFolderName.text = provider.displayName
            binding.tvSelectedFolderPath.text = buildString {
                append(prefs.folderPath ?: prefs.treeUriString.orEmpty())
                append("  ·  ")
                append(provider.modeLabel)
            }

            binding.tvIndexBadge.visibility = View.VISIBLE
            if (hasIndex) {
                binding.tvIndexBadge.text = "index.html found"
                binding.tvIndexBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
                binding.btnLaunchSite.setText(R.string.launch_site)
            } else {
                binding.tvIndexBadge.text = "No index.html"
                binding.tvIndexBadge.setTextColor(ContextCompat.getColor(this, R.color.warning))
                binding.btnLaunchSite.setText(R.string.launch_anyway)
            }

            binding.btnChooseFolder.setText(R.string.change_folder)
            binding.btnLaunchSite.isEnabled = true
        } else {
            binding.layoutSelectedFolder.visibility = View.GONE
            binding.tvIndexBadge.visibility = View.GONE
            binding.btnChooseFolder.setText(R.string.choose_folder)
            binding.btnLaunchSite.setText(R.string.launch_site)
            binding.btnLaunchSite.isEnabled = false
        }
    }

    private fun launchWebShell(provider: ResourceProvider, navigateHome: Boolean) {
        val currentServer = server
        val serverConfig = ServerConfig(
            spaFallback = prefs.spaFallback,
            directoryListing = prefs.directoryListing
        )

        if (currentServer == null) {
            val newServer = LocalHttpServer(
                provider = provider,
                config = serverConfig,
                preferredPort = prefs.preferredPort,
                onLog = { msg -> Log.d(TAG, msg) }
            )
            try {
                val boundPort = newServer.start()
                prefs.preferredPort = boundPort
                server = newServer
                Log.i(TAG, "Started LocalHttpServer at ${newServer.baseUrl} (${provider.modeLabel})")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start local server", e)
                showSetupScreen(notice = "Failed to start local HTTP server: ${e.message}")
                return
            }
        } else {
            currentServer.provider = provider
            currentServer.config = serverConfig
            if (!currentServer.isRunning) {
                currentServer.start()
            }
        }

        if (!webViewInitialized) {
            initWebView()
            webViewInitialized = true
        }

        isShowingWebView = true
        binding.setupContainer.visibility = View.GONE
        binding.webView.visibility = View.VISIBLE
        binding.fabMenu.visibility = if (prefs.showMenuButton) View.VISIBLE else View.GONE

        if (navigateHome) {
            val url = server?.baseUrl ?: return
            binding.webView.clearCache(true)
            binding.webView.loadUrl(url)
        }

        if (prefs.autoReload) {
            folderWatcher?.resetBaseline()
            startFolderWatcher()
        } else {
            stopFolderWatcher()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView() {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        binding.webView.apply {
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.webview_bg))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(false)
                defaultTextEncodingName = "UTF-8"
                // Never let Android auto-darken or invert colors defined by index.html
                if (Build.VERSION.SDK_INT in Build.VERSION_CODES.Q..Build.VERSION_CODES.S_V2) {
                    @Suppress("DEPRECATION")
                    forceDark = WebSettings.FORCE_DARK_OFF
                }
            }

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (view != null) {
                        syncSystemBarsWithPage(view)
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: return false
                    if (scheme == "http" || scheme == "https" || scheme == "data" || scheme == "blob" || scheme == "about") {
                        return false
                    }
                    // Hand off non-HTTP intents (mailto:, tel:, intent:, etc.) to the OS
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        true
                    } catch (_: Exception) {
                        true
                    }
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage != null) {
                        Log.d(
                            "WebShell-Console",
                            "[${consoleMessage.messageLevel()}] ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
                        )
                    }
                    return true
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback
                    return try {
                        val intent = fileChooserParams?.createIntent()
                            ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                            }
                        fileChooserLauncher.launch(intent)
                        true
                    } catch (_: Exception) {
                        this@MainActivity.filePathCallback = null
                        false
                    }
                }

                override fun onJsAlert(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setMessage(message.orEmpty())
                        .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsConfirm(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setMessage(message.orEmpty())
                        .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                        .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    val input = EditText(this@MainActivity).apply {
                        setText(defaultValue.orEmpty())
                        setPadding(48, 32, 48, 24)
                    }
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setMessage(message.orEmpty())
                        .setView(input)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            result?.confirm(input.text?.toString().orEmpty())
                        }
                        .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    val neededAndroidPerms = mutableListOf<String>()
                    val autoGrant = mutableListOf<String>()

                    for (res in request.resources) {
                        when (res) {
                            PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                                if (hasPerm(Manifest.permission.CAMERA)) autoGrant.add(res)
                                else neededAndroidPerms.add(Manifest.permission.CAMERA)
                            }
                            PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                                if (hasPerm(Manifest.permission.RECORD_AUDIO)) autoGrant.add(res)
                                else neededAndroidPerms.add(Manifest.permission.RECORD_AUDIO)
                            }
                            else -> autoGrant.add(res)
                        }
                    }

                    if (neededAndroidPerms.isEmpty()) {
                        request.grant(autoGrant.toTypedArray())
                    } else {
                        pendingWebPermissionRequest = request
                        webMediaPermissionLauncher.launch(neededAndroidPerms.toTypedArray())
                    }
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) ||
                        hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)
                    ) {
                        callback?.invoke(origin, true, false)
                    } else {
                        pendingGeoOrigin = origin
                        pendingGeoCallback = callback
                        webGeoPermissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            )
                        )
                    }
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (customVideoView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    customVideoView = view
                    customViewCallback = callback
                    binding.fullscreenVideoContainer.apply {
                        addView(
                            view,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT
                            )
                        )
                        visibility = View.VISIBLE
                    }
                    binding.webView.visibility = View.GONE
                    binding.fabMenu.visibility = View.GONE
                }

                override fun onHideCustomView() {
                    val view = customVideoView ?: return
                    binding.fullscreenVideoContainer.apply {
                        removeView(view)
                        visibility = View.GONE
                    }
                    customVideoView = null
                    customViewCallback?.onCustomViewHidden()
                    customViewCallback = null
                    binding.webView.visibility = View.VISIBLE
                    if (prefs.showMenuButton) binding.fabMenu.visibility = View.VISIBLE
                }
            }

            setDownloadListener { url, _, _, _, _ ->
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (_: Exception) {
                        toast("Cannot open download URL")
                    }
                } else {
                    toast("Download not supported for this link type")
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingMenuButton() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false

        binding.fabMenu.setOnTouchListener { v, event ->
            val parent = binding.rootContainer
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().alpha(1f).setDuration(120).start()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = v.x
                    startY = v.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxX = (parent.width - v.width).toFloat().coerceAtLeast(0f)
                        val maxY = (parent.height - v.height).toFloat().coerceAtLeast(0f)
                        v.x = (startX + dx).coerceIn(0f, maxX)
                        v.y = (startY + dy).coerceIn(0f, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().alpha(0.55f).setDuration(300).start()
                    if (!dragging) {
                        v.performClick()
                        showSettingsSheet()
                    } else {
                        // Snap horizontally to nearest edge
                        val margin = (14 * resources.displayMetrics.density)
                        val snapRight = (v.x + v.width / 2f) >= (parent.width / 2f)
                        val targetX = if (snapRight) {
                            (parent.width - v.width - margin).coerceAtLeast(0f)
                        } else {
                            margin
                        }
                        v.animate().x(targetX).setDuration(180).start()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun showSettingsSheet() {
        settingsDialog?.dismiss()
        val sheetBinding = SheetSettingsBinding.inflate(layoutInflater)
        val dialog = BottomSheetDialog(this)
        dialog.setContentView(sheetBinding.root)
        settingsDialog = dialog

        val currentUrl = server?.baseUrl ?: "Not running"
        val provider = activeProvider
        sheetBinding.tvSheetUrl.text = currentUrl
        sheetBinding.tvSheetFolder.text = if (provider != null) {
            "${provider.displayName} · ${provider.modeLabel}"
        } else {
            "No folder selected"
        }
        sheetBinding.tvSheetModeBadge.text = if (server?.isRunning == true) "Running" else "Stopped"
        sheetBinding.tvSheetModeBadge.setTextColor(
            ContextCompat.getColor(
                this,
                if (server?.isRunning == true) R.color.success else R.color.danger
            )
        )

        sheetBinding.switchAutoReload.isChecked = prefs.autoReload
        sheetBinding.switchSpaFallback.isChecked = prefs.spaFallback
        sheetBinding.switchDirListing.isChecked = prefs.directoryListing
        sheetBinding.switchMenuButton.isChecked = prefs.showMenuButton
        sheetBinding.switchKeepScreenOn.isChecked = prefs.keepScreenOn

        sheetBinding.btnSheetCopyUrl.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("WebShell URL", currentUrl))
            toast("Copied $currentUrl")
        }

        sheetBinding.btnSheetReload.setOnClickListener {
            dialog.dismiss()
            hardReloadCurrentPage(silent = false)
        }

        sheetBinding.btnSheetHome.setOnClickListener {
            dialog.dismiss()
            val url = server?.baseUrl ?: return@setOnClickListener
            binding.webView.clearCache(true)
            binding.webView.loadUrl(url)
        }

        sheetBinding.btnSheetFolder.setOnClickListener {
            dialog.dismiss()
            autoLaunchAfterPicker = true
            launchFolderPicker()
        }

        sheetBinding.switchAutoReload.setOnCheckedChangeListener { _, checked ->
            prefs.autoReload = checked
            if (checked) {
                folderWatcher?.resetBaseline()
                startFolderWatcher()
            } else {
                stopFolderWatcher()
            }
        }

        sheetBinding.switchSpaFallback.setOnCheckedChangeListener { _, checked ->
            prefs.spaFallback = checked
            updateServerConfig()
        }

        sheetBinding.switchDirListing.setOnCheckedChangeListener { _, checked ->
            prefs.directoryListing = checked
            updateServerConfig()
        }

        sheetBinding.switchMenuButton.setOnCheckedChangeListener { _, checked ->
            prefs.showMenuButton = checked
            binding.fabMenu.visibility = if (checked && isShowingWebView) View.VISIBLE else View.GONE
            if (!checked) {
                toast("3-finger tap anywhere to reopen this menu")
            }
        }

        sheetBinding.switchKeepScreenOn.setOnCheckedChangeListener { _, checked ->
            prefs.keepScreenOn = checked
            applyKeepScreenOn(checked)
        }

        sheetBinding.btnSheetPermissions.setOnClickListener {
            dialog.dismiss()
            requestStoragePermission()
        }

        sheetBinding.btnSheetReset.setOnClickListener {
            dialog.dismiss()
            MaterialAlertDialogBuilder(this)
                .setTitle("Reset setup?")
                .setMessage("This clears the saved folder so you can choose a new one. Your files on storage are never modified.")
                .setPositiveButton("Reset") { _, _ ->
                    stopFolderWatcher()
                    server?.stop()
                    server = null
                    activeProvider = null
                    prefs.clearFolder()
                    if (webViewInitialized) {
                        binding.webView.loadUrl("about:blank")
                    }
                    showSetupScreen()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        dialog.show()
    }

    private fun updateServerConfig() {
        server?.config = ServerConfig(
            spaFallback = prefs.spaFallback,
            directoryListing = prefs.directoryListing
        )
    }

    private fun hardReloadCurrentPage(silent: Boolean) {
        if (!webViewInitialized) return
        binding.webView.clearCache(true)
        val current = binding.webView.url
        val home = server?.baseUrl
        if (current.isNullOrBlank() || current == "about:blank") {
            if (home != null) binding.webView.loadUrl(home)
        } else {
            binding.webView.reload()
        }
        if (!silent) {
            toast("Reloaded")
        }
    }

    private fun startFolderWatcher() {
        if (folderWatcher == null) {
            folderWatcher = FolderWatcher(
                providerSupplier = { activeProvider },
                onChanged = {
                    mainHandler.removeCallbacks(reloadRunnable)
                    mainHandler.postDelayed(reloadRunnable, 350L)
                },
                intervalMs = 1500L
            )
        }
        folderWatcher?.start()
    }

    private fun stopFolderWatcher() {
        mainHandler.removeCallbacks(reloadRunnable)
        folderWatcher?.stop()
    }

    private fun syncSystemBarsWithPage(webView: WebView) {
        val js = """
            (function() {
              const metas = Array.from(document.querySelectorAll('meta[name="theme-color"]'));
              for (const m of metas) {
                const media = m.getAttribute('media');
                if (!media || (window.matchMedia && window.matchMedia(media).matches)) {
                  const content = (m.getAttribute('content') || '').trim();
                  if (content) return content;
                }
              }
              const isTransparent = (c) => !c || c === 'transparent' || /rgba\(\s*\d+\s*,\s*\d+\s*,\s*\d+\s*,\s*0(?:\.0+)?\s*\)/i.test(c);
              const bodyBg = document.body ? getComputedStyle(document.body).backgroundColor : '';
              if (!isTransparent(bodyBg)) return bodyBg;
              const htmlBg = getComputedStyle(document.documentElement).backgroundColor;
              if (!isTransparent(htmlBg)) return htmlBg;
              return '#ffffff';
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { rawResult ->
            val unquoted = rawResult
                ?.trim()
                ?.removeSurrounding("\"")
                ?.replace("\\\"", "\"")
                ?.takeIf { it.isNotEmpty() && it != "null" }
                ?: return@evaluateJavascript
            val parsedColor = parseCssColor(unquoted) ?: return@evaluateJavascript
            applySystemBarColor(parsedColor)
        }
    }

    private fun applySystemBarColor(color: Int) {
        val isLight = ColorUtils.calculateLuminance(color) > 0.5
        binding.rootContainer.setBackgroundColor(color)
        @Suppress("DEPRECATION")
        window.statusBarColor = color
        @Suppress("DEPRECATION")
        window.navigationBarColor = color
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = isLight
            isAppearanceLightNavigationBars = isLight
        }
    }

    private fun parseCssColor(raw: String): Int? {
        val s = raw.trim().lowercase()
        return try {
            when {
                s.startsWith("#") -> {
                    val hex = s.removePrefix("#")
                    val normalized = when (hex.length) {
                        3 -> "#${hex[0]}${hex[0]}${hex[1]}${hex[1]}${hex[2]}${hex[2]}"
                        4 -> "#${hex[3]}${hex[3]}${hex[0]}${hex[0]}${hex[1]}${hex[1]}${hex[2]}${hex[2]}"
                        6 -> "#$hex"
                        8 -> "#${hex.substring(6, 8)}${hex.substring(0, 6)}"
                        else -> return null
                    }
                    Color.parseColor(normalized)
                }
                s.startsWith("rgb") -> {
                    val nums = Regex("""[\d.]+""").findAll(s).map { it.value.toFloat() }.toList()
                    if (nums.size < 3) return null
                    val r = nums[0].toInt().coerceIn(0, 255)
                    val g = nums[1].toInt().coerceIn(0, 255)
                    val b = nums[2].toInt().coerceIn(0, 255)
                    val a = if (nums.size >= 4) (nums[3] * 255f).toInt().coerceIn(0, 255) else 255
                    if (a == 0) return null
                    Color.argb(a, r, g, b)
                }
                else -> Color.parseColor(s)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun hasPerm(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "WebShell"
    }
}
