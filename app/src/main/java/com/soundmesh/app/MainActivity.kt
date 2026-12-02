package com.soundmesh.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermission: PermissionRequest? = null
    private var pendingDeepLinkCode: String? = null
    private var pageReady = false

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null

        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        val data = result.data!!
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingWebPermission
        pendingWebPermission = null
        if (req != null) {
            if (granted) req.grant(req.resources) else req.deny()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        extractJoinCode(intent)

        webView = WebView(this)
        setContentView(webView)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidSoundMesh")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                injectMediaSessionShim(view)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectMediaSessionShim(view)
                pageReady = true
                deliverPendingDeepLink()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val needsCamera = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    if (needsCamera &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED
                    ) {
                        pendingWebPermission = request
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    } else {
                        request.grant(request.resources)
                    }
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val accepts = fileChooserParams?.acceptTypes?.joinToString(",") ?: ""
                val isImagePicker = accepts.contains("image")

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    if (isImagePicker) {
                        type = "image/*"
                    } else {
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "application/ogg"))
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }

                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, if (isImagePicker) "Select QR Image" else "Select Music"))
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }

        SoundMeshMediaService.onMediaAction = { action ->
            val js = when (action) {
                SoundMeshMediaService.ACTION_PLAY_PAUSE -> "window.SoundMeshBridge && window.SoundMeshBridge.playPause()"
                SoundMeshMediaService.ACTION_NEXT -> "window.SoundMeshBridge && window.SoundMeshBridge.next()"
                SoundMeshMediaService.ACTION_PREV -> "window.SoundMeshBridge && window.SoundMeshBridge.prev()"
                else -> null
            }
            if (js != null) {
                webView.evaluateJavascript(js, null)
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    private fun injectMediaSessionShim(view: WebView?) {
        val js = """
            (function() {
                try {
                    if (!('mediaSession' in navigator) || !navigator.mediaSession) {
                        var dummy = {
                            metadata: null,
                            playbackState: 'none',
                            setActionHandler: function() {},
                            setPositionState: function() {}
                        };
                        try {
                            Object.defineProperty(navigator, 'mediaSession', {
                                value: dummy,
                                configurable: true
                            });
                        } catch (e1) {
                            try {
                                Object.defineProperty(Navigator.prototype, 'mediaSession', {
                                    value: dummy,
                                    configurable: true
                                });
                            } catch (e2) {}
                        }
                    }
                    if (typeof window.MediaMetadata === 'undefined') {
                        window.MediaMetadata = function(init) { return init || {}; };
                    }
                } catch (e) {}
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractJoinCode(intent)
        if (pageReady) deliverPendingDeepLink()
    }

    private fun extractJoinCode(intent: Intent?) {
        val data = intent?.data ?: return
        val code = data.getQueryParameter("join") ?: data.getQueryParameter("code")
        if (!code.isNullOrEmpty()) {
            pendingDeepLinkCode = code
        }
    }

    private fun deliverPendingDeepLink() {
        val code = pendingDeepLinkCode ?: return
        pendingDeepLinkCode = null
        val safeArg = JSONObject.quote(code)
        webView.evaluateJavascript("window.SoundMeshBridge && window.SoundMeshBridge.joinFromLink($safeArg)", null)
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun updateNotification(title: String?, subtitle: String?, isPlaying: Boolean, role: String?) {
            runOnUiThread {
                try {
                    val intent = Intent(this@MainActivity, SoundMeshMediaService::class.java).apply {
                        action = SoundMeshMediaService.ACTION_UPDATE
                        putExtra(SoundMeshMediaService.EXTRA_TITLE, title ?: "SoundMesh Live")
                        putExtra(SoundMeshMediaService.EXTRA_SUBTITLE, subtitle ?: "Live Audio")
                        putExtra(SoundMeshMediaService.EXTRA_PLAYING, isPlaying)
                        putExtra(SoundMeshMediaService.EXTRA_ROLE, role ?: "host")
                    }
                    ContextCompat.startForegroundService(this@MainActivity, intent)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun clearNotification() {
            runOnUiThread {
                try {
                    stopService(Intent(this@MainActivity, SoundMeshMediaService::class.java))
                } catch (_: Exception) {}
            }
        }
    }

    override fun onDestroy() {
        SoundMeshMediaService.onMediaAction = null
        try {
            stopService(Intent(this, SoundMeshMediaService::class.java))
        } catch (_: Exception) {}
        webView.destroy()
        super.onDestroy()
    }
}
