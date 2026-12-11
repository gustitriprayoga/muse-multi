package com.museai.container

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.MimeTypeMap
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.museai.container.ui.MuseAccount
import com.museai.container.ui.MuseUsageQuota
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.util.UUID

class MuseWebViewManager {
    private val cachedWebViews = LinkedHashMap<String, WebView>(4, 0.75f, true)
    private val progressCallbacks = mutableMapOf<String, (Int) -> Unit>()
    private val usageCallbacks = mutableMapOf<String, (MuseUsageQuota, Boolean) -> Unit>()
    private val syncFailedCallbacks = mutableMapOf<String, () -> Unit>()
    private val rendererGoneCallbacks = mutableMapOf<String, () -> Unit>()
    private val identityCallbacks = mutableMapOf<String, (String) -> Unit>()
    private val sessionStatusCallbacks = mutableMapOf<String, (String?, String?, Boolean) -> Unit>()
    private val incomingMessageCallbacks = mutableMapOf<String, (String) -> Unit>()
    private val approvalsCallbacks = mutableMapOf<String, (Int) -> Unit>()
    private val scheduledTasksCallbacks = mutableMapOf<String, (List<String>) -> Unit>()
    private val pendingBlobDownloads = mutableMapOf<String, PendingBlobDownload>()
    private val activeBlobDownloads = mutableMapOf<String, ActiveBlobDownload>()

    private data class PendingBlobDownload(
        val fileName: String,
        val mimeType: String
    )

    private class ActiveBlobDownload(
        val fileName: String,
        val mimeType: String,
        val output: OutputStream,
        val mediaStoreUri: Uri?,
        val legacyFile: File?
    ) {
        @Volatile var writeFailed: Boolean = false
    }

    fun setAccountEventCallbacks(
        accountId: String,
        onIdentityDetected: (String) -> Unit,
        onSessionStatus: (vmState: String?, vmName: String?, expired: Boolean) -> Unit,
        onIncomingMessage: (String) -> Unit,
        onApprovalsUpdated: (Int) -> Unit,
        onScheduledTasksUpdated: (List<String>) -> Unit
    ) {
        identityCallbacks[accountId] = onIdentityDetected
        sessionStatusCallbacks[accountId] = onSessionStatus
        incomingMessageCallbacks[accountId] = onIncomingMessage
        approvalsCallbacks[accountId] = onApprovalsUpdated
        scheduledTasksCallbacks[accountId] = onScheduledTasksUpdated
    }

    fun triggerWebAction(accountId: String, testId: String): Boolean {
        val webView = cachedWebViews[accountId] ?: return false
        val safeId = JSONObject.quote(testId)
        webView.post {
            webView.evaluateJavascript(
                "(function(){var el=document.querySelector('[data-testid='+$safeId+']');if(el){el.click();return true;}return false;})()",
                null
            )
        }
        return true
    }

    val isMultiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    val warmAccountIds: Set<String>
        get() = cachedWebViews.keys.toSet()

    val warmCount: Int
        get() = cachedWebViews.size

    fun accountsWithCookies(accountIds: List<String>): Set<String> {
        if (!isMultiProfileSupported) return emptySet()
        val store = ProfileStore.getInstance()
        return buildSet {
            accountIds.forEach { id ->
                val hasCookie = runCatching {
                    store.getProfile(id)?.cookieManager?.hasCookies() == true
                }.getOrDefault(false)
                if (hasCookie) add(id)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun getOrCreateWebView(
        context: Context,
        account: MuseAccount,
        onProgressChanged: (Int) -> Unit,
        onUsageCaptured: (MuseUsageQuota, isManual: Boolean) -> Unit,
        onUsageSyncFailed: () -> Unit,
        onRendererGone: () -> Unit,
        onShowFileChooser: (
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: WebChromeClient.FileChooserParams
        ) -> Boolean
    ): WebView {
        progressCallbacks[account.id] = onProgressChanged
        usageCallbacks[account.id] = onUsageCaptured
        syncFailedCallbacks[account.id] = onUsageSyncFailed
        rendererGoneCallbacks[account.id] = onRendererGone
        pauseOtherWebViews(exceptId = account.id)

        cachedWebViews[account.id]?.let { existing ->
            (existing.parent as? ViewGroup)?.removeView(existing)
            existing.post {
                existing.resumeTimers()
                existing.onResume()
                existing.requestLayout()
                existing.invalidate()
                if (existing.url.isNullOrBlank() || existing.url == "about:blank") {
                    existing.loadUrl(account.targetUrl)
                } else {
                    existing.evaluateJavascript("window.__museSyncUsageNow && window.__museSyncUsageNow(false)", null)
                }
            }
            return existing
        }

        evictOldestWarmIfNeeded(exceptId = account.id)

        if (isMultiProfileSupported) {
            ProfileStore.getInstance().getOrCreateProfile(account.id)
        }

        val webView = WebView(context).apply {
            // Assign isolated profile immediately before touching WebSettings or navigation
            configureIsolatedProfile(this, account.id)

            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0xFF060A07.toInt())
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS

            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    val wv = v as? WebView ?: return
                    nudgeWebViewPaint(wv)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    (v as? WebView)?.onPause()
                }
            })

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
            }

            addJavascriptInterface(MuseUsageBridge(account.id, context.applicationContext), "MuseContainerBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: return false
                    if (scheme == "https" || scheme == "http") {
                        return false
                    }
                    if ((scheme == "blob" || scheme == "data") && view != null) {
                        startBlobOrDataDownload(
                            webView = view,
                            context = view.context,
                            url = uri.toString(),
                            contentDisposition = "",
                            mimeType = ""
                        )
                        return true
                    }
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    }
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (view != null && url?.contains("muse.ai", ignoreCase = true) == true) {
                        view.evaluateJavascript(USAGE_OBSERVER_JS, null)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    destroyWebView(account.id, clearCache = false)
                    rendererGoneCallbacks[account.id]?.invoke()
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressCallbacks[account.id]?.invoke(newProgress)
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    if (filePathCallback == null || fileChooserParams == null) {
                        return false
                    }
                    return onShowFileChooser(filePathCallback, fileChooserParams)
                }
            }

            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                enqueueDownload(
                    webView = this,
                    context = context,
                    profileId = account.id,
                    url = url,
                    userAgent = userAgent,
                    contentDisposition = contentDisposition,
                    mimeType = mimetype
                )
            }
        }

        cachedWebViews[account.id] = webView
        return webView
    }

    private fun configureIsolatedProfile(webView: WebView, profileId: String) {
        if (isMultiProfileSupported) {
            val profile = ProfileStore.getInstance().getOrCreateProfile(profileId)
            WebViewCompat.setProfile(webView, profileId)
            profile.cookieManager.setAcceptCookie(true)
            profile.cookieManager.setAcceptThirdPartyCookies(webView, true)
        } else {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)
        }
    }

    private fun enqueueDownload(
        webView: WebView,
        context: Context,
        profileId: String,
        url: String,
        userAgent: String,
        contentDisposition: String,
        mimeType: String
    ) {
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme == "blob" || scheme == "data") {
            startBlobOrDataDownload(webView, context, url, contentDisposition, mimeType)
            return
        }
        if (scheme != "https" && scheme != "http") {
            Toast.makeText(
                context,
                "Unduhan skema $scheme belum didukung langsung.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        runCatching {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val cookie = if (isMultiProfileSupported) {
                runCatching { ProfileStore.getInstance().getProfile(profileId) }
                    .getOrNull()
                    ?.cookieManager
                    ?.getCookie(url)
            } else {
                CookieManager.getInstance().getCookie(url)
            }

            val request = DownloadManager.Request(uri).apply {
                setMimeType(mimeType)
                if (!cookie.isNullOrBlank()) {
                    addRequestHeader("Cookie", cookie)
                }
                if (userAgent.isNotBlank()) {
                    addRequestHeader("User-Agent", userAgent)
                }
                setTitle(fileName)
                setDescription("Mengunduh dari Muse AI")
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            }

            val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.enqueue(request)
            Toast.makeText(context, "Mengunduh $fileName", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, "Gagal memulai unduhan", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startBlobOrDataDownload(
        webView: WebView,
        context: Context,
        url: String,
        contentDisposition: String,
        mimeType: String
    ) {
        val cleanMimeType = mimeType.substringBefore(';').trim().ifBlank {
            "application/octet-stream"
        }
        val fileName = guessDownloadFileName(url, contentDisposition, cleanMimeType)
        val token = UUID.randomUUID().toString()
        synchronized(pendingBlobDownloads) {
            pendingBlobDownloads[token] = PendingBlobDownload(fileName, cleanMimeType)
        }
        Toast.makeText(context, "Mengunduh $fileName", Toast.LENGTH_SHORT).show()

        val js = """
            (async function() {
              var token = ${JSONObject.quote(token)};
              try {
                var response = await fetch(${JSONObject.quote(url)});
                if (!response.ok) throw new Error('HTTP ' + response.status);
                var blob = await response.blob();
                var bytes = new Uint8Array(await blob.arrayBuffer());
                window.MuseContainerBridge.onBlobDownloadStart(token, blob.type || '');
                var chunkSize = 196605;
                for (var i = 0; i < bytes.length; i += chunkSize) {
                  var slice = bytes.subarray(i, Math.min(i + chunkSize, bytes.length));
                  var binary = '';
                  for (var j = 0; j < slice.length; j += 32768) {
                    binary += String.fromCharCode.apply(
                      null,
                      slice.subarray(j, Math.min(j + 32768, slice.length))
                    );
                  }
                  window.MuseContainerBridge.onBlobDownloadChunk(token, btoa(binary));
                }
                window.MuseContainerBridge.onBlobDownloadFinish(token);
              } catch (e) {
                window.MuseContainerBridge.onBlobDownloadError(
                  token,
                  String(e && e.message ? e.message : e)
                );
              }
            })();
        """.trimIndent()
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun guessDownloadFileName(
        url: String,
        contentDisposition: String,
        mimeType: String
    ): String {
        var candidate = Regex("""filename\*=UTF-8''([^;]+)""", RegexOption.IGNORE_CASE)
            .find(contentDisposition)?.groupValues?.getOrNull(1)
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?: Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE)
                .find(contentDisposition)?.groupValues?.getOrNull(1)

        if (candidate.isNullOrBlank()) {
            candidate = runCatching {
                URLUtil.guessFileName(url, contentDisposition, mimeType)
            }.getOrNull()
        }

        var fileName = candidate.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .trim()
            .trim('.')

        val genericNames = setOf("", "blob", "blob.bin", "download", "download.bin", "data", "data.bin")
        if (fileName.lowercase() in genericNames) {
            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
                ?: when (mimeType.lowercase()) {
                    "video/mp4" -> "mp4"
                    "image/png" -> "png"
                    "image/jpeg" -> "jpg"
                    "application/pdf" -> "pdf"
                    "application/zip" -> "zip"
                    else -> "bin"
                }
            fileName = "muse-download-${System.currentTimeMillis()}.$extension"
        } else if (!fileName.contains('.')) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.let { extension ->
                fileName = "$fileName.$extension"
            }
        }
        return fileName
    }

    private fun beginBlobDownload(context: Context, token: String, detectedMimeType: String?) {
        val originalPending = synchronized(pendingBlobDownloads) {
            pendingBlobDownloads.remove(token)
        } ?: return
        val detectedMime = detectedMimeType.orEmpty().substringBefore(';').trim()
        val pending = if (
            originalPending.mimeType == "application/octet-stream" && detectedMime.isNotBlank()
        ) {
            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(detectedMime)
            val adjustedName = if (
                extension != null && originalPending.fileName.endsWith(".bin", ignoreCase = true)
            ) {
                originalPending.fileName.dropLast(4) + "." + extension
            } else {
                originalPending.fileName
            }
            PendingBlobDownload(adjustedName, detectedMime)
        } else {
            originalPending
        }

        runCatching {
            val active = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, pending.fileName)
                    put(MediaStore.Downloads.MIME_TYPE, pending.mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values
                ) ?: error("Tidak dapat membuat file di Downloads")
                val output = context.contentResolver.openOutputStream(uri)
                    ?: error("Tidak dapat membuka file tujuan")
                ActiveBlobDownload(pending.fileName, pending.mimeType, output, uri, null)
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: context.filesDir
                if (!dir.exists()) dir.mkdirs()
                var file = File(dir, pending.fileName)
                var index = 1
                while (file.exists()) {
                    val base = pending.fileName.substringBeforeLast('.', pending.fileName)
                    val ext = pending.fileName.substringAfterLast('.', "")
                    file = File(dir, if (ext.isBlank()) "$base ($index)" else "$base ($index).$ext")
                    index++
                }
                ActiveBlobDownload(
                    pending.fileName,
                    pending.mimeType,
                    FileOutputStream(file),
                    null,
                    file
                )
            }
            synchronized(activeBlobDownloads) {
                activeBlobDownloads[token] = active
            }
        }.onFailure {
            showToast(context, "Gagal memulai unduhan blob")
        }
    }

    private fun writeBlobDownloadChunk(token: String, base64Chunk: String) {
        val active = synchronized(activeBlobDownloads) { activeBlobDownloads[token] } ?: return
        runCatching {
            synchronized(active) {
                active.output.write(Base64.decode(base64Chunk, Base64.DEFAULT))
            }
        }.onFailure {
            active.writeFailed = true
        }
    }

    private fun finishBlobDownload(context: Context, token: String) {
        val active = synchronized(activeBlobDownloads) {
            activeBlobDownloads.remove(token)
        } ?: return
        runCatching {
            check(!active.writeFailed) { "Sebagian data unduhan gagal ditulis" }
            synchronized(active) {
                active.output.flush()
                active.output.close()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && active.mediaStoreUri != null) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                context.contentResolver.update(active.mediaStoreUri, values, null, null)
            }
            showToast(context, "Unduhan selesai: ${active.fileName}")
        }.onFailure {
            cleanupBlobDownload(context, active)
            showToast(context, "Gagal menyelesaikan unduhan blob")
        }
    }

    private fun failBlobDownload(context: Context, token: String, message: String?) {
        synchronized(pendingBlobDownloads) { pendingBlobDownloads.remove(token) }
        val active = synchronized(activeBlobDownloads) {
            activeBlobDownloads.remove(token)
        }
        if (active != null) cleanupBlobDownload(context, active)
        showToast(
            context,
            if (message.isNullOrBlank()) "Gagal mengunduh file blob"
            else "Gagal mengunduh file blob: $message"
        )
    }

    private fun cleanupBlobDownload(context: Context, active: ActiveBlobDownload) {
        runCatching { active.output.close() }
        active.mediaStoreUri?.let { uri ->
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
        active.legacyFile?.let { file -> runCatching { file.delete() } }
    }

    private fun showToast(context: Context, message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    fun pauseOtherWebViews(exceptId: String? = null) {
        cachedWebViews.forEach { (id, webView) ->
            if (id != exceptId) {
                runCatching { webView.onPause() }
            }
        }
    }

    fun pauseAllWebViews() {
        pauseOtherWebViews(exceptId = null)
    }

    fun resumeActiveWebView(accountId: String) {
        val webView = cachedWebViews[accountId] ?: return
        runCatching {
            nudgeWebViewPaint(webView)
        }
    }

    private fun nudgeWebViewPaint(webView: WebView) {
        webView.resumeTimers()
        webView.onResume()
        webView.post {
            webView.requestLayout()
            webView.invalidate()
            webView.evaluateJavascript(
                "(function(){try{requestAnimationFrame(function(){if(document.documentElement){document.documentElement.style.opacity='0.999';requestAnimationFrame(function(){document.documentElement.style.opacity='';});}});}catch(e){}})()",
                null
            )
        }
    }

    private fun evictOldestWarmIfNeeded(exceptId: String) {
        while (cachedWebViews.size >= MAX_WARM_WEBVIEWS) {
            val victim = cachedWebViews.keys.firstOrNull { it != exceptId } ?: break
            destroyWebView(victim, clearCache = false)
        }
    }

    fun flushAllCookies() {
        if (isMultiProfileSupported) {
            val store = ProfileStore.getInstance()
            cachedWebViews.keys.forEach { id ->
                runCatching { store.getProfile(id)?.cookieManager?.flush() }
            }
        } else {
            runCatching { CookieManager.getInstance().flush() }
        }
    }

    fun destroyWebView(profileId: String, clearCache: Boolean = true) {
        progressCallbacks.remove(profileId)
        usageCallbacks.remove(profileId)
        syncFailedCallbacks.remove(profileId)
        rendererGoneCallbacks.remove(profileId)
        val webView = cachedWebViews.remove(profileId) ?: return
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.clearHistory()
        if (clearCache) {
            webView.clearCache(true)
        }
        webView.removeAllViews()
        webView.destroy()
    }

    fun resetOrDeleteProfile(profileId: String) {
        destroyWebView(profileId, clearCache = true)

        if (isMultiProfileSupported) {
            val profileStore = ProfileStore.getInstance()
            val profile = runCatching { profileStore.getProfile(profileId) }.getOrNull()
            if (profile != null) {
                profile.cookieManager.removeAllCookies(null)
                profile.cookieManager.flush()
                profile.webStorage.deleteAllData()
                runCatching { profileStore.deleteProfile(profileId) }
            }
        } else {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
            WebStorage.getInstance().deleteAllData()
        }
    }

    fun destroyAll() {
        val keys = cachedWebViews.keys.toList()
        keys.forEach { destroyWebView(it, clearCache = false) }
    }

    fun scanUsageNow(webView: WebView) {
        webView.evaluateJavascript(USAGE_OBSERVER_JS) {
            webView.evaluateJavascript("window.__museSyncUsageNow && window.__museSyncUsageNow(true)", null)
        }
    }

    private inner class MuseUsageBridge(
        private val accountId: String,
        private val appContext: Context
    ) {
        @JavascriptInterface
        fun onBlobDownloadStart(token: String, detectedMimeType: String?) {
            beginBlobDownload(appContext, token, detectedMimeType)
        }

        @JavascriptInterface
        fun onBlobDownloadChunk(token: String, base64Chunk: String) {
            writeBlobDownloadChunk(token, base64Chunk)
        }

        @JavascriptInterface
        fun onBlobDownloadFinish(token: String) {
            finishBlobDownload(appContext, token)
        }

        @JavascriptInterface
        fun onBlobDownloadError(token: String, message: String?) {
            failBlobDownload(appContext, token, message)
        }

        @JavascriptInterface
        fun onUsageParsed(jsonPayload: String, isManual: Boolean) {
            val parsed = runCatching {
                val obj = JSONObject(jsonPayload)
                MuseUsageQuota(
                    planName = obj.optString("planName", "").trim(),
                    weeklyUsedPercent = if (obj.has("weeklyUsedPercent") && !obj.isNull("weeklyUsedPercent")) {
                        obj.optInt("weeklyUsedPercent").coerceIn(0, 100)
                    } else {
                        null
                    },
                    weeklyResetText = obj.optString("weeklyResetText", "").trim(),
                    additionalUsedPercent = if (obj.has("additionalUsedPercent") && !obj.isNull("additionalUsedPercent")) {
                        obj.optInt("additionalUsedPercent").coerceIn(0, 100)
                    } else {
                        null
                    },
                    additionalLeftText = obj.optString("additionalLeftText", "").trim(),
                    additionalPermanent = obj.optBoolean("additionalPermanent", false),
                    syncedAtEpochMs = System.currentTimeMillis()
                )
            }.getOrNull() ?: return

            if (parsed.weeklyUsedPercent == null && parsed.additionalUsedPercent == null) return

            val webView = cachedWebViews[accountId]
            if (webView != null) {
                webView.post {
                    usageCallbacks[accountId]?.invoke(parsed, isManual)
                }
            } else {
                usageCallbacks[accountId]?.invoke(parsed, isManual)
            }
        }

        @JavascriptInterface
        fun onSyncFailed() {
            val webView = cachedWebViews[accountId]
            if (webView != null) {
                webView.post {
                    syncFailedCallbacks[accountId]?.invoke()
                }
            } else {
                syncFailedCallbacks[accountId]?.invoke()
            }
        }

        @JavascriptInterface
        fun onIdentityDetected(name: String) {
            val clean = name.trim()
            if (clean.isEmpty()) return
            postToWebView { identityCallbacks[accountId]?.invoke(clean) }
        }

        @JavascriptInterface
        fun onSessionStatus(vmState: String?, vmName: String?, expired: Boolean) {
            val cleanState = vmState?.trim()?.takeIf { it.isNotEmpty() }
            val cleanName = vmName?.trim()?.takeIf { it.isNotEmpty() }
            postToWebView { sessionStatusCallbacks[accountId]?.invoke(cleanState, cleanName, expired) }
        }

        @JavascriptInterface
        fun onIncomingMessage(preview: String) {
            val clean = preview.trim()
            postToWebView { incomingMessageCallbacks[accountId]?.invoke(clean) }
        }

        @JavascriptInterface
        fun onApprovalsUpdated(count: Int) {
            postToWebView { approvalsCallbacks[accountId]?.invoke(count.coerceAtLeast(0)) }
        }

        @JavascriptInterface
        fun onScheduledTasksUpdated(tasksJson: String) {
            val list = runCatching {
                val arr = org.json.JSONArray(tasksJson)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optString(i, "").trim()
                        if (item.isNotEmpty()) add(item)
                    }
                }
            }.getOrDefault(emptyList())
            postToWebView { scheduledTasksCallbacks[accountId]?.invoke(list) }
        }

        private fun postToWebView(block: () -> Unit) {
            val webView = cachedWebViews[accountId]
            if (webView != null) {
                webView.post(block)
            } else {
                block()
            }
        }
    }

    companion object {
        private const val MAX_WARM_WEBVIEWS = 3
        private val USAGE_OBSERVER_JS = """
            (function() {
              if (!location.hostname || location.hostname.indexOf('muse.ai') === -1) return;

              var FALLBACK_SUB_ACTION_ID = '406cd44441421b58cea8309747129141947de9f499';

              function parseSubscriptionObject(sub) {
                if (!sub || typeof sub !== 'object') return null;
                var usage = sub.usage || {};
                var weeklyPct = typeof usage.percentUsed === 'number' ? Math.round(usage.percentUsed) : null;
                if (weeklyPct === null && typeof sub.usageRowValueLabel === 'string') {
                  var wm = sub.usageRowValueLabel.match(/(\d{1,3})\s*%/);
                  if (wm) weeklyPct = parseInt(wm[1], 10);
                }

                var resetText = '';
                if (typeof sub.statusSubtitle === 'string' && sub.statusSubtitle.trim()) {
                  resetText = sub.statusSubtitle
                    .replace(/^weekly\s+limit\s+resets?(?:\s+on)?\s+/i, '')
                    .replace(/^resets?(?:\s+on)?\s+/i, '')
                    .trim();
                } else if (typeof usage.resetsAt === 'number' && usage.resetsAt > 0) {
                  try {
                    var d = new Date(usage.resetsAt * 1000);
                    resetText = d.toLocaleDateString('en-US', { month: 'short', day: 'numeric' });
                  } catch (e) {}
                }

                var planName = '';
                if (typeof sub.usageRowLabel === 'string' && sub.usageRowLabel.trim()) {
                  planName = sub.usageRowLabel.trim();
                } else if (sub.tier && typeof sub.tier.name === 'string') {
                  planName = sub.tier.name.trim();
                }

                var addPct = null;
                var addLeft = '';
                if (typeof sub.topupRowValueLabel === 'string' && sub.topupRowValueLabel.trim()) {
                  var am = sub.topupRowValueLabel.match(/(\d{1,3})\s*%\s*used(?:\s*\(([^)]+)\))?/i);
                  if (am) {
                    addPct = parseInt(am[1], 10);
                    if (am[2]) addLeft = am[2].trim();
                  } else {
                    addLeft = sub.topupRowValueLabel.trim();
                  }
                }
                if (addPct === null && typeof sub.topupTotal === 'number' && sub.topupTotal > 0 && typeof sub.topupBalance === 'number') {
                  addPct = Math.max(0, Math.min(100, Math.round((1 - (sub.topupBalance / sub.topupTotal)) * 100)));
                }
                var addPermanent = !!(
                  (typeof sub.topupTotal === 'number' && sub.topupTotal > 0) ||
                  (typeof sub.topupBalance === 'number' && sub.topupBalance > 0) ||
                  (typeof sub.topupRowLabel === 'string' && sub.topupRowLabel.trim())
                );

                if (weeklyPct === null && addPct === null) return null;
                return {
                  planName: planName,
                  weeklyUsedPercent: weeklyPct,
                  weeklyResetText: resetText,
                  additionalUsedPercent: addPct,
                  additionalLeftText: addLeft,
                  additionalPermanent: addPermanent
                };
              }

              function parseRscText(text) {
                if (!text || text.indexOf('"subscription"') === -1) return null;
                var lines = text.split(/\r?\n/);
                for (var i = 0; i < lines.length; i++) {
                  var line = lines[i].trim();
                  var colonIdx = line.indexOf(':');
                  var jsonPart = colonIdx > 0 && colonIdx <= 4 ? line.slice(colonIdx + 1) : line;
                  if (jsonPart.charAt(0) !== '{') continue;
                  try {
                    var parsed = JSON.parse(jsonPart);
                    if (parsed && parsed.subscription) {
                      return parseSubscriptionObject(parsed.subscription);
                    }
                  } catch (e) {}
                }
                return null;
              }

              function extractDomUsage() {
                var body = document.body;
                if (!body) return null;
                var rawText = body.innerText || '';
                if (!rawText || (rawText.indexOf('% used') === -1 && rawText.indexOf('Weekly limit') === -1)) {
                  return null;
                }

                var lines = rawText.split(/\r?\n/).map(function(s) { return s.trim(); }).filter(Boolean);
                var usageIdx = -1;
                for (var i = 0; i < lines.length; i++) {
                  if (/^usage$/i.test(lines[i])) {
                    usageIdx = i;
                    break;
                  }
                }

                var slice = usageIdx >= 0 ? lines.slice(usageIdx + 1, usageIdx + 24) : lines;
                var endIdx = slice.length;
                for (var j = 0; j < slice.length; j++) {
                  if (/^(language|appearance|meta account|redeem invite code)$/i.test(slice[j])) {
                    endIdx = j;
                    break;
                  }
                }
                var block = slice.slice(0, endIdx);
                var addIdx = -1;
                for (var k = 0; k < block.length; k++) {
                  if (/additional\s+tokens/i.test(block[k])) {
                    addIdx = k;
                    break;
                  }
                }

                var weeklyLines = addIdx >= 0 ? block.slice(0, addIdx) : block;
                var addLines = addIdx >= 0 ? block.slice(addIdx) : [];

                var weeklyText = weeklyLines.join('\n');
                var addText = addLines.join('\n');

                var weeklyPctMatch = weeklyText.match(/(\d{1,3})\s*%\s*used/i);
                var weeklyResetMatch = weeklyText.match(/weekly\s+limit\s+resets?(?:\s+on)?\s+([^\n]+)/i);
                var planName = '';
                for (var p = 0; p < weeklyLines.length; p++) {
                  var line = weeklyLines[p];
                  if (/%|\bweekly\b|\bupgrade\b|\bnever expires\b/i.test(line)) continue;
                  if (line.length >= 2 && line.length <= 36) {
                    planName = line;
                    break;
                  }
                }

                var addPctMatch = addText.match(/(\d{1,3})\s*%\s*used(?:\s*\(([^)]+)\))?/i);
                var addLeftMatch = addText.match(/\(([^)]*(?:left|tokens)[^)]*)\)/i);
                var addPermanent = /never\s+expires/i.test(addText);

                var weeklyPct = weeklyPctMatch ? parseInt(weeklyPctMatch[1], 10) : null;
                var addPct = addPctMatch ? parseInt(addPctMatch[1], 10) : null;
                if (weeklyPct === null && addPct === null) return null;

                return {
                  planName: planName,
                  weeklyUsedPercent: weeklyPct,
                  weeklyResetText: weeklyResetMatch ? weeklyResetMatch[1].trim() : '',
                  additionalUsedPercent: addPct,
                  additionalLeftText: addPctMatch && addPctMatch[2]
                    ? addPctMatch[2].trim()
                    : (addLeftMatch ? addLeftMatch[1].trim() : ''),
                  additionalPermanent: addPermanent
                };
              }

              function emitQuota(parsed, isManual) {
                if (!parsed) return false;
                var key = JSON.stringify(parsed);
                if (isManual || window.__museLastUsagePayload !== key) {
                  window.__museLastUsagePayload = key;
                  if (window.MuseContainerBridge && window.MuseContainerBridge.onUsageParsed) {
                    window.MuseContainerBridge.onUsageParsed(key, !!isManual);
                  }
                }
                return true;
              }

              async function resolveSubscriptionActionId() {
                if (window.__museSubActionId) return window.__museSubActionId;
                try {
                  var scripts = document.querySelectorAll('script[src*="/_next/static/"]');
                  for (var i = 0; i < scripts.length; i++) {
                    var src = scripts[i].src;
                    if (!src) continue;
                    try {
                      var res = await window.__museRawFetch(src, { cache: 'force-cache' });
                      var txt = await res.text();
                      var m = txt.match(/["']([0-9a-f]{40,42})["'][^;\n]{0,120}"fetchSubscriptionAction"/);
                      if (m && m[1]) {
                        window.__museSubActionId = m[1];
                        return m[1];
                      }
                    } catch (e) {}
                  }
                } catch (e) {}
                return FALLBACK_SUB_ACTION_ID;
              }

              async function fetchQuotaDirect(isManual) {
                if (window.__museQuotaFetching) return false;
                window.__museQuotaFetching = true;
                try {
                  var actionId = await resolveSubscriptionActionId();
                  var res = await window.__museRawFetch('/', {
                    method: 'POST',
                    credentials: 'include',
                    headers: {
                      'Accept': 'text/x-component',
                      'Content-Type': 'text/plain;charset=UTF-8',
                      'Next-Action': actionId
                    },
                    body: JSON.stringify([{ includeAgreement: false }])
                  });
                  if (res && res.ok) {
                    var txt = await res.text();
                    var parsed = parseRscText(txt);
                    if (parsed) {
                      return emitQuota(parsed, isManual);
                    }
                  }
                } catch (e) {
                } finally {
                  window.__museQuotaFetching = false;
                }
                return false;
              }

              window.__museSyncUsageNow = async function(isManual) {
                var ok = await fetchQuotaDirect(isManual);
                if (!ok) {
                  var domParsed = extractDomUsage();
                  ok = emitQuota(domParsed, isManual);
                }
                if (!ok && isManual && window.MuseContainerBridge && window.MuseContainerBridge.onSyncFailed) {
                  window.MuseContainerBridge.onSyncFailed();
                }
                return ok;
              };

              if (!window.__museRawFetch) {
                window.__museRawFetch = window.fetch.bind(window);
                window.fetch = async function() {
                  var args = arguments;
                  var url = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';
                  var res = await window.__museRawFetch.apply(window, args);
                  try {
                    if (url && url.indexOf('/api/session') !== -1) {
                      var sClone = res.clone();
                      sClone.json().then(function(sData) {
                        if (window.MuseContainerBridge && window.MuseContainerBridge.onSessionStatus) {
                          window.MuseContainerBridge.onSessionStatus(
                            sData && (sData.vm_state || sData.status) ? String(sData.vm_state || sData.status) : '',
                            sData && sData.vm_name ? String(sData.vm_name) : '',
                            res.status === 401
                          );
                        }
                      }).catch(function() {
                        if (res.status === 401 && window.MuseContainerBridge && window.MuseContainerBridge.onSessionStatus) {
                          window.MuseContainerBridge.onSessionStatus('', '', true);
                        }
                      });
                    } else if (res.status === 401 && url && url.indexOf('muse.ai') !== -1) {
                      if (window.MuseContainerBridge && window.MuseContainerBridge.onSessionStatus) {
                        window.MuseContainerBridge.onSessionStatus('', '', true);
                      }
                    }
                    if (url && (url === '/' || url.indexOf('muse.ai/') !== -1) && url.indexOf('/api/falco') === -1) {
                      var clone = res.clone();
                      clone.text().then(function(txt) {
                        var subParsed = parseRscText(txt);
                        if (subParsed) {
                          emitQuota(subParsed, false);
                        } else if (/\/api\/hatch\/.*(chat|message|run|agent|stream)/i.test(url)) {
                          if (window.__musePostChatTimer) clearTimeout(window.__musePostChatTimer);
                          window.__musePostChatTimer = setTimeout(function() {
                            window.__museSyncUsageNow(false);
                          }, 2200);
                        }
                      }).catch(function() {});
                    }
                  } catch (e) {}
                  return res;
                };
              }

              if (!window.__museUsageObserverInstalled) {
                window.__museUsageObserverInstalled = true;
                var timer = null;
                var observer = new MutationObserver(function() {
                  if (timer) clearTimeout(timer);
                  timer = setTimeout(function() {
                    var domParsed = extractDomUsage();
                    if (domParsed) emitQuota(domParsed, false);
                  }, 500);
                });
                if (document.body) {
                  observer.observe(document.body, { childList: true, subtree: true, characterData: true });
                }
              }

              if (!window.__museExtendedObserversInstalled) {
                window.__museExtendedObserversInstalled = true;
                window.__musePageSettled = false;
                window.__museLastAssistantCount = 0;
                window.__museLastIdentity = '';
                window.__museLastApprovals = -1;
                window.__museLastTasksJson = '';

                function detectIdentity() {
                  try {
                    var t = document.title || '';
                    var m = t.match(/Chat\s*[—\-]\s*(.+)$/i);
                    var name = m && m[1] ? m[1].trim() : '';
                    if (!name) {
                      var idEl = document.querySelector('[data-testid="hatch-status-panel-sliding-surface"] [data-testid*="identity"], header [data-testid*="user"]');
                      if (idEl && idEl.textContent) name = idEl.textContent.trim().split('\n')[0].trim();
                    }
                    if (name && name !== window.__museLastIdentity && window.MuseContainerBridge && window.MuseContainerBridge.onIdentityDetected) {
                      window.__museLastIdentity = name;
                      window.MuseContainerBridge.onIdentityDetected(name);
                    }
                  } catch (e) {}
                }

                function detectPanelState() {
                  try {
                    var panel = document.querySelector('[data-testid="hatch-status-panel-sliding-surface"]');
                    if (!panel) return;
                    var text = panel.innerText || '';
                    var apprMatch = text.match(/Approvals?\s*\(?(\d+)\)?/i);
                    var apprCount = apprMatch ? parseInt(apprMatch[1], 10) : 0;
                    if (apprCount !== window.__museLastApprovals && window.MuseContainerBridge && window.MuseContainerBridge.onApprovalsUpdated) {
                      window.__museLastApprovals = apprCount;
                      window.MuseContainerBridge.onApprovalsUpdated(apprCount);
                    }
                    var tasks = [];
                    var headings = panel.querySelectorAll('h3');
                    for (var i = 0; i < headings.length; i++) {
                      var ht = (headings[i].textContent || '').trim();
                      if (/scheduled tasks?/i.test(ht)) {
                        tasks.push(ht);
                        var nextEl = headings[i].nextElementSibling;
                        if (nextEl) {
                          var items = nextEl.querySelectorAll('li, [role="listitem"], p');
                          for (var j = 0; j < items.length && tasks.length < 6; j++) {
                            var it = (items[j].textContent || '').trim();
                            if (it) tasks.push(it);
                          }
                        }
                      }
                    }
                    var tJson = JSON.stringify(tasks);
                    if (tJson !== window.__museLastTasksJson && window.MuseContainerBridge && window.MuseContainerBridge.onScheduledTasksUpdated) {
                      window.__museLastTasksJson = tJson;
                      window.MuseContainerBridge.onScheduledTasksUpdated(tJson);
                    }
                  } catch (e) {}
                }

                function detectIncomingAssistant() {
                  try {
                    var msgs = document.querySelectorAll('[aria-label*="Assistant message" i], [data-testid*="assistant-message" i]');
                    var count = msgs.length;
                    if (!window.__musePageSettled) {
                      window.__museLastAssistantCount = count;
                      return;
                    }
                    if (count > window.__museLastAssistantCount) {
                      window.__museLastAssistantCount = count;
                      var last = msgs[count - 1];
                      var preview = last && last.innerText ? last.innerText.trim().slice(0, 140) : 'Pesan baru dari Muse';
                      if (window.MuseContainerBridge && window.MuseContainerBridge.onIncomingMessage) {
                        window.MuseContainerBridge.onIncomingMessage(preview);
                      }
                    }
                  } catch (e) {}
                }

                if (window.Notification && !window.__museNotifHooked) {
                  window.__museNotifHooked = true;
                  var OrigNotif = window.Notification;
                  window.Notification = function(title, opts) {
                    try {
                      var body = (opts && opts.body) ? String(opts.body) : String(title || '');
                      if (window.MuseContainerBridge && window.MuseContainerBridge.onIncomingMessage) {
                        window.MuseContainerBridge.onIncomingMessage(body.slice(0, 140));
                      }
                    } catch (e) {}
                    return new OrigNotif(title, opts);
                  };
                  window.Notification.permission = OrigNotif.permission;
                  window.Notification.requestPermission = OrigNotif.requestPermission ? OrigNotif.requestPermission.bind(OrigNotif) : undefined;
                }

                setTimeout(function() {
                  window.__musePageSettled = true;
                  detectIdentity();
                  detectPanelState();
                  var msgs = document.querySelectorAll('[aria-label*="Assistant message" i], [data-testid*="assistant-message" i]');
                  window.__museLastAssistantCount = msgs.length;
                }, 2500);

                var extTimer = null;
                var extObserver = new MutationObserver(function() {
                  if (extTimer) clearTimeout(extTimer);
                  extTimer = setTimeout(function() {
                    detectIdentity();
                    detectPanelState();
                    detectIncomingAssistant();
                  }, 600);
                });
                if (document.body) {
                  extObserver.observe(document.body, { childList: true, subtree: true, characterData: true });
                }
              }

              // Auto-sync once shortly after page load without needing to open General
              if (!window.__museInitialSyncScheduled) {
                window.__museInitialSyncScheduled = true;
                setTimeout(function() {
                  window.__museSyncUsageNow(false);
                }, 1400);
              }
            })();
        """.trimIndent()
    }
}
