package com.ixrrohitt.fived

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Small built-in browser (like IDM / ADM): open any site, play a video, and a bar at the bottom shows what was detected with a
 * Download button -> quality list -> the normal download engine. File downloads started by a page are taken over by the app too.
 */
class BrowserActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var urlBox: EditText
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var dlBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var root: LinearLayout
    private val ui = Handler(Looper.getMainLooper())

    private class Cand(val url: String, val referer: String, val manifest: Boolean)
    private val cands = CopyOnWriteArrayList<Cand>()
    @Volatile private var mainSrc = ""
    @Volatile private var mainDur = 0.0
    @Volatile private var videoEls = 0
    @Volatile private var pageTitle = ""
    @Volatile private var loading = false
    private var custom: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var notice = 0L

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun round(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    private val MEDIA = Regex("(?i)\\.(?:m3u8|mpd)(?:[?#]|$)|\\.(?:mp4|webm|m4v|mov|mkv|flv|avi|3gp|wmv|mpg|mpeg|ogv|mp3|m4a|aac|flac|ogg|opus)(?:[?#]|$)")
    private val MANIFEST = Regex("(?i)\\.(?:m3u8|mpd)(?:[?#]|$)")
    private val JUNK = Regex("(?i)doubleclick|googlesyndication|adservice|adserver|/ads?/|[/_.-]ads?[/_.-]|preroll|pre-roll|midroll|postroll|vast|vpaid|adsystem|ima3|promo|sponsor|bumper|analytics|tracking|beacon|thumb|sprite|logo|favicon")
    private val AD_HOSTS = listOf("doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google", "adnxs.com", "pubmatic.com",
        "taboola.com", "outbrain.com", "popads.net", "popcash.net", "propellerads.com", "exoclick.com", "juicyads.com", "adsterra.com", "trafficjunky.com",
        "mgid.com", "adcash.com", "clickadu.com", "hilltopads.net", "ad-maven.com", "admaven.com", "onclickads.net", "a-ads.com")
    private val PROBE_JS = "(function(){try{var b=null,n=0;document.querySelectorAll('video').forEach(function(v){n++;if(!b||(v.duration||0)>(b.duration||0))b=v});" +
        "return JSON.stringify({n:n,s:b?(b.currentSrc||b.src||''):'',d:(b&&isFinite(b.duration))?b.duration:0,t:document.title||''})}catch(e){return ''}})()"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        window.statusBarColor = 0xFF0A0A10.toInt()
        window.navigationBarColor = 0xFF0A0A10.toInt()

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0A0A10.toInt()); fitsSystemWindows = true }

        // ---- top bar
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4)); setBackgroundColor(0xFF14141C.toInt())
        }
        fun btn(t: String, sz: Float = 20f, click: () -> Unit) = TextView(this).apply {
            text = t; setTextColor(Color.WHITE); textSize = sz; gravity = Gravity.CENTER
            setPadding(dp(11), dp(6), dp(11), dp(6)); setOnClickListener { click() }
        }
        top.addView(btn("\u2039", 26f) { if (web.canGoBack()) web.goBack() })
        urlBox = EditText(this).apply {
            setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(0x88FFFFFF.toInt()); hint = "Search or type a web address"
            textSize = 14f; background = round(0xFF1E1E2A.toInt(), 18); setPadding(dp(14), dp(8), dp(14), dp(8))
            imeOptions = EditorInfo.IME_ACTION_GO; inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI or android.text.InputType.TYPE_CLASS_TEXT
            setSelectAllOnFocus(true)
            setOnEditorActionListener { v, a, _ -> if (a == EditorInfo.IME_ACTION_GO) { go(v.text.toString()); true } else false }
        }
        top.addView(urlBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        reloadBtn = btn("\u21BB") { if (loading) web.stopLoading() else web.reload() }
        top.addView(reloadBtn)
        top.addView(btn("\u2193", 18f) { finish() }.apply { contentDescription = "back to downloads" })   // back to the downloads screen
        root.addView(top)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progressTintList = ColorStateList.valueOf(0xFF7C5CFF.toInt()); visibility = View.INVISIBLE
        }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        // ---- page
        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.apply {
                javaScriptEnabled = true; domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = true
                javaScriptCanOpenWindowsAutomatically = false     // no pop-up ads
                setSupportMultipleWindows(false)
                cacheMode = WebSettings.LOAD_DEFAULT
                builtInZoomControls = true; displayZoomControls = false
                userAgentString = userAgentString.replace("; wv", "")
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
        }
        CookieManager.getInstance().apply { setAcceptCookie(true); setAcceptThirdPartyCookies(web, true) }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val u = r.url.toString()
                val host = r.url.host ?: ""
                if (AD_HOSTS.any { host.endsWith(it) || host.contains(it) })
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                if (u.startsWith("http") && MEDIA.containsMatchIn(u) && !JUNK.containsMatchIn(u) && cands.none { it.url == u }) {
                    val ref = r.requestHeaders?.get("Referer") ?: (v.url ?: "")
                    cands.add(Cand(u, ref, MANIFEST.containsMatchIn(u)))
                    ui.post { refreshBar() }
                }
                return null
            }
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val s = r.url.scheme ?: ""
                return s != "http" && s != "https" && s != "about" && s != "data" && s != "blob"       // never let a page launch other apps
            }
            override fun onPageStarted(v: WebView, url: String?, f: android.graphics.Bitmap?) {
                cands.clear(); mainSrc = ""; mainDur = 0.0; videoEls = 0; loading = true
                if (!urlBox.hasFocus()) urlBox.setText(url ?: "")
                reloadBtn.text = "\u2715"; refreshBar()
            }
            // runs on YouTube's in-page navigation too: read the video before Download is tapped
            override fun doUpdateVisitedHistory(v: WebView, url: String?, isReload: Boolean) { url?.let { NpTube.prefetch(it) } }
            override fun onPageFinished(v: WebView, url: String?) { loading = false; reloadBtn.text = "\u21BB" }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, p: Int) {
                progress.progress = p; progress.visibility = if (p in 1..99) View.VISIBLE else View.INVISIBLE
            }
            override fun onReceivedTitle(v: WebView, t: String?) { pageTitle = t ?: "" }
            override fun onShowCustomView(v: View, cb: CustomViewCallback) {          // fullscreen video
                if (custom != null) { cb.onCustomViewHidden(); return }
                custom = v; customCb = cb
                (window.decorView as FrameLayout).addView(v, FrameLayout.LayoutParams(-1, -1))
                @Suppress("DEPRECATION") window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            }
            override fun onHideCustomView() { leaveFullscreen() }
        }
        web.setDownloadListener { url, ua, cd, mime, len -> askFile(url, ua ?: "", cd ?: "", mime ?: "", len) }
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- bottom bar: what was found + Download
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(10), dp(8)); setBackgroundColor(0xFF14141C.toInt())
        }
        status = TextView(this).apply { setTextColor(0xCCFFFFFF.toInt()); textSize = 13f; maxLines = 2 }
        bottom.addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dlBtn = TextView(this).apply {
            text = "\u2B07  DOWNLOAD"; setTextColor(Color.WHITE); textSize = 14f; typeface = Typeface.DEFAULT_BOLD
            background = round(0xFF7C5CFF.toInt(), 22); setPadding(dp(18), dp(10), dp(18), dp(10)); setOnClickListener { chooseAndDownload() }
        }
        bottom.addView(dlBtn)
        root.addView(bottom)
        setContentView(root)

        refreshBar()
        val first = intent.getStringExtra("url").orEmpty()
        go(if (first.isBlank()) "https://duckduckgo.com/" else first)
        poll()
    }

    private fun go(text: String) {
        val t = text.trim()
        val u = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.contains(' ') || !t.contains('.') -> "https://duckduckgo.com/?q=" + Uri.encode(t)
            else -> "https://$t"
        }
        urlBox.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(urlBox.windowToken, 0)
        web.loadUrl(u)
    }

    /** Every 2 s: ask the page which <video> is the long one (ads are short) and what it plays. */
    private fun poll() {
        ui.postDelayed({
            if (isFinishing) return@postDelayed
            try {
                web.evaluateJavascript(PROBE_JS) { v ->
                    try {
                        val raw = org.json.JSONTokener(v ?: "").nextValue() as? String ?: ""
                        if (raw.isNotEmpty()) {
                            val o = JSONObject(raw)
                            videoEls = o.optInt("n"); mainDur = o.optDouble("d", 0.0).let { if (it.isNaN()) 0.0 else it }
                            val s = o.optString("s"); if (s.startsWith("http")) {
                                mainSrc = s
                                if (cands.none { it.url == s } && !JUNK.containsMatchIn(s)) cands.add(Cand(s, web.url ?: "", MANIFEST.containsMatchIn(s)))
                            }
                            o.optString("t").takeIf { it.isNotBlank() }?.let { pageTitle = it }
                            refreshBar()
                        }
                    } catch (_: Exception) {}
                }
            } catch (_: Throwable) {}
            poll()
        }, 2000)
    }

    private fun ordered(): List<Cand> =
        cands.sortedWith(compareBy({ if (it.url == mainSrc) 0 else 1 }, { if (it.manifest) 0 else 1 }))

    private fun refreshBar() {
        if (System.currentTimeMillis() < notice) return
        val n = cands.size
        status.text = when {
            n > 0 -> "\uD83C\uDFAC $n video${if (n > 1) "s" else ""} detected" + if (mainDur > 0) " \u00B7 playing ${fmtDur(mainDur)}" else ""
            videoEls > 0 -> "\uD83C\uDFAC Video on this page \u2014 press Download"
            else -> "Open a video page and press play \u2014 it shows up here"
        }
    }

    private fun say(msg: String) { notice = System.currentTimeMillis() + 5000; status.text = msg; ui.postDelayed({ refreshBar() }, 5100) }
    private fun fmtDur(s: Double): String { val t = s.toInt(); return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t % 3600 / 60, t % 60) else "%d:%02d".format(t / 60, t % 60) }
    private fun fmtSize(b: Long): String = when {
        b <= 0 -> ""
        b >= 1L shl 30 -> "%.2f GB".format(b / 1073741824.0)
        b >= 1L shl 20 -> "%.0f MB".format(b / 1048576.0)
        else -> "%.0f KB".format(b / 1024.0)
    }

    private fun cookieFile(): String {
        val u = web.url ?: return ""
        return try { Engine.saveBrowserCookies(u, CookieManager.getInstance().getCookie(u) ?: "") } catch (_: Exception) { "" }
    }

    /** Download pressed: pick which detected video (or the page itself, which works for YouTube / Instagram / ...), then the quality. */
    private fun chooseAndDownload() {
        val page = web.url ?: ""
        val list = ordered()
        val labels = ArrayList<String>(); val acts = ArrayList<() -> Unit>()
        for ((i, c) in list.withIndex()) {
            val host = try { Uri.parse(c.url).host ?: "" } catch (_: Exception) { "" }
            val kind = if (c.manifest) (if (c.url.contains(".mpd", true)) "DASH stream" else "HLS stream") else (c.url.substringBefore('?').substringAfterLast('.').uppercase().take(5) + " file")
            labels.add((if (c.url == mainSrc) "\u2605 " else "") + kind + " \u00B7 " + host.removePrefix("www.") + if (c.url == mainSrc && mainDur > 0) " \u00B7 " + fmtDur(mainDur) else "")
            acts.add { pickQuality(c.url, c.referer.ifEmpty { page }) }
            if (i >= 7) break
        }
        if (page.startsWith("http")) { labels.add(if (list.isEmpty()) "This page's video" else "\uD83C\uDF10 This page (YouTube, Instagram, \u2026)"); acts.add { pickQuality(page, "") } }
        when (labels.size) {
            0 -> Toast.makeText(this, "Open a page first", Toast.LENGTH_SHORT).show()
            1 -> acts[0]()
            else -> AlertDialog.Builder(this).setTitle("Which video?").setItems(labels.toTypedArray()) { _, i -> acts[i]() }.show()
        }
    }

    private fun pickQuality(url: String, referer: String) {
        val cf = cookieFile()
        val bar = ProgressBar(this).apply { setPadding(dp(24), dp(24), dp(24), dp(24)) }
        val wait = AlertDialog.Builder(this).setTitle("Reading qualities\u2026").setView(bar).create()
        var cancelled = false
        wait.setOnCancelListener { cancelled = true }
        wait.show()
        thread {
            try {
                val info = Engine.probeQualities(url, referer, cf)
                runOnUiThread { if (!cancelled && !isFinishing) { wait.dismiss(); showQualities(url, info, cf) } }
            } catch (e: Throwable) {
                val m = Engine.errText(e)
                runOnUiThread { if (!cancelled && !isFinishing) { wait.dismiss(); showError(url, m, cf) } }
            }
        }
    }

    private fun showQualities(url: String, info: JSONObject, cf: String) {
        val opts = info.optJSONArray("opts")
        val title = info.optString("title", "video")
        val labels = ArrayList<String>(); val res = ArrayList<Int>()
        if (opts != null) for (i in 0 until opts.length()) {
            val o = opts.getJSONObject(i)
            val sz = fmtSize(o.optLong("size"))
            labels.add(o.optString("label") + if (sz.isNotEmpty()) "   \u00B7   ~$sz" else ""); res.add(o.optInt("res"))
        }
        if (labels.isEmpty()) { labels.add("Best available"); res.add(0) }
        val audioSz = fmtSize(info.optLong("audio"))
        labels.add("\uD83C\uDFB5 Audio only (MP3)" + if (audioSz.isNotEmpty()) "   \u00B7   ~$audioSz" else ""); res.add(-1)
        val dur = info.optDouble("duration", 0.0)
        AlertDialog.Builder(this).setTitle(title.take(70) + if (dur > 0) "  (" + fmtDur(dur) + ")" else "")
            .setItems(labels.toTypedArray()) { _, i ->
                val audio = res[i] < 0
                try {
                    Engine.startQuick(url, title, if (audio) 0 else res[i], audio, cf)
                    say("\u2713 Download started \u2014 progress is in the app (\u2193 button)")
                    Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
                } catch (e: Throwable) { Toast.makeText(this, Engine.errText(e), Toast.LENGTH_LONG).show() }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showError(url: String, msg: String, cf: String) {
        AlertDialog.Builder(this).setTitle("Couldn't read this video").setMessage(msg)
            .setPositiveButton("Download best anyway") { _, _ ->
                try { Engine.startQuick(url, pageTitle.ifEmpty { "video" }, 0, false, cf); say("\u2713 Download started") } catch (e: Throwable) { Toast.makeText(this, Engine.errText(e), Toast.LENGTH_LONG).show() }
            }.setNegativeButton("Close", null).show()
    }

    /** A page started a file download (apk, zip, pdf, mp4 ...): the app takes it over. */
    private fun askFile(url: String, ua: String, cd: String, mime: String, len: Long) {
        if (!url.startsWith("http")) { Toast.makeText(this, "This download type is not supported here", Toast.LENGTH_SHORT).show(); return }
        val name = URLUtil.guessFileName(url, cd, mime)
        AlertDialog.Builder(this).setTitle("Download file?").setMessage(name + if (len > 0) "\n" + fmtSize(len) else "")
            .setPositiveButton("Download") { _, _ ->
                try {
                    Engine.startDirectFile(url, name, web.url ?: "", CookieManager.getInstance().getCookie(url) ?: "", ua)
                    say("\u2713 $name \u2014 downloading in the app")
                } catch (e: Throwable) { Toast.makeText(this, Engine.errText(e), Toast.LENGTH_LONG).show() }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun leaveFullscreen() {
        val v = custom ?: return
        (window.decorView as FrameLayout).removeView(v)
        custom = null; try { customCb?.onCustomViewHidden() } catch (_: Exception) {}
        @Suppress("DEPRECATION") window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            custom != null -> leaveFullscreen()
            web.canGoBack() -> web.goBack()
            else -> finish()
        }
    }

    override fun onPause() { super.onPause(); web.onPause() }
    override fun onResume() { super.onResume(); web.onResume() }
    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        try { (web.parent as? ViewGroup)?.removeView(web); web.destroy() } catch (_: Throwable) {}
        super.onDestroy()
    }
}
