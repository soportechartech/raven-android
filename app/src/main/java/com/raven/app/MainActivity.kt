package com.raven.app

import android.annotation.SuppressLint
import android.app.Dialog
import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.progressindicator.LinearProgressIndicator
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var contentContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var swipeRefresh: RavenSwipeRefreshLayout
    private lateinit var splashOverlay: View
    private lateinit var offlineLayout: LinearLayout
    private lateinit var fullscreenContainer: FrameLayout

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var isLightTheme: Boolean = false
    private var pullRefreshLocked: Boolean = false
    private var pendingInstallApk: File? = null
    private var activeUpdateDialog: Dialog? = null

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val apk = pendingInstallApk
        if (apk != null && apk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                pendingInstallApk = null
                launchApkInstaller(apk)
            }
        }
    }

    // Dominios principales permitidos en el marco superior del WebView.
    private val allowedInternalHosts = setOf(
        "raven.wuaze.com",
        "peeplayer.com",
        "peeplayer.net",
        "pee.xtremestream.xyz",
        "peestream.com"
    )

    // Dominios externos seguros que se abren fuera de la app (tráilers, descargas oficiales).
    private val allowedExternalHosts = setOf(
        "youtube.com",
        "youtu.be",
        "vimeo.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    // Esquemas externos seguros para compartir o contactar.
    private val allowedExternalSchemes = setOf("whatsapp", "tg", "mailto")

    private val playerRouteRegex = Regex("^/(peliculas|series|miniseries)/.+")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.rootContainer)
        contentContainer = findViewById(R.id.contentContainer)
        webView = findViewById(R.id.webView)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        splashOverlay = findViewById(R.id.splashOverlay)
        offlineLayout = findViewById(R.id.offlineLayout)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)

        setupEdgeToEdgeInsets()
        applyThemeChrome(light = false)

        findViewById<Button>(R.id.retryButton).setOnClickListener {
            offlineLayout.visibility = View.GONE
            webView.visibility = View.VISIBLE
            val currentUrl = webView.url
            if (currentUrl.isNullOrBlank() || currentUrl == "about:blank") {
                webView.loadUrl(BuildConfig.SITE_URL)
            } else {
                webView.reload()
            }
        }

        swipeRefresh.setColorSchemeColors(0xFF8B5CF6.toInt())
        swipeRefresh.setProgressBackgroundColorSchemeColor(0xFF16161D.toInt())
        swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            pullRefreshLocked || customView != null || webView.scrollY > 0 || webView.canScrollVertically(-1)
        }
        swipeRefresh.setOnRefreshListener {
            webView.reload()
        }

        webView.isVerticalScrollBarEnabled = true
        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        webView.isNestedScrollingEnabled = true

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.userAgentString = "${settings.userAgentString} RavenAndroidApp/${BuildConfig.VERSION_NAME}"

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(RavenBridge(), "RavenApp")

        webView.setDownloadListener { url, _, _, _, _ ->
            if (!url.isNullOrBlank() && url.startsWith("https://")) {
                val uri = Uri.parse(url)
                val host = (uri.host ?: "").lowercase()
                if (isHostAllowed(host, allowedInternalHosts) || isHostAllowed(host, allowedExternalHosts)) {
                    openExternalUri(uri)
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                val scheme = (uri.scheme ?: "").lowercase()

                // Permite redirecciones HTTP(S) dentro de iframes (mirrors PeeStream, YouTube Shorts, Vimeo, CDNs)
                // pero bloquea esquemas maliciosos (intent://, market://) desde anuncios en iframes.
                if (request.isForMainFrame == false) {
                    return scheme !in listOf("http", "https")
                }

                if (scheme in allowedExternalSchemes) {
                    openExternalUri(uri)
                    return true
                }
                if (scheme !in listOf("http", "https")) {
                    return true
                }

                val host = (uri.host ?: "").lowercase()
                if (isHostAllowed(host, allowedInternalHosts)) {
                    return false
                }
                if (isHostAllowed(host, allowedExternalHosts)) {
                    openExternalUri(uri)
                    return true
                }
                // Bloquea redirecciones a sitios publicitarios o popups externos.
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                offlineLayout.visibility = View.GONE
                webView.visibility = View.VISIBLE
                updateSwipeRefreshEnabled(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                swipeRefresh.isRefreshing = false
                updateSwipeRefreshEnabled(url)
                if (splashOverlay.visibility == View.VISIBLE) {
                    splashOverlay.animate().alpha(0f).setDuration(260).withEndAction {
                        splashOverlay.visibility = View.GONE
                    }.start()
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                updateSwipeRefreshEnabled(url)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    swipeRefresh.isRefreshing = false
                    splashOverlay.visibility = View.GONE
                    webView.visibility = View.GONE
                    offlineLayout.visibility = View.VISIBLE
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                // Solo permite abrir target="_blank" cuando el usuario toca un enlace externo seguro
                // (ej. tráiler en YouTube o descarga en GitHub). Bloquea popups publicitarios.
                if (isUserGesture && view != null) {
                    val hit = view.hitTestResult
                    val extra = hit.extra
                    if (!extra.isNullOrBlank() && (extra.startsWith("https://") || extra.startsWith("http://"))) {
                        val uri = Uri.parse(extra)
                        val host = (uri.host ?: "").lowercase()
                        if (isHostAllowed(host, allowedExternalHosts)) {
                            openExternalUri(uri)
                        } else if (isHostAllowed(host, allowedInternalHosts)) {
                            view.loadUrl(extra)
                        }
                    }
                }
                return false
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                fullscreenContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                fullscreenContainer.visibility = View.VISIBLE
                swipeRefresh.isEnabled = false
                // En Mini Series IA (9:16 vertical) permite rotar libremente; en películas/series prioriza horizontal.
                val isMiniSeries = (webView.url ?: "").contains("/miniseries/")
                requestedOrientation = if (isMiniSeries) {
                    ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                toggleSystemBars(hide = true)
            }

            override fun onHideCustomView() {
                exitFullscreen()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> exitFullscreen()
                    webView.canGoBack() -> webView.goBack()
                    else -> finish()
                }
            }
        })

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            webView.loadUrl(BuildConfig.SITE_URL)
        }

        checkAppUpdate()
    }

    private fun setupEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, windowInsets ->
            val barsAndIme = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            contentContainer.setPadding(
                barsAndIme.left,
                barsAndIme.top,
                barsAndIme.right,
                barsAndIme.bottom
            )
            windowInsets
        }
    }

    @Suppress("DEPRECATION")
    private fun applyThemeChrome(light: Boolean) {
        isLightTheme = light
        val bgColor = if (light) Color.parseColor("#F4F4F7") else Color.parseColor("#0D0D11")
        val surfaceColor = if (light) Color.parseColor("#FFFFFF") else Color.parseColor("#16161D")
        rootContainer.setBackgroundColor(bgColor)
        swipeRefresh.setProgressBackgroundColorSchemeColor(surfaceColor)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.statusBarColor = bgColor
            window.navigationBarColor = bgColor
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = light
        controller.isAppearanceLightNavigationBars = light
    }

    private fun updateSwipeRefreshEnabled(url: String?) {
        if (customView != null || pullRefreshLocked) {
            swipeRefresh.isEnabled = false
            return
        }
        val path = try {
            Uri.parse(url ?: "").path ?: ""
        } catch (_: Exception) {
            ""
        }
        val isPlayerPage = playerRouteRegex.matches(path)
        swipeRefresh.isEnabled = !isPlayerPage
    }

    private fun openExternalUri(uri: Uri) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // No hay aplicación instalada para manejar este enlace.
        } catch (_: Exception) {
            // Ignora errores de esquema malformado.
        }
    }

    private fun isHostAllowed(host: String, list: Set<String>): Boolean {
        return list.any { domain -> host == domain || host.endsWith(".$domain") }
    }

    private fun exitFullscreen() {
        val view = customView ?: return
        fullscreenContainer.removeView(view)
        fullscreenContainer.visibility = View.GONE
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        toggleSystemBars(hide = false)
        applyThemeChrome(isLightTheme)
        updateSwipeRefreshEnabled(webView.url)
    }

    private fun toggleSystemBars(hide: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (hide) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun isNewerVersion(remote: String, current: String): Boolean {
        val rParts = remote.trimStart('v', 'V').split('.').map { it.toIntOrNull() ?: 0 }
        val cParts = current.trimStart('v', 'V').split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val cv = cParts.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    private fun cleanupOldApks() {
        try {
            val dir = File(cacheDir, "updates")
            if (dir.exists()) {
                dir.listFiles()?.forEach { it.delete() }
            }
        } catch (_: Exception) {
        }
    }

    private fun checkAppUpdate() {
        Thread {
            cleanupOldApks()
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(BuildConfig.VERSION_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "RavenAndroidApp/${BuildConfig.VERSION_NAME}")
                }
                if (conn.responseCode != 200) return@Thread
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)

                // Soporta GitHub Releases API (tag_name + assets) y fallback JSON simple (version + apk_url).
                val rawTag = json.optString("tag_name", json.optString("version", "")).trim()
                val latest = rawTag.trimStart('v', 'V')
                var apkUrl = json.optString("apk_url", "").trim()
                if (apkUrl.isEmpty()) {
                    val assets = json.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name", "")
                            val dl = asset.optString("browser_download_url", "")
                            if (name.endsWith(".apk", ignoreCase = true) && dl.startsWith("https://")) {
                                apkUrl = dl
                                break
                            }
                        }
                    }
                }
                val notes = json.optString("body", json.optString("notes", "")).trim()

                if (latest.isNotEmpty() && isNewerVersion(latest, BuildConfig.VERSION_NAME) && apkUrl.startsWith("https://")) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        showUpdateDialog(latest, apkUrl, notes)
                    }
                }
            } catch (_: Exception) {
                // Silencioso si no hay conexión o límite temporal de red.
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    private fun formatReleaseNotes(raw: String): String {
        val cleanedLines = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line ->
                val noMd = line
                    .replace("**", "")
                    .replace("__", "")
                    .replace("`", "")
                when {
                    noMd.startsWith("- ") -> "• " + noMd.removePrefix("- ").trim()
                    noMd.startsWith("* ") -> "• " + noMd.removePrefix("* ").trim()
                    else -> noMd
                }
            }
        val joined = cleanedLines.joinToString("\n")
        return if (joined.isNotEmpty()) joined else "• Mejoras de rendimiento, estabilidad y nuevas funciones en Raven."
    }

    private fun showUpdateDialog(latest: String, apkUrl: String, rawNotes: String) {
        activeUpdateDialog?.dismiss()

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_update)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val maxWidth = (420 * resources.displayMetrics.density).toInt()
        val desiredWidth = minOf((resources.displayMetrics.widthPixels * 0.90f).toInt(), maxWidth)
        dialog.window?.setLayout(desiredWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.setCanceledOnTouchOutside(true)

        val versionBadge = dialog.findViewById<TextView>(R.id.updateVersionBadge)
        val notesText = dialog.findViewById<TextView>(R.id.updateNotes)
        val progressBox = dialog.findViewById<LinearLayout>(R.id.updateProgressBox)
        val progressLabel = dialog.findViewById<TextView>(R.id.updateProgressLabel)
        val progressMeta = dialog.findViewById<TextView>(R.id.updateProgressMeta)
        val progressBar = dialog.findViewById<LinearProgressIndicator>(R.id.updateProgressBar)
        val errorText = dialog.findViewById<TextView>(R.id.updateErrorText)
        val btnLater = dialog.findViewById<TextView>(R.id.btnUpdateLater)
        val btnNow = dialog.findViewById<TextView>(R.id.btnUpdateNow)

        versionBadge.text = "v${BuildConfig.VERSION_NAME}  →  v$latest"
        notesText.text = formatReleaseNotes(rawNotes)

        val cancelled = AtomicBoolean(false)
        var isDownloading = false
        var downloadedFile: File? = null

        btnLater.setOnClickListener {
            if (isDownloading) {
                cancelled.set(true)
            }
            dialog.dismiss()
        }

        btnNow.setOnClickListener {
            val ready = downloadedFile
            if (ready != null && ready.exists()) {
                triggerApkInstall(ready, errorText, btnNow)
                return@setOnClickListener
            }
            if (isDownloading) return@setOnClickListener

            isDownloading = true
            cancelled.set(false)
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            errorText.visibility = View.GONE
            progressBox.visibility = View.VISIBLE
            progressLabel.text = "Conectando con el servidor…"
            progressMeta.text = ""
            progressBar.isIndeterminate = true
            btnNow.isEnabled = false
            btnNow.alpha = 0.65f
            btnNow.text = "Descargando…"
            btnLater.text = "Cancelar"

            downloadApkInApp(
                apkUrl = apkUrl,
                version = latest,
                cancelled = cancelled,
                onProgress = { downloadedBytes, totalBytes ->
                    runOnUiThread {
                        if (!dialog.isShowing || cancelled.get()) return@runOnUiThread
                        val mbDone = downloadedBytes / (1024.0 * 1024.0)
                        if (totalBytes > 0) {
                            val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            val mbTotal = totalBytes / (1024.0 * 1024.0)
                            progressBar.isIndeterminate = false
                            progressBar.setProgressCompat(pct, true)
                            progressLabel.text = "Descargando Raven v$latest…"
                            progressMeta.text = String.format(Locale.US, "%d%% · %.1f / %.1f MB", pct, mbDone, mbTotal)
                        } else {
                            progressBar.isIndeterminate = true
                            progressLabel.text = "Descargando Raven v$latest…"
                            progressMeta.text = String.format(Locale.US, "%.1f MB", mbDone)
                        }
                    }
                },
                onSuccess = { apkFile ->
                    runOnUiThread {
                        isDownloading = false
                        downloadedFile = apkFile
                        if (!dialog.isShowing) return@runOnUiThread
                        dialog.setCancelable(true)
                        progressBar.isIndeterminate = false
                        progressBar.setProgressCompat(100, true)
                        progressLabel.text = "Descarga completada"
                        progressMeta.text = "100%"
                        btnNow.isEnabled = true
                        btnNow.alpha = 1f
                        btnNow.text = "Instalar ahora"
                        btnLater.text = "Cerrar"
                        triggerApkInstall(apkFile, errorText, btnNow)
                    }
                },
                onError = { message ->
                    runOnUiThread {
                        isDownloading = false
                        if (!dialog.isShowing) return@runOnUiThread
                        dialog.setCancelable(true)
                        dialog.setCanceledOnTouchOutside(true)
                        progressBox.visibility = View.GONE
                        errorText.visibility = View.VISIBLE
                        errorText.text = message
                        btnNow.isEnabled = true
                        btnNow.alpha = 1f
                        btnNow.text = "Reintentar"
                        btnLater.text = "Más tarde"
                    }
                }
            )
        }

        activeUpdateDialog = dialog
        dialog.show()
    }

    private fun downloadApkInApp(
        apkUrl: String,
        version: String,
        cancelled: AtomicBoolean,
        onProgress: (Long, Long) -> Unit,
        onSuccess: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        Thread {
            var conn: HttpURLConnection? = null
            var tempFile: File? = null
            try {
                var currentUrl = apkUrl
                var redirects = 0
                while (redirects < 6) {
                    conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000
                        readTimeout = 20000
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "RavenAndroidApp/${BuildConfig.VERSION_NAME}")
                    }
                    val code = conn.responseCode
                    if (code in 301..308 && code != 304) {
                        val next = conn.getHeaderField("Location")
                        conn.disconnect()
                        if (next.isNullOrBlank()) throw IllegalStateException("Redirección sin destino")
                        currentUrl = URL(URL(currentUrl), next).toString()
                        redirects++
                    } else {
                        break
                    }
                }

                val activeConn = conn ?: throw IllegalStateException("No se pudo conectar")
                if (activeConn.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("El servidor respondió con código ${activeConn.responseCode}")
                }

                val totalBytes = activeConn.contentLengthLong
                val updatesDir = File(cacheDir, "updates").apply { mkdirs() }
                val safeVer = version.replace(Regex("[^0-9A-Za-z._-]"), "")
                val outFile = File(updatesDir, "Raven-v$safeVer.apk")
                tempFile = File(updatesDir, "Raven-v$safeVer.tmp")

                var downloaded = 0L
                var lastEmit = 0L
                activeConn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            if (cancelled.get()) {
                                tempFile?.delete()
                                return@Thread
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L || (totalBytes > 0 && downloaded >= totalBytes)) {
                                lastEmit = now
                                onProgress(downloaded, totalBytes)
                            }
                        }
                        output.flush()
                    }
                }

                if (cancelled.get()) {
                    tempFile?.delete()
                    return@Thread
                }

                // Valida firma ZIP ("PK") para asegurar que es un APK íntegro y no un error HTML.
                val header = ByteArray(2)
                tempFile.inputStream().use { it.read(header) }
                if (downloaded < 100_000L || header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) {
                    tempFile.delete()
                    throw IllegalStateException("El archivo descargado no es un instalador válido.")
                }

                if (outFile.exists()) outFile.delete()
                if (!tempFile.renameTo(outFile)) {
                    tempFile.copyTo(outFile, overwrite = true)
                    tempFile.delete()
                }
                onSuccess(outFile)
            } catch (e: Exception) {
                tempFile?.delete()
                if (!cancelled.get()) {
                    onError("No se pudo descargar la actualización. Revisá tu conexión e intentá de nuevo.")
                }
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    private fun triggerApkInstall(apkFile: File, errorText: TextView, btnNow: TextView) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            errorText.visibility = View.VISIBLE
            errorText.text = "Activá “Permitir desde esta fuente” para Raven y volvé atrás: la instalación arrancará sola."
            btnNow.text = "Permitir e instalar"
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
                installPermissionLauncher.launch(intent)
            } catch (_: Exception) {
                errorText.text = "Habilitá el permiso de instalación para Raven en Ajustes y tocá Instalar ahora."
            }
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            val apkUri = FileProvider.getUriForFile(
                this,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            // Si algún fabricante bloquea el intent, mantiene el diálogo para reintentar.
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && customView != null) {
            try {
                enterPictureInPictureMode(PictureInPictureParams.Builder().build())
            } catch (_: Exception) {
                // El dispositivo no soporta PiP o fue denegado por el usuario.
            }
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (!isInPictureInPictureMode && customView != null) {
            toggleSystemBars(hide = true)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) {
            webView.onPause()
        }
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        try {
            activeUpdateDialog?.dismiss()
            activeUpdateDialog = null
            webView.stopLoading()
            webView.removeJavascriptInterface("RavenApp")
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.clearHistory()
            webView.removeAllViews()
            webView.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    inner class RavenBridge {
        @JavascriptInterface
        fun share(title: String?, text: String?, url: String?) {
            val cleanUrl = (url ?: "").trim()
            if (!cleanUrl.startsWith("https://") && !cleanUrl.startsWith("http://")) return
            val shareBody = buildString {
                if (!text.isNullOrBlank()) {
                    append(text.trim())
                    append("\n")
                }
                append(cleanUrl)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, title?.trim().orEmpty().ifEmpty { "Raven" })
                    putExtra(Intent.EXTRA_TEXT, shareBody)
                }
                try {
                    startActivity(Intent.createChooser(sendIntent, "Compartir en…"))
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun setTheme(mode: String?) {
            val light = mode?.equals("light", ignoreCase = true) == true
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    applyThemeChrome(light)
                }
            }
        }

        @JavascriptInterface
        fun setPullToRefreshLocked(locked: Boolean) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    pullRefreshLocked = locked
                    updateSwipeRefreshEnabled(webView.url)
                }
            }
        }
    }
}
