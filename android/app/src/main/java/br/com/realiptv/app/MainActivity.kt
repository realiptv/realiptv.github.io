package br.com.realiptv.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Rational
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

@SuppressLint("SetJavaScriptEnabled")
class MainActivity : Activity() {

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var playerView: PlayerView
    private var pvMode = "surface"
    private var player: ExoPlayer? = null
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private var isTV = false
    private lateinit var billing: StoreBilling
    private var inPip = false
    private var lastRect = intArrayOf(0, 0, 0, 0)
    private var wasReady = false
    private var curLive = false
    private var sentMeta = false
    // vigia de imagem travada (som andando, imagem parada)
    private var lastRendered = -1
    private var stuckSince = 0L
    private var healStage = 0

    // ---------- identificação do usuário/servidor de vídeo ----------
    private val uas = listOf(
        "VLC/3.0.21 LibVLC/3.0.21",
        "IPTVSmartersPlayer",
        "okhttp/4.12.0",
        "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    )
    private val uaMap by lazy { mapOf("vlc" to uas[0], "smarters" to uas[1], "okhttp" to uas[2], "browser" to uas[3]) }
    @Volatile private var forcedUA: String? = null
    @Volatile private var goodUA: String = "VLC/3.0.21 LibVLC/3.0.21"
    private fun curUA() = forcedUA ?: goodUA

    companion object {
        const val UPDATE_URL = "https://raw.githubusercontent.com/realiptv/realiptv.github.io/main/latest-android.json"
        const val ORIGIN = "https://appassets.androidplatform.net"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        isTV = detectTV()
        billing = StoreBilling(this, isTV) { o -> js("window.__natStore&&window.__natStore($o)") }
        root = FrameLayout(this)
        // até a tela do app desenhar, mostra o logo (igual à tela de carregamento do app)
        root.background = getDrawable(R.drawable.splash)

        playerView = makePlayerView(if (isTV) "texture" else "surface")
        root.addView(playerView, 0, FrameLayout.LayoutParams(1, 1))

        web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        hideBars()

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.textZoom = 100
        s.allowFileAccess = false
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.overScrollMode = View.OVER_SCROLL_NEVER

        val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                val u = req.url
                if (u.host == "appassets.androidplatform.net" && (u.path ?: "").startsWith("/native/")) {
                    return try { handleNative(u) } catch (e: Throwable) { textResp("", mapOf("x-ok" to "0", "x-error" to Uri.encode(e.message ?: "erro"))) }
                }
                return assets.shouldInterceptRequest(u)
            }
            override fun onPageFinished(view: WebView, url: String) {
                main.postDelayed({ root.setBackgroundColor(Color.parseColor("#0A0C11")) }, 400)
            }
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url
                if (u.host == "appassets.androidplatform.net") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Throwable) {}
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "RealNative")
        web.loadUrl("$ORIGIN/assets/www/index.html")
        web.requestFocus()

        if (!BuildConfig.STORE) {   // na versão da loja, quem atualiza é o Google Play
            main.postDelayed({ checkUpdate(false) }, 15000)
            main.postDelayed(object : Runnable { override fun run() { checkUpdate(false); main.postDelayed(this, 3600_000) } }, 3600_000)
        }
    }

    // "surface" = mais leve; "texture" = mais compatível (alguns Fire TV travam a imagem no modo surface)
    private fun makePlayerView(mode: String): PlayerView {
        pvMode = mode
        val v = layoutInflater.inflate(if (mode == "texture") R.layout.pv_texture else R.layout.pv_surface, root, false) as PlayerView
        v.useController = false
        v.setShutterBackgroundColor(Color.BLACK)
        v.setBackgroundColor(Color.BLACK)
        v.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        v.visibility = View.GONE
        v.isFocusable = false
        v.keepScreenOn = true
        return v
    }
    private fun ensurePlayerView(mode: String) {
        if (mode == pvMode) return
        val old = playerView
        val rm = old.resizeMode
        old.player = null
        root.removeView(old)
        playerView = makePlayerView(mode)
        playerView.resizeMode = rm
        root.addView(playerView, 0, FrameLayout.LayoutParams(1, 1))
    }

    private fun detectTV(): Boolean {
        val um = getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        if (um.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) return true
        val pm = packageManager
        if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return true
        if (!pm.hasSystemFeature("android.hardware.touchscreen")) return true
        return false
    }

    @Suppress("DEPRECATION")
    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    private fun js(code: String) = main.post { try { web.evaluateJavascript(code, null) } catch (_: Throwable) {} }
    private fun ev(o: JSONObject) = js("window.__natEv&&window.__natEv($o)")

    // ---------- teclas do controle ----------
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val name = when (code) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> "back"
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> "playpause"
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> "chup"
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> "chdown"
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_GUIDE -> "menu"
            else -> null
        }
        if (name != null) {
            if (event.action == KeyEvent.ACTION_UP) js("window.__natKey&&window.__natKey('$name')")
            return true
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            val e2 = KeyEvent(event.downTime, event.eventTime, event.action, KeyEvent.KEYCODE_ENTER, event.repeatCount, event.metaState)
            return super.dispatchKeyEvent(e2)
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { js("window.__natKey&&window.__natKey('back')") }

    // ---------- PiP ----------
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (inPip) {
            web.visibility = View.INVISIBLE
            playerView.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            playerView.translationX = 0f; playerView.translationY = 0f
            playerView.visibility = View.VISIBLE
        } else {
            web.visibility = View.VISIBLE
            applyRect(lastRect)
        }
    }

    override fun onStart() {
        super.onStart()
        // voltou para o app: TV ao vivo continua do ponto atual (não fica "pausada")
        player?.let { if (curLive) { it.seekToDefaultPosition(); it.playWhenReady = true } }
    }

    override fun onStop() {
        super.onStop()
        if (!inPip) player?.playWhenReady = false
    }

    override fun onDestroy() {
        billing.end()
        player?.release(); player = null
        web.destroy()
        super.onDestroy()
    }

    private fun applyRect(r: IntArray) {
        if (inPip) return
        if (r[2] <= 0 || r[3] <= 0 || player == null) { playerView.visibility = View.GONE; return }
        val lp = FrameLayout.LayoutParams(r[2], r[3])
        playerView.layoutParams = lp
        playerView.translationX = r[0].toFloat()
        playerView.translationY = r[1].toFloat()
        playerView.visibility = View.VISIBLE
    }

    // ---------- Player ----------
    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            val dur = p.duration
            val o = JSONObject()
            o.put("type", "tick")
            o.put("pos", p.currentPosition)
            o.put("dur", if (dur == C.TIME_UNSET) -1 else dur)
            o.put("buf", p.bufferedPosition - p.currentPosition)
            o.put("live", p.isCurrentMediaItemLive || curLive)
            ev(o)
            watchFrozen(p)
            main.postDelayed(this, 500)
        }
    }

    private fun watchFrozen(p: ExoPlayer) {
        val c = p.videoDecoderCounters
        if (!p.isPlaying || p.videoFormat == null || c == null || inPip) { stuckSince = 0; return }
        c.ensureUpdated()
        val r = c.renderedOutputBufferCount
        val now = System.currentTimeMillis()
        if (r != lastRendered) { lastRendered = r; stuckSince = 0; return }
        if (stuckSince == 0L) { stuckSince = now; return }
        if (now - stuckSince < 4000) return
        stuckSince = 0
        when (healStage) {
            0 -> {   // 1ª tentativa: troca o jeito de desenhar o vídeo, sem parar o canal
                healStage = 1
                ensurePlayerView(if (pvMode == "texture") "surface" else "texture")
                playerView.player = p
                applyRect(lastRect)
                js("window.__app&&__app.toast('Ajustando a imagem...')")
            }
            1 -> {   // 2ª tentativa: reabre o canal
                healStage = 2
                p.seekToDefaultPosition(); p.prepare(); p.playWhenReady = true
                js("window.__app&&__app.toast('Reabrindo a imagem do canal...')")
            }
            else -> {}
        }
    }

    private fun reasonFor(e: PlaybackException): Pair<Int, String> {
        var c: Throwable? = e
        while (c != null) {
            if (c is HttpDataSource.InvalidResponseCodeException) {
                val rc = c.responseCode
                val r = when { rc == 401 || rc == 403 || rc == 404 -> "http$rc"; rc >= 500 -> "http5xx"; else -> "network" }
                return 2 to r
            }
            c = c.cause
        }
        return when (e.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> 2 to "timeout"
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> 2 to "network"
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE -> 3 to "notmedia"
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> 3 to "media"
            else -> if (e.errorCode in 2000..2999) 2 to "network" else 4 to "generic"
        }
    }

    private fun openPlayer(url: String, opts: JSONObject) {
        releasePlayer()
        val vm = opts.optString("vmode", "auto")
        ensurePlayerView(when (vm) { "texture" -> "texture"; "surface" -> "surface"; else -> if (isTV) "texture" else "surface" })
        val live = opts.optBoolean("live", false)
        curLive = live
        val bufSec = opts.optInt("buffer", 15).coerceIn(4, 60)
        val timeout = opts.optInt("timeout", 12000).coerceIn(5000, 60000)
        val ua = uaMap[opts.optString("ua", "auto")] ?: curUA()

        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(timeout)
            .setReadTimeoutMs(maxOf(timeout, 20000))
            .setKeepPostFor302Redirects(true)
        val dsf = DefaultDataSource.Factory(this, http)
        val ext = DefaultExtractorsFactory()
            .setTsExtractorTimestampSearchBytes(1500 * 188)
            .setConstantBitrateSeekingEnabled(true)
        val msf = DefaultMediaSourceFactory(dsf, ext)

        // Buffer: igual ao PC — se travar, só volta a tocar quando juntar "bufSec" segundos
        val lc = if (live) DefaultLoadControl.Builder()
            .setBufferDurationsMs(maxOf(bufSec * 2000, 30000), maxOf(bufSec * 4000, 60000), 2500, bufSec * 1000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        else DefaultLoadControl.Builder()
            .setBufferDurationsMs(30000, 90000, 2000, 5000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val rf = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
        val p = ExoPlayer.Builder(this, rf).setLoadControl(lc).setMediaSourceFactory(msf).build()
        player = p
        playerView.player = p
        wasReady = false; sentMeta = false
        lastRendered = -1; stuckSince = 0; healStage = 0

        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> if (wasReady) ev(JSONObject().put("type", "waiting"))
                    Player.STATE_READY -> {
                        if (!sentMeta) { sentMeta = true; ev(JSONObject().put("type", "meta").put("dur", if (p.duration == C.TIME_UNSET) -1 else p.duration).put("live", p.isCurrentMediaItemLive || live)) }
                        wasReady = true
                        if (p.playWhenReady) ev(JSONObject().put("type", "playing"))
                    }
                    Player.STATE_ENDED -> ev(JSONObject().put("type", "ended"))
                    else -> {}
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) ev(JSONObject().put("type", "playing"))
            }
            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    p.seekToDefaultPosition(); p.prepare(); return
                }
                val (code, reason) = reasonFor(error)
                ev(JSONObject().put("type", "error").put("code", code).put("reason", reason))
            }
        })

        val item = MediaItem.Builder().setUri(url)
            .setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build())
            .build()
        p.setMediaItem(item)
        p.prepare()
        p.playWhenReady = true
        main.removeCallbacks(tick); main.postDelayed(tick, 500)
        applyRect(lastRect)
    }

    private fun releasePlayer() {
        main.removeCallbacks(tick)
        player?.let { it.stop(); it.release() }
        player = null
        playerView.player = null
        playerView.visibility = View.GONE
    }

    // ---------- Rede ----------
    private class Resp(val code: Int, val body: ByteArray, val type: String?)

    private fun openConn(url: String, ua: String, timeout: Int, method: String = "GET", body: String? = null): HttpURLConnection {
        var u = url
        var redirects = 0
        while (true) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = timeout
            c.readTimeout = maxOf(timeout, 30000)
            c.requestMethod = method
            c.setRequestProperty("User-Agent", ua)
            c.setRequestProperty("Accept", "*/*")
            if (body != null && method != "GET") {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            if (code in 300..399 && redirects < 6) {
                val loc = c.getHeaderField("Location")
                if (loc != null) { u = URL(URL(u), loc).toString(); c.disconnect(); redirects++; continue }
            }
            return c
        }
    }

    private fun readAll(c: HttpURLConnection): ByteArray {
        val ins: InputStream = try { c.inputStream } catch (e: Exception) { c.errorStream ?: return ByteArray(0) }
        return ins.use { s ->
            val raw = s.readBytes()
            if (raw.size > 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()) java.util.zip.GZIPInputStream(ByteArrayInputStream(raw)).readBytes() else raw
        }
    }

    private fun textResp(text: String, headers: Map<String, String>, mime: String = "text/plain"): WebResourceResponse {
        val r = WebResourceResponse(mime, "utf-8", ByteArrayInputStream(text.toByteArray()))
        r.setStatusCodeAndReasonPhrase(200, "OK")
        r.responseHeaders = headers + mapOf("Cache-Control" to "no-store", "Access-Control-Expose-Headers" to "x-ok,x-status,x-error")
        return r
    }

    private fun handleNative(u: Uri): WebResourceResponse {
        val path = u.path ?: ""
        if (path == "/native/get") {
            val url = u.getQueryParameter("u") ?: ""
            var lastStatus = 0; var lastErr = ""
            val order = (listOf(curUA()) + uas.filter { it != curUA() })
            for (ua in order) {
                try {
                    val c = openConn(url, ua, 30000)
                    val code = c.responseCode
                    if (code in 200..299) {
                        val b = readAll(c)
                        if (String(b, 0, minOf(b.size, 4096)).isNotBlank()) {
                            if (forcedUA == null) goodUA = ua
                            val r = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(b))
                            r.setStatusCodeAndReasonPhrase(200, "OK")
                            r.responseHeaders = mapOf("x-ok" to "1", "Cache-Control" to "no-store")
                            return r
                        }
                        lastStatus = code; lastErr = "Resposta vazia"
                    } else { lastStatus = code; lastErr = ""; c.disconnect() }
                } catch (e: Exception) { lastStatus = 0; lastErr = e.javaClass.simpleName + ": " + (e.message ?: "") }
            }
            return textResp("", mapOf("x-ok" to "0", "x-status" to "$lastStatus", "x-error" to Uri.encode(lastErr)))
        }
        if (path == "/native/epg") {
            val url = u.getQueryParameter("u") ?: ""
            val force = u.getQueryParameter("force") == "1"
            val json = Epg.load(this, url, force, epgWant) { link -> openConn(link, curUA(), 60000) }
            return textResp(json, mapOf("x-ok" to "1"), "application/json")
        }
        return textResp("", mapOf("x-ok" to "0"))
    }

    @Volatile private var epgWant: JSONObject = JSONObject()

    // ---------- Identidade do aparelho (MAC + Device key) ----------
    private fun deviceInfo(): JSONObject {
        val prefs = getSharedPreferences("real", MODE_PRIVATE)
        @SuppressLint("HardwareIds")
        val aid = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
        var seed = if (!aid.isNullOrBlank() && aid != "9774d56d682e549c") "and:$aid" else prefs.getString("seed", null)
        if (seed == null) { seed = "rnd:" + java.util.UUID.randomUUID().toString(); prefs.edit().putString("seed", seed).apply() }
        val h = MessageDigest.getInstance("SHA-256").digest("streambox-device|$seed".toByteArray())
        val b = h.copyOfRange(0, 6).map { it.toInt() and 0xff }.toMutableList()
        b[0] = (b[0] and 0xfe) or 0x02
        val mac = b.joinToString(":") { String.format("%02X", it) }
        val n = ((h[8].toLong() and 0xff) shl 24) or ((h[9].toLong() and 0xff) shl 16) or ((h[10].toLong() and 0xff) shl 8) or (h[11].toLong() and 0xff)
        val key = (100000 + (n % 900000)).toString()
        var first = prefs.getLong("firstRun", 0)
        if (first == 0L) { first = System.currentTimeMillis(); prefs.edit().putLong("firstRun", first).apply() }
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "1.0.0" }
        return JSONObject().put("mac", mac).put("key", key).put("platform", if (isTV) "Android TV" else "Android")
            .put("firstRun", first).put("isTV", isTV).put("version", ver).put("store", BuildConfig.STORE)
    }

    // ---------- Atualização automática ----------
    private val upd = JSONObject().put("state", "idle")
    @Volatile private var updFile: File? = null
    @Volatile private var updBusy = false

    private fun sendUpd() {
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "" }
        val o = JSONObject(upd.toString()).put("current", ver)
        js("window.__natUpd&&window.__natUpd($o)")
    }

    private fun versionCode(): Long = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    } catch (e: Exception) { 0 }

    private fun checkUpdate(manual: Boolean) {
        if (BuildConfig.STORE) return
        if (updBusy) { if (manual) sendUpd(); return }
        if (upd.optString("state") == "ready") { if (manual) sendUpd(); return }
        updBusy = true
        io.execute {
            try {
                if (manual) { upd.put("state", "checking"); sendUpd() }
                val c = openConn("$UPDATE_URL?t=${System.currentTimeMillis()}", "REAL-IPTV-Updater", 20000)
                if (c.responseCode != 200) { upd.put("state", "none"); if (manual) sendUpd(); return@execute }
                val info = JSONObject(String(readAll(c)))
                if (info.optLong("versionCode", 0) <= versionCode()) { upd.put("state", "none"); if (manual) sendUpd(); return@execute }
                upd.put("state", "downloading").put("version", info.optString("version")).put("notes", info.optString("notes")).put("progress", 0)
                sendUpd()
                // baixa para a memória interna do app (funciona em qualquer aparelho) e tenta até 3 vezes
                val dir = File(filesDir, "updates"); dir.mkdirs()
                val dest = File(dir, "REAL-IPTV.apk")
                val want = info.optString("sha256", "")
                var lastErr = ""
                var ok = false
                for (attempt in 1..3) {
                    try {
                        val link = info.getString("url") + (if (attempt > 1) (if (info.getString("url").contains("?")) "&" else "?") + "r=" + System.currentTimeMillis() else "")
                        val dl = openConn(link, "REAL-IPTV-Updater", 60000)
                        if (dl.responseCode != 200) throw Exception("servidor respondeu ${dl.responseCode}")
                        val total = dl.contentLengthLong.takeIf { it > 0 } ?: info.optLong("size", 0)
                        val md = MessageDigest.getInstance("SHA-256")
                        var got = 0L; var last = 0L
                        dl.inputStream.use { ins ->
                            dest.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = ins.read(buf); if (n < 0) break
                                    out.write(buf, 0, n); md.update(buf, 0, n); got += n
                                    if (total > 0 && System.currentTimeMillis() - last > 700) { last = System.currentTimeMillis(); upd.put("progress", (got * 100 / total).toInt().coerceAtMost(99)); sendUpd() }
                                }
                            }
                        }
                        val hex = md.digest().joinToString("") { String.format("%02x", it.toInt() and 0xff) }
                        if (want.isNotEmpty() && !want.equals(hex, true)) throw Exception("arquivo diferente do esperado")
                        ok = true; break
                    } catch (e: Exception) {
                        lastErr = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(140)
                        try { dest.delete() } catch (_: Exception) {}
                        Thread.sleep(2000L * attempt)
                    }
                }
                if (!ok) throw Exception(lastErr)
                updFile = dest
                upd.put("state", "ready").put("progress", 100)
                sendUpd()
            } catch (e: Exception) {
                upd.put("state", "error").put("error", (e.message ?: e.javaClass.simpleName).take(160))
                if (manual) sendUpd()
            } finally { updBusy = false }
        }
    }

    private fun applyUpdate() {
        val f = updFile ?: return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            try { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) } catch (_: Throwable) {}
            js("window.__app&&__app.toast('Permita instalar apps do REAL IPTV e depois toque em Instalar de novo.',7000)")
            upd.put("state", "ready"); main.postDelayed({ sendUpd() }, 4000)
            return
        }
        val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(this, "$packageName.files", f) else Uri.fromFile(f)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try { startActivity(i) } catch (e: Throwable) { js("window.__app&&__app.toast('Não foi possível abrir o instalador.')") }
    }

    // ---------- Ponte com a tela ----------
    inner class Bridge {
        @JavascriptInterface fun info(): String = deviceInfo().toString()
        @JavascriptInterface fun setUA(mode: String) { forcedUA = uaMap[mode] }
        @JavascriptInterface fun quit() { main.post { releasePlayer(); finishAndRemoveTask() } }
        @JavascriptInterface fun open(url: String, opts: String) { main.post { try { openPlayer(url, JSONObject(opts)) } catch (e: Throwable) { ev(JSONObject().put("type", "error").put("code", 4).put("reason", "generic")) } } }
        @JavascriptInterface fun stop() { main.post { releasePlayer() } }
        @JavascriptInterface fun pause() { main.post { player?.playWhenReady = false } }
        @JavascriptInterface fun resume() { main.post { player?.let { if (it.playbackState == Player.STATE_IDLE) it.prepare(); it.playWhenReady = true } } }
        @JavascriptInterface fun seek(ms: Long) { main.post { player?.seekTo(ms) } }
        @JavascriptInterface fun setVolume(v: Float) { main.post { player?.volume = v } }
        @JavascriptInterface fun setRect(x: Double, y: Double, w: Double, h: Double, innerW: Double) {
            main.post {
                val k = if (innerW > 0) web.width / innerW else 1.0
                lastRect = intArrayOf((x * k).toInt(), (y * k).toInt(), Math.ceil(w * k).toInt(), Math.ceil(h * k).toInt())
                applyRect(lastRect)
            }
        }
        @JavascriptInterface fun setFullscreen(on: Boolean) {
            main.post {
                if (isTV) return@post
                requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        @JavascriptInterface fun setResize(mode: String) {
            main.post {
                playerView.resizeMode = when (mode) {
                    "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            }
        }
        @JavascriptInterface fun pip() {
            main.post {
                if (Build.VERSION.SDK_INT >= 26 && player != null) {
                    try { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) } catch (_: Throwable) {}
                }
            }
        }
        @JavascriptInterface fun http(id: Int, method: String, url: String, body: String) {
            io.execute {
                val o = JSONObject()
                try {
                    val c = openConn(url, "REAL-IPTV-Android", 15000, method, if (method == "GET") null else body)
                    o.put("status", c.responseCode).put("text", String(readAll(c)))
                } catch (e: Exception) { o.put("status", 0).put("text", "").put("error", e.message ?: "") }
                js("window.__natCb&&window.__natCb($id,$o)")
            }
        }
        @JavascriptInterface fun epgFor(tid: String, name: String, hours: Int): String = try { Epg.forChannel(tid, name, hours) } catch (e: Throwable) { "[]" }
        @JavascriptInterface fun epgPrepare(json: String) { epgWant = try { JSONObject(json) } catch (e: Exception) { JSONObject() } }
        @JavascriptInterface fun checkUpdate(manual: Boolean) { main.post { this@MainActivity.checkUpdate(manual) } }
        @JavascriptInterface fun applyUpdate() { if (!BuildConfig.STORE) main.post { this@MainActivity.applyUpdate() } }
        @JavascriptInterface fun storeBuy() { main.post { billing.buy() } }
        @JavascriptInterface fun storeRestore() { main.post { billing.restore() } }
        @JavascriptInterface fun storeConsume(token: String) { main.post { billing.consume(token) } }
    }
}
