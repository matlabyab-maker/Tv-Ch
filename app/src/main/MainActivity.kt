package com.tvb.player

import android.annotation.SuppressLint
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.net.TrafficStats
import android.os.Process
import android.media.projection.MediaProjectionManager
import android.content.pm.PackageManager
import android.Manifest
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

class MainActivity : AppCompatActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var urlInput: EditText
    private lateinit var status: TextView
    private lateinit var usageMeter: TextView
    private val usageHandler = Handler(Looper.getMainLooper())
    private var lastRxBytes = -1L
    private var usageStartRxBytes = -1L
    private var usageMonitorStarted = false
    private val usageTick = object : Runnable {
        override fun run() {
            updateNetworkUsage()
            if (usageMonitorStarted) usageHandler.postDelayed(this, 60_000L)
        }
    }
    private lateinit var webView: WebView
    private lateinit var rootScroll: ScrollView
    private var webFullscreenView: View? = null
    private lateinit var tvWebChromeClient: WebChromeClient
    private var webFullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var directFullscreenOverlay: FrameLayout? = null
    private var directFullscreenParent: ViewGroup? = null
    private var directFullscreenParams: ViewGroup.LayoutParams? = null
    private var previousSystemUiVisibility: Int = View.SYSTEM_UI_FLAG_VISIBLE
    private lateinit var playlistBox: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var recordButton: Button
    private lateinit var bookmarkButton: Button
    private lateinit var catalogPanel: CountryCatalogPanel
    private var recordingQuality = "Auto"
    private var activeMode = "direct"
    private var lastCatalogResults: List<CatalogChannel> = emptyList()
    private var currentStreamUrl: String? = null
    private var isRecording = false
    private var isScreenRecording = false
    private val screenCaptureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenRecorderService::class.java)
                .putExtra(ScreenRecorderService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(ScreenRecorderService.EXTRA_RESULT_DATA, result.data)
                .putExtra(ScreenRecorderService.EXTRA_QUALITY, recordingQuality)
                .putExtra(ScreenRecorderService.EXTRA_AUDIO, checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            isRecording = true
            isScreenRecording = true
            recordButton.text = "STOP RECORDING"
            status.text = "Screen recording started. Audio uses microphone when permitted."
        } else {
            toast("Screen recording permission was not granted")
        }
    }
    private val ntvLiveUrl = "https://news.ntv.co.jp/live"

    private var pendingBackupText = ""
    private var pendingListLinksText = ""
    private val openPlaylist = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadPlaylist(uri)
    }
    private val createBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) runCatching {
            contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(pendingBackupText) }
            toast("Tv Ch TXT backup saved")
        }.onFailure { toast("Backup error: ${it.message}") }
    }
    private val createListLinksFile = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) runCatching {
            contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(pendingListLinksText) }
            toast("List links saved")
        }.onFailure { toast("List links error: ${it.message}") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
    }

    private fun buildScreen() {
        // The entire screen is vertically scrollable so controls at the bottom remain
        // reachable on short landscape displays.
        rootScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            overScrollMode = android.view.View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setBackgroundColor(0xFF101820.toInt())
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(8), dp(8), dp(8), dp(12))
            setBackgroundColor(0xFF101820.toInt())
        }
        val title = TextView(this).apply {
            text = "Tv Ch  •  گیرنده جامع تلویزیون اینترنتی"
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 4, 0, 12)
        }
        val modes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("LIVE", "RADIO", "WEB TV", "CHANNELS").forEachIndexed { index, label ->
            val mode = listOf("direct", "radio", "web", "list")[index]
            modes.addView(Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener { showMode(mode) }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        urlInput = EditText(this).apply {
            hint = "آدرس جریان، صفحه تلویزیون یا لینک IPTV"
            setSingleLine(true)
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFFB0BEC5.toInt())
            setSelectAllOnFocus(false)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(Button(this).apply {
            text = "PLAY"
            isAllCaps = false
            setOnClickListener { resolveAndOpen() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "OPEN M3U"
            isAllCaps = false
            setOnClickListener { openPlaylist.launch(arrayOf("audio/x-mpegurl", "application/x-mpegURL", "text/plain", "*/*")) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val extraActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        recordButton = Button(this).apply {
            text = "RECORD"
            isAllCaps = false
            setOnClickListener { toggleRecording() }
        }
        bookmarkButton = Button(this).apply {
            text = "BOOKMARKS"
            isAllCaps = false
            setOnClickListener { showBookmarks() }
        }
        extraActions.addView(recordButton, LinearLayout.LayoutParams(0, -2, 1f))
        extraActions.addView(bookmarkButton, LinearLayout.LayoutParams(0, -2, 1f))
        extraActions.addView(Button(this).apply {
            text = "ADD BOOKMARK"
            isAllCaps = false
            setOnClickListener { addBookmark() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        extraActions.addView(Button(this).apply {
            text = "QUALITY: AUTO"
            isAllCaps = false
            setOnClickListener { chooseRecordingQuality(this) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val ntvActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ntvActions.addView(Button(this).apply {
            text = "NTV LIVE"
            isAllCaps = false
            setOnClickListener { openNtvLive() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        ntvActions.addView(Button(this).apply {
            text = "FULL SCREEN"
            isAllCaps = false
            setOnClickListener { openFullScreenPlayback() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        playerView = PlayerView(this).apply {
            useController = true
            setBackgroundColor(android.graphics.Color.BLACK)
            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            // A fixed, compact player height avoids zero-height weighted children
            // when the parent is measured inside a ScrollView in landscape.
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) 210 else 240)
            )
        }
        webView = createWebView()
        playlistBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        catalogPanel = CountryCatalogPanel(this, { results, _ ->
            lastCatalogResults = results
            playlistBox.removeAllViews()
            val saved = getSharedPreferences("tvch_catalog", MODE_PRIVATE).getStringSet("entries", emptySet())?.toMutableSet() ?: mutableSetOf()
            results.forEach { channel ->
                if (channel.url.isNotBlank()) {
                    saved.add(listOf(channel.name, channel.url, channel.country, channel.type).joinToString("\t"))
                    playlistBox.addView(Button(this).apply {
                        text = "${channel.name}  •  ${channel.country}  •  ${channel.type}"
                        isAllCaps = false
                        setOnClickListener {
                            urlInput.setText(channel.url)
                            if (channel.url.contains(".m3u8", true) || channel.url.contains(".mpd", true) || channel.url.startsWith("rtsp")) {
                                showMode("direct"); playStream(channel.url)
                            } else { showMode("web"); webView.loadUrl(channel.url) }
                        }
                    }, LinearLayout.LayoutParams(-1, -2))
                }
            }
            getSharedPreferences("tvch_catalog", MODE_PRIVATE).edit().putStringSet("entries", saved).apply()
            showMode("list")
            status.text = "${results.size} catalog results loaded"
        }, { exportTextData() }, { channels -> saveCatalogListLinks(channels) })
        usageMeter = TextView(this).apply {
            text = "مصرف اینترنت در هر دقیقه: در انتظار پخش"
            textSize = 11f
            setTextColor(0xFFB9D6E2.toInt())
            setPadding(8, 5, 8, 5)
            setBackgroundColor(0xFF1B2A33.toInt())
        }
        status = TextView(this).apply {
            text = "آماده دریافت شبکه"
            textSize = 14f
            setTextColor(0xFFFFC400.toInt())
            setPadding(4, 8, 4, 8)
        }
        page.addView(title)
        page.addView(modes)
        page.addView(urlInput, LinearLayout.LayoutParams(-1, -2))
        page.addView(actions)
        page.addView(extraActions)
        page.addView(ntvActions)
        page.addView(catalogPanel, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        page.addView(content)
        page.addView(usageMeter)
        page.addView(status)
        rootScroll.addView(page)
        setContentView(rootScroll)
        showMode("direct")
    }


    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (webFullscreenView != null) {
            tvWebChromeClient.onHideCustomView()
            return
        }
        if (directFullscreenOverlay != null) {
            exitDirectFullscreen()
            return
        }
        if (::webView.isInitialized && activeMode == "web" && webView.canGoBack()) {
            webView.goBack()
            return
        }
        super.onBackPressed()
    }

    private fun openFullScreenPlayback() {
        if (activeMode == "web") {
            // Ask HTML5 video players on the current page to enter their native
            // fullscreen mode. The WebChromeClient above displays their custom view
            // edge-to-edge and restores the page when the user presses Back.
            webView.evaluateJavascript(
                """(function(){
                    try {
                      var v=document.querySelector('video');
                      if(v){
                        if(v.webkitEnterFullscreen){v.webkitEnterFullscreen();}
                        else if(v.requestFullscreen){v.requestFullscreen();}
                        else if(v.webkitRequestFullscreen){v.webkitRequestFullscreen();}
                        return 'requested';
                      }
                      var f=document.querySelector('iframe');
                      if(f && f.requestFullscreen){f.requestFullscreen();return 'requested';}
                    }catch(e){}
                    return 'unavailable';
                })();"""
            ) { result ->
                if (result == "\"unavailable\"") {
                    toast("از دکمه تمام‌صفحه داخل پخش‌کننده سایت استفاده کنید")
                }
            }
            return
        }
        if (activeMode != "direct" && activeMode != "radio") {
            toast("ابتدا یک شبکه را برای پخش انتخاب کنید")
            return
        }
        if (player == null) {
            toast("ابتدا یک شبکه را پخش کنید")
            return
        }
        enterDirectFullscreen()
    }

    private fun enterDirectFullscreen() {
        if (directFullscreenOverlay != null) return
        val parent = playerView.parent as? ViewGroup ?: return
        directFullscreenParent = parent
        directFullscreenParams = playerView.layoutParams
        parent.removeView(playerView)

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(
                playerView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.Gravity.CENTER
                )
            )
        }
        val decor = window.decorView as? FrameLayout ?: return
        previousSystemUiVisibility = decor.systemUiVisibility
        directFullscreenOverlay = overlay
        rootScroll.visibility = View.GONE
        decor.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        applyImmersiveSystemUi()
    }

    private fun applyImmersiveSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        )
    }

    private fun exitDirectFullscreen() {
        val overlay = directFullscreenOverlay ?: return
        overlay.removeView(playerView)
        (window.decorView as? FrameLayout)?.removeView(overlay)
        directFullscreenOverlay = null
        val parent = directFullscreenParent
        val params = directFullscreenParams
        if (parent != null && playerView.parent == null) {
            if (params != null) parent.addView(playerView, params)
            else parent.addView(playerView)
        }
        directFullscreenParent = null
        directFullscreenParams = null
        rootScroll.visibility = View.VISIBLE
        window.decorView.systemUiVisibility = previousSystemUiVisibility
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && directFullscreenOverlay != null) applyImmersiveSystemUi()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    // Keep video surfaces at a true 16:9 size based on the available screen width.
    // In landscape this may make the page taller than the viewport; the outer ScrollView
    // then exposes every control instead of clipping the lower part of the screen.
    private fun videoFrameHeight(): Int {
        // Calculate directly in physical pixels from the app's available display width.
        // This avoids density/rounding mistakes that can leave the video looking like
        // a small centered thumbnail on wide landscape screens.
        val availableWidthPx = (resources.displayMetrics.widthPixels - dp(16)).coerceAtLeast(dp(240))
        return (availableWidthPx * 9f / 16f).toInt()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView = object : WebView(this) {
        private var lastTouchY = 0f
        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    lastTouchY = event.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val deltaY = event.y - lastTouchY
                    if (kotlin.math.abs(deltaY) > 2f) {
                        val webCanScroll = if (deltaY > 0f) canScrollVertically(-1) else canScrollVertically(1)
                        // Keep the gesture inside the website while it can scroll;
                        // hand it to the app's outer ScrollView at the website's top/bottom edge.
                        parent?.requestDisallowInterceptTouchEvent(webCanScroll)
                        lastTouchY = event.y
                    }
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
            }
            return super.onTouchEvent(event)
        }
    }.apply {
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.loadsImagesAutomatically = true
        settings.allowContentAccess = true
        // Ask sites to use the real device width rather than a desktop-sized 980px viewport.
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = false
        settings.mediaPlaybackRequiresUserGesture = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                status.text = "Web page loaded. If playback does not start, tap the player button."
                // Try to start HTML5 players and common visible play controls. Cross-origin
                // iframe players may still require a user tap or their own playback permission.
                view?.evaluateJavascript("""(function(){
                    try {
                      // Make embedded TV players use the full WebView width while
                      // preserving their proportions. This targets the page's own
                      // player elements; cross-origin iframe internals remain controlled
                      // by the embedded provider.
                      var vp=document.querySelector('meta[name="viewport"]');
                      if(!vp){vp=document.createElement('meta');vp.name='viewport';document.head.appendChild(vp);}
                      vp.content='width=device-width, initial-scale=1.0, maximum-scale=1.0';
                      var style=document.getElementById('tvch-full-width-player');
                      if(!style){style=document.createElement('style');style.id='tvch-full-width-player';document.head.appendChild(style);}
                      style.textContent='html,body{width:100%!important;max-width:100%!important;overflow-x:hidden!important;} video,iframe,embed,object{width:100%!important;max-width:100%!important;} video{height:auto!important;object-fit:contain!important;} iframe{height:auto!important;aspect-ratio:16/9!important;} #player,.player,.video-player,.video-container,.jwplayer,.video-js,.plyr,.flowplayer{width:100%!important;max-width:100vw!important;}';
                      document.querySelectorAll('video').forEach(function(m){m.style.setProperty('width','100%','important');m.style.setProperty('height','auto','important');m.style.setProperty('object-fit','contain','important');var p=m.play();if(p&&p.catch)p.catch(function(){});});
                      document.querySelectorAll('iframe').forEach(function(f){f.style.setProperty('max-width','100%','important');f.style.setProperty('width','100%','important');f.style.setProperty('height','auto','important');f.style.setProperty('aspect-ratio','16/9','important');});
                      var selectors=['button[aria-label*=Play]','button[title*=Play]','.vjs-big-play-button','.jw-icon-play','[data-testid*=play]'];
                      for(var s of selectors){var e=document.querySelector(s);if(e){e.click();break;}}
                    } catch(e) {}
                })();""", null)
            }
        }
        tvWebChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (webFullscreenView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                webFullscreenView = view
                webFullscreenCallback = callback
                rootScroll.visibility = View.GONE
                (window.decorView as? FrameLayout)?.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                )
            }

            override fun onHideCustomView() {
                val view = webFullscreenView ?: return
                (window.decorView as? FrameLayout)?.removeView(view)
                webFullscreenView = null
                webFullscreenCallback?.onCustomViewHidden()
                webFullscreenCallback = null
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
                rootScroll.visibility = View.VISIBLE
            }
        }
        webChromeClient = tvWebChromeClient
    }

    private fun showMode(mode: String) {
        activeMode = mode
        content.removeAllViews()
        when (mode) {
            "direct" -> {
                player?.let { exo ->
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false).build()
                }
                playerView.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                content.addView(playerView, LinearLayout.LayoutParams(-1, videoFrameHeight()))
                status.text = "Direct player: HLS, DASH, RTSP and compatible streams"
            }
            "radio" -> {
                applyRadioSavingProfile()
                val radioInfo = TextView(this).apply {
                    text = "RADIO • حالت کم‌مصرف\nفقط صدا | بدون دریافت تصویر\nبرای کاهش بیشتر مصرف اینترنت، آدرس جریان صوتی کم‌نرخ (ترجیحاً 32 تا 64 kbps) را وارد کنید."
                    textSize = 17f
                    gravity = android.view.Gravity.CENTER
                    setTextColor(0xFFFFFFFF.toInt())
                    setPadding(18, 24, 18, 24)
                }
                content.addView(radioInfo, LinearLayout.LayoutParams(-1, dp(105)))
                content.addView(playerView, LinearLayout.LayoutParams(-1, videoFrameHeight()))
                status.text = "Radio economy mode: audio only, video tracks disabled, audio capped at 48 kbps when available."
            }
            "web" -> {
                content.addView(webView, LinearLayout.LayoutParams(-1, videoFrameHeight()))
                status.text = "Web TV: playback depends on the website's player and permissions."
            }
            else -> {
                val scroll = ScrollView(this).apply {
                    isFillViewport = false
                    isNestedScrollingEnabled = true
                }
                scroll.addView(playlistBox)
                content.addView(scroll, LinearLayout.LayoutParams(-1, dp(300)))
                status.text = "Channels: open an M3U or M3U8 playlist."
            }
        }
    }

    private fun resolveAndOpen() {
        val raw = urlInput.text.toString().trim()
        if (raw.isBlank()) {
            toast("Enter a stream or web page URL first")
            return
        }
        val uri = runCatching { Uri.parse(raw) }.getOrNull()
        val scheme = uri?.scheme?.lowercase().orEmpty()
        if (scheme !in listOf("http", "https", "rtsp")) {
            toast("URL must start with http, https or rtsp")
            return
        }
        val path = uri?.lastPathSegment?.lowercase().orEmpty()
        val isWebPage = path.isEmpty() || (!path.contains(".") && !path.contains("m3u"))
        val isPlaylist = path.endsWith(".m3u") || path.endsWith(".m3u8") && raw.contains("get.php").not()
        if (activeMode == "web" || (isWebPage && scheme != "rtsp")) {
            showMode("web")
            webView.loadUrl(raw)
            status.text = "Opening web TV page..."
        } else if (isPlaylist && activeMode == "list") {
            webView.loadUrl(raw)
        } else {
            showMode("direct")
            playStream(raw)
        }
    }

    private fun playStream(url: String) {
        try {
            currentStreamUrl = url
            if (player == null) {
                player = ExoPlayer.Builder(this).build().also { exo ->
                    playerView.player = exo
                    exo.addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(state: Int) {
                            status.text = when (state) {
                                Player.STATE_BUFFERING -> "Buffering..."
                                Player.STATE_READY -> "Playing"
                                Player.STATE_ENDED -> "Playback ended"
                                else -> "Ready"
                            }
                        }
                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            status.text = "Playback error: ${error.message ?: "Unsupported source or format"}"
                        }
                    })
                }
            }
            if (activeMode == "radio") applyRadioSavingProfile() else {
                player?.let { exo ->
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false).build()
                }
            }
            val item = MediaItem.Builder().setUri(url).apply {
                val lower = url.substringBefore('?').lowercase()
                when {
                    lower.endsWith(".m3u8") -> setMimeType(MimeTypes.APPLICATION_M3U8)
                    lower.endsWith(".mpd") -> setMimeType(MimeTypes.APPLICATION_MPD)
                    lower.endsWith(".ism") || lower.endsWith(".isml") -> setMimeType(MimeTypes.APPLICATION_SS)
                }
            }.build()
            player?.setMediaItem(item)
            player?.prepare()
            player?.play()
            startNetworkUsageMonitor()
            status.text = "Connecting to stream..."
        } catch (e: Exception) {
            status.text = "Error: ${e.message ?: "Unknown"}"
        }
    }

    // Android UID traffic counters report bytes received by this app (player + WebView + catalog traffic).
    // The displayed figure is the measured delta for each 60-second interval, not an estimated bitrate.
    private fun startNetworkUsageMonitor() {
        usageMonitorStarted = true
        lastRxBytes = readUidRxBytes()
        usageStartRxBytes = lastRxBytes
        usageHandler.removeCallbacks(usageTick)
        usageMeter.text = "مصرف اینترنت در هر دقیقه: در حال اندازه‌گیری…"
        usageHandler.postDelayed(usageTick, 60_000L)
    }

    private fun readUidRxBytes(): Long = TrafficStats.getUidRxBytes(Process.myUid())

    private fun updateNetworkUsage() {
        val current = readUidRxBytes()
        if (current == TrafficStats.UNSUPPORTED.toLong() || lastRxBytes < 0L) {
            usageMeter.text = "مصرف اینترنت در هر دقیقه: در این دستگاه قابل اندازه‌گیری نیست"
            lastRxBytes = current
            return
        }
        val delta = (current - lastRxBytes).coerceAtLeast(0L)
        lastRxBytes = current
        val totalBytes = if (usageStartRxBytes >= 0L) (current - usageStartRxBytes).coerceAtLeast(0L) else delta
        val optimizedInterval = delta / 2L
        val optimizedTotal = totalBytes / 2L
        fun formatBytes(bytes: Long): String {
            val kb = bytes / 1024.0
            val mb = bytes / (1024.0 * 1024.0)
            return if (mb >= 1.0) String.format(java.util.Locale.US, "%.2f MB (%.0f KB)", mb, kb)
                   else String.format(java.util.Locale.US, "%.1f KB (%.3f MB)", kb, mb)
        }
        usageMeter.text = buildString {
            append("مصرف واقعی در دقیقه: ").append(formatBytes(delta))
            append("\\nمصرف بهینه تخمینی در دقیقه (۵۰٪): ").append(formatBytes(optimizedInterval))
            append("\\nمجموع مصرف واقعی: ").append(formatBytes(totalBytes))
            append("\\nمجموع مصرف بهینه تخمینی (۵۰٪): ").append(formatBytes(optimizedTotal))
        }
    }

    private fun stopNetworkUsageMonitor() {
        usageMonitorStarted = false
        usageHandler.removeCallbacks(usageTick)
    }

    private fun applyRadioSavingProfile() {
        val exo = player ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setMaxAudioBitrate(48_000)
            .setMaxAudioChannelCount(1)
            .build()
    }

    private fun loadPlaylist(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: throw IllegalStateException("فایل قابل خواندن نیست")
            playlistBox.removeAllViews()
            var pendingChannelName = "شبکه بدون نام"
            var count = 0
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.startsWith("#EXTINF", ignoreCase = true)) {
                    pendingChannelName = line.substringAfter(',', "شبکه بدون نام")
                        .trim()
                        .ifBlank { "شبکه بدون نام" }
                } else if (
                    line.isNotBlank() &&
                    !line.startsWith("#") &&
                    (line.startsWith("http://", ignoreCase = true) ||
                     line.startsWith("https://", ignoreCase = true) ||
                     line.startsWith("rtsp://", ignoreCase = true))
                ) {
                    val streamUrl = line
                    val channelName = pendingChannelName
                    val saved = getSharedPreferences("tvch_catalog", MODE_PRIVATE).getStringSet("entries", emptySet())?.toMutableSet() ?: mutableSetOf()
                    saved.add(listOf(channelName, streamUrl, "Unknown", "TV").joinToString("\t"))
                    getSharedPreferences("tvch_catalog", MODE_PRIVATE).edit().putStringSet("entries", saved).apply()
                    val channelButton = Button(this).apply {
                        this.text = channelName
                        isAllCaps = false
                        setOnClickListener {
                            urlInput.setText(streamUrl)
                            showMode("direct")
                            playStream(streamUrl)
                        }
                    }
                    playlistBox.addView(
                        channelButton,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    )
                    count += 1
                    pendingChannelName = "شبکه بدون نام"
                }
            }
            showMode("list")
            status.text = "$count channels loaded."
            if (count == 0) toast("No supported channel URLs found in this file")
        } catch (e: Exception) {
            toast("Playlist error: ${e.message}")
        }
    }

    private fun openNtvLive() {
        showMode("web")
        urlInput.setText(ntvLiveUrl)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.loadUrl(ntvLiveUrl)
        status.text = "Opening NTV LIVE and trying to start its embedded player..."
    }

    private fun addBookmark() {
        val address = urlInput.text.toString().trim().ifBlank { currentStreamUrl.orEmpty() }
        if (address.isBlank()) {
            toast("Enter or play a channel URL first")
            return
        }
        val prefs = getSharedPreferences("tv_r_bookmarks", MODE_PRIVATE)
        val saved = prefs.getStringSet("items", emptySet())?.toMutableSet() ?: mutableSetOf()
        saved.add(address)
        prefs.edit().putStringSet("items", saved).apply()
        toast("Bookmark saved")
    }

    private fun showBookmarks() {
        val prefs = getSharedPreferences("tv_r_bookmarks", MODE_PRIVATE)
        val saved = prefs.getStringSet("items", emptySet())?.toList()?.sorted().orEmpty()
        if (saved.isEmpty()) {
            toast("No bookmarks saved")
            return
        }

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val scroll = ScrollView(this).apply {
            addView(list)
            isFillViewport = false
        }
        saved.forEachIndexed { index, address ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(3), dp(4), dp(3))
            }
            val openButton = Button(this).apply {
                text = address
                isAllCaps = false
                textSize = 12f
                setOnClickListener {
                    urlInput.setText(address)
                    val scheme = Uri.parse(address).scheme?.lowercase()
                    if (scheme == "http" || scheme == "https") {
                        val path = Uri.parse(address).lastPathSegment.orEmpty().lowercase()
                        if (path.endsWith(".m3u8") || path.endsWith(".mpd") || path.endsWith(".ism")) {
                            showMode("direct"); playStream(address)
                        } else {
                            showMode("web"); webView.loadUrl(address)
                        }
                    } else {
                        showMode("direct"); playStream(address)
                    }
                    bookmarkDialog?.dismiss()
                }
            }
            row.addView(openButton, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply {
                text = "COPY"
                isAllCaps = false
                setOnClickListener { copyTextToClipboard(address, "Favorite link copied") }
            }, LinearLayout.LayoutParams(dp(82), -2))
            list.addView(row)
        }
        bookmarkDialog = AlertDialog.Builder(this)
            .setTitle("FAVORITES")
            .setView(scroll)
            .setPositiveButton("COPY ALL", null)
            .setNeutralButton("REMOVE ALL") { _, _ ->
                prefs.edit().remove("items").apply()
                toast("Bookmarks cleared")
            }
            .setNegativeButton("CLOSE", null)
            .create()
        bookmarkDialog?.setOnShowListener {
            bookmarkDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                copyTextToClipboard(saved.joinToString("\n"), "All favorite links copied")
            }
        }
        bookmarkDialog?.show()
    }

    private var bookmarkDialog: AlertDialog? = null

    private fun copyTextToClipboard(text: String, message: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Tv Ch links", text))
        toast(message)
    }

    private fun saveCatalogListLinks(channels: List<CatalogChannel> = lastCatalogResults) {
        val links = channels.map { it.url.trim() }
            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) || it.startsWith("rtsp://", true) }
            .distinct()
        if (links.isEmpty()) {
            toast("No search result links to save")
            return
        }
        pendingListLinksText = links.joinToString(separator = "\n", postfix = "\n")
        createListLinksFile.launch("Tv Ch list links.txt")
    }

    private fun chooseRecordingQuality(button: Button) {
        val qualities = arrayOf("Auto", "240p", "360p", "480p", "576p", "720p", "1080p")
        AlertDialog.Builder(this).setTitle("Recording quality")
            .setSingleChoiceItems(qualities, qualities.indexOf(recordingQuality).coerceAtLeast(0)) { dialog, which ->
                recordingQuality = qualities[which]
                button.text = "QUALITY: ${recordingQuality.uppercase()}"
                dialog.dismiss()
            }.setNegativeButton("CLOSE", null).show()
    }

    private fun exportTextData() {
        val bookmarks = getSharedPreferences("tv_r_bookmarks", MODE_PRIVATE).getStringSet("items", emptySet()).orEmpty()
        val catalog = getSharedPreferences("tvch_catalog", MODE_PRIVATE).getStringSet("entries", emptySet()).orEmpty()
        val body = buildString {
            appendLine("# Tv Ch text backup")
            appendLine("# BOOKMARKS")
            bookmarks.sorted().forEach { appendLine(it) }
            appendLine("# CATALOG: name<TAB>url<TAB>country<TAB>type")
            catalog.sorted().forEach { appendLine(it) }
        }
        pendingBackupText = body
        createBackup.launch("Tv Ch backup.txt")
    }

    private fun toggleRecording() {
        if (isRecording) {
            if (isScreenRecording) ScreenRecorderService.stop(this) else RecorderService.stop(this)
            isRecording = false
            isScreenRecording = false
            recordButton.text = "RECORD"
            status.text = "Recording stopped. Check the Recordings folder."
            return
        }
        if (activeMode == "web") {
            startWebsiteScreenRecording()
            return
        }
        if (activeMode != "direct") {
            toast("برای ضبط سایت، WEB TV و برای ضبط مستقیم، LIVE را انتخاب کنید")
            return
        }
        val stream = currentStreamUrl ?: urlInput.text.toString().trim()
        if (!stream.substringBefore('?').lowercase().endsWith(".m3u8")) {
            toast("ضبط مستقیم فقط برای جریان‌های HLS با پسوند m3u8 فعال است؛ برای سایت از WEB TV استفاده کنید")
            return
        }
        try {
            RecorderService.start(this, stream)
            isRecording = true
            recordButton.text = "STOP RECORDING"
            status.text = "Recording HLS stream..."
        } catch (e: Exception) {
            toast("Cannot start recording: ${e.message}")
        }
    }

    private fun startWebsiteScreenRecording() {
        val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val request = {
            screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            AlertDialog.Builder(this)
                .setTitle("ضبط سایت")
                .setMessage("برای تلاش جهت ضبط صدا، اجازه میکروفون لازم است. اگر اجازه ندهید، تصویر بدون صدا ضبط می‌شود. صدای داخلی سایت در همه گوشی‌ها قابل دریافت نیست.")
                .setPositiveButton("اجازه می‌دهم") { _, _ ->
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 702)
                }
                .setNegativeButton("فقط تصویر") { _, _ -> request() }
                .show()
        } else request()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 702) {
            val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    override fun onStop() {
        super.onStop()
        stopNetworkUsageMonitor()
        player?.pause()
    }

    override fun onDestroy() {
        if (directFullscreenOverlay != null) exitDirectFullscreen()
        if (webFullscreenView != null) tvWebChromeClient.onHideCustomView()
        stopNetworkUsageMonitor()
        playerView.player = null
        player?.release()
        player = null
        webView.destroy()
        super.onDestroy()
    }
}
