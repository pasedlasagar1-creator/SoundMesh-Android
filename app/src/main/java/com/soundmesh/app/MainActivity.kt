package com.soundmesh.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    companion object {
        // Official Google Test IDs — Release build mundhu nee Real Ad Unit IDs pettu
        private const val BANNER_AD_UNIT_ID = "ca-app-pub-3940256099942544/6300978111"
        private const val INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-3940256099942544/1033173712"
        private const val SONGS_PER_AD = 10
    }

    private lateinit var webView: WebView
    private lateinit var bannerContainer: FrameLayout
    private var bannerAdView: AdView? = null
    private var interstitialAd: InterstitialAd? = null
    private var isAdsInitialized = false
    private var isIntroFinished = false
    private var isBannerLoaded = false
    private var isLoadingInterstitial = false
    private var isShowingInterstitial = false
    private var isAppInForeground = true

    private var sessionEntryAdShown = false
    private var lastSessionRole = ""
    private var lastTrackedSongTitle = ""
    private var songsPlayedCount = 0
    private var lastAdShownTimeMs = 0L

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

        // Root layout: WebView paina + AdMob Banner kinda (Intro time lo hidden)
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050507"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        bannerContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#050507"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        rootLayout.addView(webView)
        rootLayout.addView(bannerContainer)
        setContentView(rootLayout)

        // Initialize AdMob SDK
        MobileAds.initialize(this) {
            runOnUiThread {
                isAdsInitialized = true
                maybeLoadBannerAd()
                loadInterstitialAd()
            }
        }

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
                injectIntroWatcher(view)
                pageReady = true
                deliverPendingDeepLink()

                // Safety fallback: intro detect avvakapoina 7 sec tarvata banner show avtundi
                webView.postDelayed({
                    if (!isIntroFinished) {
                        isIntroFinished = true
                        maybeLoadBannerAd()
                    }
                }, 7000L)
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

    private fun maybeLoadBannerAd() {
        if (!isAdsInitialized || !isIntroFinished || isBannerLoaded || isFinishing || isDestroyed) return
        isBannerLoaded = true
        bannerContainer.visibility = View.VISIBLE
        setupBannerAd(bannerContainer)
    }

    private fun setupBannerAd(container: FrameLayout) {
        val adView = AdView(this).apply {
            adUnitId = BANNER_AD_UNIT_ID
            setAdSize(AdSize.BANNER)
        }
        bannerAdView = adView
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        )
        container.removeAllViews()
        container.addView(adView, lp)
        adView.loadAd(AdRequest.Builder().build())
    }

    private fun injectIntroWatcher(view: WebView?) {
        val js = """
            (function() {
                if (window.__smIntroWatched) return;
                window.__smIntroWatched = true;
                function notifyDone() {
                    if (window.__smIntroDone) return;
                    window.__smIntroDone = true;
                    try {
                        if (window.AndroidSoundMesh && typeof window.AndroidSoundMesh.onIntroFinished === 'function') {
                            window.AndroidSoundMesh.onIntroFinished();
                        }
                    } catch (e) {}
                }
                function isVisible(el) {
                    if (!el || !document.body.contains(el)) return false;
                    var st = window.getComputedStyle(el);
                    if (st.display === 'none' || st.visibility === 'hidden') return false;
                    if (parseFloat(st.opacity) < 0.1) return false;
                    var r = el.getBoundingClientRect();
                    return r.width > 50 && r.height > 50;
                }
                function findIntroEl() {
                    var selectors = [
                        '#intro', '#introOverlay', '#introScreen', '#splash', '#splashScreen', '#preloader',
                        '[id*="intro" i]', '[class*="intro" i]', '[id*="splash" i]', '[class*="splash" i]'
                    ];
                    for (var i = 0; i < selectors.length; i++) {
                        try {
                            var list = document.querySelectorAll(selectors[i]);
                            for (var j = 0; j < list.length; j++) {
                                var el = list[j];
                                if (isVisible(el)) {
                                    var r = el.getBoundingClientRect();
                                    if (r.width >= window.innerWidth * 0.7 && r.height >= window.innerHeight * 0.5) {
                                        return el;
                                    }
                                }
                            }
                        } catch (e) {}
                    }
                    var all = document.body ? document.body.children : [];
                    for (var k = 0; k < all.length; k++) {
                        var c = all[k];
                        if (isVisible(c)) {
                            var cs = window.getComputedStyle(c);
                            var z = parseInt(cs.zIndex, 10) || 0;
                            var rect = c.getBoundingClientRect();
                            if (cs.position === 'fixed' && z >= 50 && rect.width >= window.innerWidth * 0.85 && rect.height >= window.innerHeight * 0.85) {
                                return c;
                            }
                        }
                    }
                    return null;
                }
                var introEl = findIntroEl();
                if (!introEl) {
                    setTimeout(notifyDone, 3200);
                    return;
                }
                var checks = 0;
                var timer = setInterval(function() {
                    checks++;
                    if (!isVisible(introEl) || checks > 45) {
                        clearInterval(timer);
                        notifyDone();
                    }
                }, 150);
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    private fun loadInterstitialAd() {
        if (isLoadingInterstitial || interstitialAd != null) return
        isLoadingInterstitial = true
        InterstitialAd.load(
            this,
            INTERSTITIAL_AD_UNIT_ID,
            AdRequest.Builder().build(),
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(ad: InterstitialAd) {
                    isLoadingInterstitial = false
                    interstitialAd = ad
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    isLoadingInterstitial = false
                    interstitialAd = null
                }
            }
        )
    }

    private fun showInterstitialIfReady(forceIgnoreCooldown: Boolean = false) {
        if (!isAppInForeground || isFinishing || isDestroyed || isShowingInterstitial) return
        val now = System.currentTimeMillis()
        if (!forceIgnoreCooldown && now - lastAdShownTimeMs < 15_000L) return

        val ad = interstitialAd
        if (ad == null) {
            loadInterstitialAd()
            return
        }

        isShowingInterstitial = true
        interstitialAd = null

        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdShowedFullScreenContent() {
                lastAdShownTimeMs = System.currentTimeMillis()
                setWebAudioMuted(true)
            }

            override fun onAdDismissedFullScreenContent() {
                isShowingInterstitial = false
                setWebAudioMuted(false)
                loadInterstitialAd()
            }

            override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                isShowingInterstitial = false
                setWebAudioMuted(false)
                loadInterstitialAd()
            }
        }

        ad.show(this)
    }

    private fun setWebAudioMuted(muted: Boolean) {
        val js = if (muted) {
            """
            (function() {
                try {
                    document.querySelectorAll('audio, video').forEach(function(el) {
                        if (el.dataset.smAdMuted !== '1') {
                            el.dataset.smPrevMuted = el.muted ? '1' : '0';
                            el.dataset.smAdMuted = '1';
                            el.muted = true;
                        }
                    });
                } catch (e) {}
            })();
            """.trimIndent()
        } else {
            """
            (function() {
                try {
                    document.querySelectorAll('audio, video').forEach(function(el) {
                        if (el.dataset.smAdMuted === '1') {
                            el.muted = (el.dataset.smPrevMuted === '1');
                            delete el.dataset.smAdMuted;
                            delete el.dataset.smPrevMuted;
                        }
                    });
                } catch (e) {}
            })();
            """.trimIndent()
        }
        webView.evaluateJavascript(js, null)
    }

    private fun trackSessionAndSongsForAds(title: String?, isPlaying: Boolean, role: String?) {
        val cleanRole = role?.trim()?.lowercase() ?: ""

        // Role start/change ayinappudu (Host or Speaker) session entry ad 1 time
        if (cleanRole.isNotEmpty() && cleanRole != lastSessionRole) {
            lastSessionRole = cleanRole
            if (!sessionEntryAdShown) {
                sessionEntryAdShown = true
                showInterstitialIfReady(forceIgnoreCooldown = true)
            }
        }

        // Prathi kotha song play ayinappudu count chesi every 10 songs ki ad
        val cleanTitle = title?.trim() ?: ""
        val isGenericTitle = cleanTitle.isEmpty() ||
            cleanTitle.equals("SoundMesh", ignoreCase = true) ||
            cleanTitle.equals("SoundMesh Live", ignoreCase = true) ||
            cleanTitle.equals("Waiting for host...", ignoreCase = true)

        if (isPlaying && !isGenericTitle && cleanTitle != lastTrackedSongTitle) {
            lastTrackedSongTitle = cleanTitle
            songsPlayedCount++
            if (songsPlayedCount % SONGS_PER_AD == 0) {
                showInterstitialIfReady()
            }
        }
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

    override fun onResume() {
        super.onResume()
        isAppInForeground = true
        bannerAdView?.resume()
    }

    override fun onPause() {
        isAppInForeground = false
        bannerAdView?.pause()
        super.onPause()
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
        fun onIntroFinished() {
            runOnUiThread {
                if (!isIntroFinished) {
                    isIntroFinished = true
                    maybeLoadBannerAd()
                }
            }
        }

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
                    trackSessionAndSongsForAds(title, isPlaying, role)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun clearNotification() {
            runOnUiThread {
                try {
                    stopService(Intent(this@MainActivity, SoundMeshMediaService::class.java))
                    sessionEntryAdShown = false
                    lastSessionRole = ""
                    lastTrackedSongTitle = ""
                    songsPlayedCount = 0
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun showHostAd() {
            runOnUiThread {
                if (!sessionEntryAdShown) {
                    sessionEntryAdShown = true
                    lastSessionRole = "host"
                    showInterstitialIfReady(forceIgnoreCooldown = true)
                }
            }
        }

        @JavascriptInterface
        fun showJoinAd() {
            runOnUiThread {
                if (!sessionEntryAdShown) {
                    sessionEntryAdShown = true
                    lastSessionRole = "guest"
                    showInterstitialIfReady(forceIgnoreCooldown = true)
                }
            }
        }
    }

    override fun onDestroy() {
        SoundMeshMediaService.onMediaAction = null
        bannerAdView?.destroy()
        try {
            stopService(Intent(this, SoundMeshMediaService::class.java))
        } catch (_: Exception) {}
        webView.destroy()
        super.onDestroy()
    }
}
