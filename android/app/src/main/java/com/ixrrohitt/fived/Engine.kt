package com.ixrrohitt.fived

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.Environment
import android.media.MediaScannerConnection
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import android.webkit.WebResourceResponse
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicReference
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** Same shape as the job objects the PC server (webapp.py) returns, so one UI works for both. */
class Job(val id: String, val kind: String) {
    @Volatile var status = "queued"
    @Volatile var stage = "Queued"
    @Volatile var progress = 0
    @Volatile var currentPct = 0.0
    @Volatile var speed = 0.0
    @Volatile var eta = 0L
    @Volatile var currentFile = ""
    @Volatile var completed = 0
    @Volatile var total = 1
    @Volatile var error: String? = null
    @Volatile var cancel = false
    @Volatile var paused = false
    @Volatile var bytes = 0L
    @Volatile var overallPct = -1.0
    @Volatile var lastYt = 0L
    @Volatile var onItem: (() -> Unit)? = null    // called when yt-dlp starts the next playlist item (single-process playlist fallback only)
    val created = System.currentTimeMillis()
    @Volatile var title = ""                      // shown in the downloads dock
    @Volatile var workers = 1                     // parallel download workers
    @Volatile var live = 0                        // files being downloaded right now
    @Volatile var pauseGen = 0                    // bumped on every pause(): lets a worker tell "I was paused" from "I failed"
    @Volatile var items = JSONArray()             // per-file rows for the dock's details
    val procIds: MutableSet<String> = ConcurrentHashMap.newKeySet()   // yt-dlp process ids that belong to this job
    @Volatile var message = ""
    @Volatile var result: JSONObject? = null
    @Volatile var mode = ""
    @Volatile var urls = JSONArray()
    @Volatile var links = JSONArray()
    val raw = JSONArray()
    private val log = JSONArray()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized fun addLog(msg: String, level: String = "info") {
        log.put(JSONObject().put("time", fmt.format(Date())).put("level", level).put("message", msg))
        while (log.length() > 250) log.remove(0)
    }

    fun fail(msg: String) {
        error = msg; stage = "Failed"; status = "error"; addLog(msg, "error")
    }

    @Synchronized fun toJson(): String {
        val o = JSONObject()
            .put("id", id).put("kind", kind).put("status", status).put("stage", stage)
            .put("progress", progress).put("current_pct", currentPct).put("speed", speed).put("eta", eta)
            .put("downloaded_bytes", bytes).put("overall_pct", overallPct).put("current_file", currentFile).put("completed_items", completed).put("total_items", total)
            .put("mode", mode).put("urls", urls).put("raw", raw).put("links", links)
            .put("paused", paused).put("title", title).put("workers", workers).put("live", live).put("items", items)
            .put("log", log).put("message", message)
        error?.let { o.put("error", it) }
        result?.let { o.put("result", it) }
        return o.toString()
    }
}

private class Cancelled : Exception()

object Engine {
    private var app: Context? = null
    val jobs = ConcurrentHashMap<String, Job>()
    @Volatile private var ready = false
    @Volatile private var initError: String? = null
    private val FALLBACK = Regex("(?i)sign in|not a bot|challenge|format is not available|requested format|javascript|po token|only images")
    @Volatile private var ariaReady = false
    private val SINGLE_VIDEO = Regex("(?i)/(?:reels?|tv|watch|videos?|shorts|status|clip|v)/|[?&]v=|fb\\.watch|/share/[vr]/")
    private val TERABOX = Regex("(?i)terabox|1024tera|4funbox|mirrobox|nephobox|momerybox|terafileshare|teraboxlink")
    private val BOT = Regex("(?i)not a bot|sign in to confirm")
    private val SPOTIFY = Regex("open\\.spotify\\.com/(?:intl-[\\w-]+/)?(track|album|playlist)/([A-Za-z0-9]+)")
    private val RX_SPEED = Regex("at\\s+([\\d.]+)\\s*([KMGT]?i?B)/s")
    private val RX_ITEM = Regex("Downloading (?:item|video) (\\d+) of (\\d+)")
    private val ctx: Context get() = app!!
    private val prefs get() = ctx.getSharedPreferences("5d", Context.MODE_PRIVATE)
    private var lastNotif = 0L

    fun init(c: Context) {
        if (app != null) return
        app = c.applicationContext
        thread {
            try {
                YoutubeDL.getInstance().init(ctx)
                FFmpeg.init(ctx)
                try { Aria2c.init(ctx); ariaReady = true } catch (e: Throwable) {}
                ready = true
                // warm-up: loads Python + yt-dlp into the OS file cache so the first real fetch is not a cold start
                try { YoutubeDL.getInstance().execute(YoutubeDLRequest(emptyList<String>()).addOption("--version")) } catch (_: Throwable) {}
                // the nightly update must not collide with the first fetch: wait, and only run while nothing is downloading
                try { Thread.sleep(30_000) } catch (_: InterruptedException) {}
                while (jobs.values.any { it.kind == "download" && (it.status == "running" || it.status == "paused") }) try { Thread.sleep(15_000) } catch (_: InterruptedException) { break }
                autoUpdate()
            } catch (e: Throwable) {
                initError = e.message ?: e.toString()
            }
        }
    }

    /** YouTube breaks old yt-dlp builds constantly; refresh from the nightly channel at most every 12h. */
    private fun autoUpdate() {
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("last_update", 0L) < 12 * 3600_000L) return
        try {
            YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.NIGHTLY)
            prefs.edit().putLong("last_update", now).apply()
        } catch (e: Throwable) {}
    }

    /** QuickJS runtime (bundled as libqjs.so) lets yt-dlp solve YouTube's JS challenge, like deno/node do on the PC.
     *  Only used once yt-dlp was updated at least once: the old bundled build doesn't know --remote-components. */
    /** Persistent cache: keeps the downloaded EJS solver scripts and solved player results between runs. */
    private fun commonArgs(): List<String> =
        listOf("--cache-dir", File(ctx.filesDir, "ytcache").apply { mkdirs() }.absolutePath, "--socket-timeout", "15", "--extractor-retries", "2",
            // skipping the ~150 machine-translated caption lists makes YouTube's answer much smaller and quicker to process
            "--extractor-args", "youtube:skip=translated_subs")

    private fun jsArgs(): List<String> {
        val qjs = File(ctx.applicationInfo.nativeLibraryDir, "libqjs.so")
        if (!qjs.exists() || prefs.getLong("last_update", 0L) == 0L) return emptyList()
        return listOf("--js-runtimes", "quickjs:" + qjs.absolutePath, "--remote-components", "ejs:github")
    }

    /** android_vr ignores cookies (and fails for logged-in sessions), so use the TV client when cookies are loaded. */
    private fun fallbackArgs(cookie: String?) =
        listOf("--extractor-args", "youtube:player_client=" + (if (cookie != null) "default,tv_simply" else "default,android_vr,tv_simply") + ";skip=translated_subs")

    /** aria2c options placed AFTER the library's own (it re-sets --external-downloader-args and would wipe ours); null = keep the library's. */
    private fun ariaArgs(conns: Int): String? {
        val cert = File(ctx.noBackupFilesDir, "youtubedl-android/packages/python/usr/etc/tls/cert.pem")
        if (!cert.exists()) return null
        return "aria2c:-x $conns -s $conns -k 1M --file-allocation=none --max-tries=6 --retry-wait=2 --connect-timeout=10 --timeout=20 --summary-interval=0 --ca-certificate=${cert.absolutePath}"
    }

    /** YouTube's own tiny title endpoint: answers in a blink, so the fetch screen can show what is being read while yt-dlp works. */
    private fun oembedTitle(u: String): String? = try {
        val c = URL("https://www.youtube.com/oembed?format=json&url=" + java.net.URLEncoder.encode(u, "UTF-8")).openConnection() as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 4000
        try { str(JSONObject(c.inputStream.use { readLimited(it, 200_000) }), "title").takeIf { it.isNotEmpty() } } finally { c.disconnect() }
    } catch (_: Exception) { null }

    // all yt-dlp processes of ALL jobs share these slots (phones choke on 10 parallel Python processes)
    private val GATE = java.util.concurrent.Semaphore(maxOf(2, minOf(4, Runtime.getRuntime().availableProcessors() / 2)))
    private val startLock = Any()
    @Volatile private var botUntil = 0L        // after a YouTube "confirm you're not a bot" every start waits until then
    private var lastYtStart = 0L

    private fun newJob(kind: String): Job = Job(UUID.randomUUID().toString().take(12), kind).also { jobs[it.id] = it }

    private fun awaitReady(j: Job): Boolean {
        var n = 0
        while (!ready && initError == null && n < 900) { Thread.sleep(100); n++ }
        if (!ready) j.fail("Engine failed to start: ${initError ?: "timeout"}")
        return ready
    }

    private fun clean(e: Throwable): String {
        val m = e.message ?: e.toString()
        val line = m.lines().lastOrNull { it.contains("ERROR") } ?: m.lines().firstOrNull { it.isNotBlank() } ?: m
        val msg = line.removePrefix("ERROR: ").trim()
        if (TERABOX.containsMatchIn(msg)) return "Terabox links are not supported yet: yt-dlp has no Terabox extractor and the app has no Terabox resolver."
        if (BOT.containsMatchIn(msg)) return "YouTube is checking this connection (\"confirm you're not a bot\"). The app already retried with other clients. Wait a few minutes, or tap ◍ and add a cookies.txt (it is saved for good once added), then tap ⟳ to update the engine."
        val low = msg.lowercase()
        if (listOf("login required", "rate-limit reached", "need to log in", "log in to", "requested content is not available", "nsfw", "restricted video").any { it in low })
            return "This site wants a logged-in session. Tap ◍, upload a cookies.txt exported while logged in, and retry."
        if ("unsupported url" in low) return "This link isn't supported (or it's a profile/page, not a post). Paste a direct post/video link."
        if ("no video could be found" in low || "there is no video" in low) return "No video in this post (image-only?). Photos are tried automatically; if it still fails, upload cookies.txt."
        if ("http error 429" in low || "too many requests" in low) return "Rate-limited by the site. Wait a few minutes or use fresh cookies."
        if ("http error 403" in low) return "The site blocked this request (HTTP 403). Refresh cookies.txt and retry."
        if ("http error 404" in low) return "Video not found or private."
        return msg.take(300)
    }

    fun getJob(id: String): String = jobs[id]?.toJson() ?: ""

    /** Stops every yt-dlp process of a job (a job can run several in parallel). */
    private fun killAll(j: Job) {
        for (p in j.procIds.toList() + j.id) try { YoutubeDL.getInstance().destroyProcessById(p) } catch (e: Throwable) {}
    }

    /** Pause = stop the yt-dlp processes but keep their partial files; resume re-runs them and they continue from them. */
    fun pause(id: String) {
        val j = jobs[id] ?: return
        if (j.kind != "download" || j.paused || j.status == "done" || j.status == "error" || j.status == "cancelled") return
        if (j.stage.startsWith("Saving") || j.stage == "Complete") return      // nothing left to pause
        j.pauseGen++
        j.paused = true; j.status = "paused"; j.stage = "Paused"; j.speed = 0.0
        killAll(j)
    }

    /** Downloads that are still going (running, queued or paused), oldest first: lets the UI rebuild its dock after a reload. */
    fun listJobs(): String {
        val out = JSONArray()
        for (j in jobs.values.filter { it.kind == "download" && (it.status == "queued" || it.status == "running" || it.status == "paused") }.sortedBy { it.created })
            out.put(JSONObject().put("id", j.id).put("title", j.title.ifEmpty { j.id }))
        return out.toString()
    }

    fun resume(id: String) {
        val j = jobs[id] ?: return
        if (!j.paused) return
        j.paused = false; j.status = "running"; j.stage = "Resuming…"
    }

    private fun waitResume(j: Job) {
        while (j.paused && !j.cancel) Thread.sleep(300)
        if (j.cancel) throw Cancelled()
    }

    fun cancel(id: String) {
        val j = jobs[id] ?: return
        j.cancel = true
        killAll(j)
    }

    /** The cookies file to use: the one the page names, else the one saved last time (so a restart / reload never "forgets" it). */
    fun cookiePath(name: String): String? {
        val dir = File(ctx.filesDir, "cookies")
        for (n in listOf(name, prefs.getString("cookie_file", "") ?: "")) {
            if (n.isEmpty()) continue
            val f = File(dir, File(n).name)
            if (f.isFile && f.length() > 0) return f.absolutePath
        }
        return null
    }
    fun hasCookies(): Boolean = cookiePath("") != null
    fun clearCookies() {
        File(ctx.filesDir, "cookies").listFiles()?.forEach { it.delete() }
        prefs.edit().remove("cookie_file").apply()
    }

    fun saveCookies(text: String): String {
        if (!text.lineSequence().any { it.count { c -> c == '\t' } >= 6 })
            throw Exception("That doesn't look like a Netscape cookies.txt (tab-separated lines). Export it again with a \"Get cookies.txt\" browser extension.")
        val d = File(ctx.filesDir, "cookies").apply { mkdirs() }
        val f = File(d, "cookies.txt")
        f.writeText(text)
        prefs.edit().putString("cookie_file", f.name).apply()
        d.listFiles()?.filter { it.name != f.name && System.currentTimeMillis() - it.lastModified() > 3600_000L }?.forEach { it.delete() }   // old per-run copies
        return f.name
    }

    // ------------------------------------------------------------------ probe
    fun startProbe(text: String, cookies: String): String {
        val j = newJob("probe")
        thread {
            try { runProbe(j, text, cookiePath(cookies)) } catch (e: Throwable) { j.fail(clean(e)) }
        }
        return j.id
    }

    private val infoCache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>?) = size > 24
    }
    private val infoAt = ConcurrentHashMap<String, Long>()
    private fun cachePut(u: String, raw: String) {
        infoAt[u] = System.currentTimeMillis()
        synchronized(infoCache) {
            infoCache[u] = raw
            // also under the canonical page URL, which is what the UI sends later for "Watch"
            Regex("\"webpage_url\"\\s*:\\s*\"([^\"]+)\"").find(raw)?.groupValues?.get(1)?.let { infoCache[it] = raw; infoAt[it] = System.currentTimeMillis() }
        }
    }
    /** `maxAgeMs`: stream links inside the info expire after a few hours, so reuse only what is fresh. */
    private fun cacheGet(u: String, maxAgeMs: Long = Long.MAX_VALUE): String? {
        if (System.currentTimeMillis() - (infoAt[u] ?: 0L) > maxAgeMs) return null
        return synchronized(infoCache) { infoCache[u] }
    }

    /** The info the probe already fetched, written to a file so the download can start without extracting the page again. */
    private fun infoFileFor(jobId: String, k: Int, url: String): File? {
        if (url.startsWith("direct:") || url.startsWith("ytsearch")) return null
        val raw = cacheGet(url, 80 * 60_000L) ?: return null
        if (raw.length > 12_000_000 || !raw.contains("\"formats\"")) return null
        return try {
            if (JSONObject(raw).has("entries")) null
            else File(ctx.cacheDir, "info_${jobId}_$k.json").apply { writeText(raw) }
        } catch (_: Exception) { null }
    }

    private class PlEntry(val url: String, val title: String)
    private val plCache = object : LinkedHashMap<String, Pair<Long, List<PlEntry>>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<Long, List<PlEntry>>>?) = size > 30
    }

    /** Playlist entries (flat) from a `-J --flat-playlist` dump. Empty entries are skipped exactly like the UI does, so item numbers line up. */
    private fun plParse(raw: String): List<PlEntry> {
        val out = ArrayList<PlEntry>()
        try {
            val arr = JSONObject(raw).optJSONArray("entries") ?: return out
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                var vu = str(e, "url").ifEmpty { str(e, "webpage_url") }
                if (vu.isNotEmpty() && !vu.startsWith("http")) vu = "https://www.youtube.com/watch?v=$vu"
                out.add(PlEntry(vu, str(e, "title")))
            }
        } catch (_: Exception) {}
        return out
    }
    private fun plStore(u: String, raw: String) {
        val l = plParse(raw)
        if (l.isNotEmpty()) synchronized(plCache) { plCache[u] = System.currentTimeMillis() to l }
    }
    private fun plGet(u: String): List<PlEntry>? = synchronized(plCache) { plCache[u]?.takeIf { System.currentTimeMillis() - it.first < 3 * 3600_000L }?.second }

    private fun dump(url: String, mode: String, cookie0: String?): String {
        val ck = cookie0?.let { copyCookie(it, "p" + UUID.randomUUID().toString().take(6)) }   // yt-dlp writes its cookie file back: never share one between processes
        try { return dump2(url, mode, ck ?: cookie0, cookie0) } finally { ck?.let { File(it).delete() } }
    }
    private fun dump2(url: String, mode: String, cookie: String?, cookieOrig: String?): String {
        fun go(extra: List<String>): String {
            val r = YoutubeDLRequest(url)
            r.addOption("-J"); r.addOption(mode); r.addOption("--no-warnings")
            if (cookie != null) r.addOption("--cookies", cookie)
            r.addCommands(commonArgs()); r.addCommands(jsArgs())
            if (extra.isNotEmpty()) r.addCommands(extra)
            return YoutubeDL.getInstance().execute(r).out
        }
        return try {
            go(emptyList())
        } catch (e: Exception) {
            if (FALLBACK.containsMatchIn(e.message ?: "")) go(fallbackArgs(cookieOrig)) else throw e
        }
    }

    private fun runProbe(j: Job, text: String, cookie: String?) {
        val urls = Regex("https?://[^\\s,]+").findAll(text).map { it.value }.distinct().take(20).toList()
        if (urls.isEmpty()) { j.fail("Please paste at least one link."); return }
        j.status = "fetching"; j.stage = "Parsing links"; j.progress = 8; j.urls = JSONArray(urls)
        if (!awaitReady(j)) return
        j.addLog("Engine ready. " + if (cookie != null) "Cookies file: loaded ✓" else "No cookies file (optional — only needed when a site asks you to sign in).")
        if (urls.size > 1 || SPOTIFY.containsMatchIn(urls[0]) || extOf(urls[0]).isNotEmpty()) { runMultiProbe(j, urls, cookie); return }
        val u = urls[0]
        val playlist = u.contains("list=")
        j.mode = if (playlist) "playlist" else "single"
        j.stage = if (playlist) "Reading playlist" else "Reading link"; j.progress = 40
        j.addLog("Reading metadata (yt-dlp and page scan run in parallel)…")
        val alt = startFallback(u)
        val hit = if (playlist) null else cacheGet(u, 30 * 60_000L)?.takeIf { it.contains("\"formats\"") }
        if (hit != null) j.addLog("Reusing the result fetched a moment ago.", "ok")
        else if (YT_HOST.containsMatchIn(u) && !playlist) thread {
            oembedTitle(u)?.let { t -> j.addLog("Found: $t", "ok"); if (j.status == "fetching") j.stage = "Reading “${t.take(60)}”" }
        }
        val raw = hit ?: try {
            dump(u, if (playlist) "--flat-playlist" else "--no-playlist", cookie)
        } catch (e: Exception) {
            j.addLog("yt-dlp: ${clean(e)} — trying other methods…", "warn")
            val items = alt.await()
            if (items.isEmpty()) throw e
            val c = Collected(); addMedia(c, items); j.addLog("Found ${items.size} file(s) by page scan.", "ok")
            finishMulti(j, c, null); return
        }
        if (!playlist) cachePut(u, raw) else plStore(u, raw)
        j.raw.put(raw)
        j.addLog("Metadata received.", "ok")
        j.stage = "Ready"; j.progress = 100; j.status = "probe_done"
    }


    // ------------------------------------------------------------ watch without saving
    private class Fmt(val o: JSONObject) {
        val url: String = o.optString("url", "")
        val h: Int = o.optInt("height", 0)
        val proto: String = o.optString("protocol", "https")
        val ext: String = o.optString("ext", "")
        private fun cod(k: String): String { val v = o.optString(k, "unknown"); return if (v == "null" || v.isEmpty()) "unknown" else v }
        val vc = cod("vcodec"); val ac = cod("acodec")
        val hasV get() = vc != "none"
        val hasA get() = ac != "none"
        val rate: Double get() = maxOf(o.optDouble("abr", 0.0), o.optDouble("tbr", 0.0))
        val vRank: Int get() = when { vc.startsWith("avc1") || vc.startsWith("h264") -> 0; vc.startsWith("vp9") || vc.startsWith("vp09") -> 1; vc.startsWith("av01") -> 3; else -> 2 }
        val aRank: Int get() = if (ext == "m4a" || ext == "mp4" || ac.startsWith("mp4a")) 0 else 1
    }

    private val slog = java.util.ArrayDeque<String>()
    private fun slogAdd(m: String) { synchronized(slog) { slog.add(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + " " + m); while (slog.size > 30) slog.removeFirst() } }
    fun streamLog(): String = synchronized(slog) { JSONArray(slog.toList()).toString() }

    private class StreamSrc(val url: String, val headers: Map<String, String>, val mime: String)
    private val streams = java.util.concurrent.ConcurrentHashMap<String, StreamSrc>()

    /** Plays through the app: the WebView asks /stream/<token>, openStream() fetches it with yt-dlp's own headers. */
    private fun proxied(f: Fmt): String {
        if (!(f.proto == "https" || f.proto == "http")) return f.url        // HLS etc.: hand over as it is
        val hs = HashMap<String, String>()
        f.o.optJSONObject("http_headers")?.let { h -> val ks = h.keys(); while (ks.hasNext()) { val k = ks.next(); hs[k] = h.optString(k) } }
        val mime = when (f.ext) {
            "mp4" -> if (f.hasV) "video/mp4" else "audio/mp4"
            "m4a" -> "audio/mp4"
            "webm" -> if (f.hasV) "video/webm" else "audio/webm"
            "mp3" -> "audio/mpeg"; "ogg", "opus" -> "audio/ogg"
            else -> "application/octet-stream"
        }
        val tok = java.util.UUID.randomUUID().toString().replace("-", "")
        if (streams.size > 40) streams.clear()
        streams[tok] = StreamSrc(f.url, hs, mime)
        return "https://appassets.androidplatform.net/stream/$tok"
    }

    fun openStream(tok: String, range: String?): WebResourceResponse? {
        val s = streams[tok] ?: return null
        return try {
            val c = URL(s.url).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = true
            for ((k, v) in s.headers) c.setRequestProperty(k, v)
            if (c.getRequestProperty("User-Agent") == null) c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Range", range ?: "bytes=0-")
            val code = c.responseCode
            slogAdd("stream ${URL(s.url).host} range=${range ?: "none"} -> HTTP $code type=${c.contentType} len=${c.getHeaderField("Content-Length")} mime=${s.mime}")
            val hdr = HashMap<String, String>()
            hdr["Accept-Ranges"] = "bytes"; hdr["Access-Control-Allow-Origin"] = "*"
            val status = if (code == 206 && range == null) 200 else code
            if (status == 206) c.getHeaderField("Content-Range")?.let { hdr["Content-Range"] = it }
            c.getHeaderField("Content-Length")?.let { hdr["Content-Length"] = it }
            val st = (if (code >= 400) c.errorStream else c.inputStream) ?: return null
            val body = object : java.io.FilterInputStream(st) {
                override fun close() { try { super.close() } finally { c.disconnect() } }
            }
            WebResourceResponse(s.mime, null, status, if (status == 206) "Partial Content" else if (status < 400) "OK" else "Error", hdr, body)
        } catch (e: Exception) {
            slogAdd("stream error: ${e.javaClass.simpleName}: ${(e.message ?: "").take(120)}")
            WebResourceResponse(s.mime, null, 502, "Bad Gateway", mapOf("Access-Control-Allow-Origin" to "*"), java.io.ByteArrayInputStream(ByteArray(0)))
        }
    }

    fun startStream(json: String): String {
        val d = JSONObject(json)
        val j = newJob("stream")
        val cookie = cookiePath(d.optString("cookies_file", ""))
        thread {
            try { runStream(j, d.optString("url", ""), d.optInt("resolution", 0), d.optString("media_type", "video"), cookie, d.optString("video_id", ""), d.optString("audio_id", "")) }
            catch (e: Throwable) { j.fail(clean(e)) }
        }
        return j.id
    }

    private fun finishStream(j: Job, out: JSONObject) {
        j.result = out; j.stage = "Ready"; j.progress = 100; j.status = "stream_done"
    }

    /** Finds a playable stream URL for the chosen quality (no download). HD YouTube-style formats come as
     *  separate video and audio URLs; the page plays them together and keeps them in sync. */
    private fun runStream(j: Job, url: String, res: Int, media: String, cookie: String?, vidId: String = "", audId: String = "") {
        j.status = "fetching"; j.stage = "Preparing stream"; j.progress = 15
        if (url.isBlank()) { j.fail("Nothing to play."); return }
        if (url.startsWith("direct:")) {
            val u = url.removePrefix("direct:"); val e = extOf(u)
            finishStream(j, JSONObject().put("kind", if (e.isEmpty()) "video" else kindOfExt(e)).put("url", u).put("title", nameOf(u, "file")))
            return
        }
        if (!awaitReady(j)) return
        j.stage = "Finding the best stream"; j.progress = 40
        var info = JSONObject(cacheGet(url)?.takeIf { it.contains("\"formats\"") } ?: dump(url, "--no-playlist", cookie).also { cachePut(url, it) })
        if (info.has("entries")) info = info.getJSONArray("entries").optJSONObject(0) ?: throw Exception("No playable result.")
        val arr = info.optJSONArray("formats")
        val fm = (0 until (arr?.length() ?: 0)).mapNotNull { arr!!.optJSONObject(it) }.map { Fmt(it) }.filter { it.url.startsWith("http") }
        val prog = fm.filter { it.proto == "https" || it.proto == "http" }
        val hls = fm.filter { it.proto.startsWith("m3u8") }
        val bestA = prog.filter { it.hasA && !it.hasV }.sortedWith(compareByDescending<Fmt> { it.rate }.thenBy { it.aRank }).firstOrNull()
        val out = JSONObject().put("title", str(info, "title").ifEmpty { "Preview" })
        var chosenV: Fmt? = null; var chosenA: Fmt? = null
        fun single(f: Fmt, kind: String, note: String? = null) {
            chosenV = f
            out.put("kind", kind).put("url", proxied(f))
            if (f.h > 0) out.put("height", f.h)
            if (note != null) out.put("note", note)
        }
        fun byQ(l: List<Fmt>) = l.sortedWith(compareByDescending<Fmt> { it.h }.thenBy { it.vRank })
        var ok = false
        // the exact streams the user picked in the quality list (instant, no guessing)
        run {
            val fa = if (audId.isNotEmpty()) fm.firstOrNull { it.o.optString("format_id") == audId } else null
            if (media == "audio") {
                if (fa != null) { single(fa, if (fa.proto.startsWith("m3u8")) "hls" else "audio"); ok = true }
            } else if (vidId.isNotEmpty()) {
                val fv = fm.firstOrNull { it.o.optString("format_id") == vidId }
                if (fv != null) {
                    single(fv, if (fv.proto.startsWith("m3u8")) "hls" else "video")
                    if (!fv.hasA && fa != null) { out.put("audio_url", proxied(fa)); chosenA = fa; out.put("note", "HD stream: video and audio load separately and are kept in sync.") }
                    ok = true
                }
            }
        }
        if (ok) {
        } else if (media == "audio") {
            val a = bestA ?: prog.filter { it.hasA }.minByOrNull { it.h } ?: hls.firstOrNull { it.hasA }
            if (a != null) { single(a, if (a.proto.startsWith("m3u8")) "hls" else "audio"); ok = true }
        } else {
            fun choose(cap: Int): Boolean {
                val comb = byQ(prog.filter { it.hasV && it.hasA && it.h <= cap }).firstOrNull()
                val vo = byQ(prog.filter { it.hasV && !it.hasA && it.h in 1..cap }).firstOrNull()
                if (vo != null && bestA != null && (comb == null || vo.h > comb.h)) {
                    single(vo, "video", "HD stream: video and audio load separately and are kept in sync."); out.put("audio_url", proxied(bestA)); chosenA = bestA; return true
                }
                if (comb != null) { single(comb, "video"); return true }
                val hl = byQ(hls.filter { it.hasV && it.h <= cap }).firstOrNull()
                if (hl != null) { single(hl, "hls"); return true }
                if (vo != null) { single(vo, "video", "This stream has no audio."); return true }
                return false
            }
            val minH = fm.filter { it.hasV && it.h > 0 }.minOfOrNull { it.h } ?: Int.MAX_VALUE
            ok = choose(if (res > 0) res else Int.MAX_VALUE) || choose(minH) || choose(Int.MAX_VALUE)
        }
        if (!ok) {
            val gu = info.optString("url", "")
            if (gu.startsWith("http")) { out.put("kind", if (media == "audio") "audio" else "video").put("url", gu); ok = true }
        }
        if (!ok) { j.fail("No directly playable stream found for this link. Use Download instead."); return }
        // fallbacks the player tries automatically if the first way does not start: direct links, then one combined file
        val alts = JSONArray()
        fun alt(label: String, v: String, a: String?) { alts.put(JSONObject().put("label", label).put("url", v).apply { if (a != null) put("audio_url", a) }) }
        val cv = chosenV; val ca = chosenA
        if (cv != null && (cv.proto == "https" || cv.proto == "http")) alt("direct link", cv.url, ca?.url)
        if (media != "audio") {
            val comb = byQ(prog.filter { it.hasV && it.hasA && (cv == null || cv.h == 0 || it.h <= cv.h) }).firstOrNull() ?: byQ(prog.filter { it.hasV && it.hasA }).firstOrNull()
            if (comb != null && comb !== cv) { alt("single file ${comb.h}p", proxied(comb), null); alt("single file ${comb.h}p direct", comb.url, null) }
        }
        out.put("alts", alts)
        slogAdd("stream ready: ${out.optString("kind")} ${out.optInt("height", 0)}p, ${alts.length()} fallback(s)")
        finishStream(j, out)
    }

    // ------------------------------------------------------------ watch player data (qualities, audio tracks, captions)
    private val LANG = mapOf("en" to "English", "hi" to "Hindi", "es" to "Spanish", "fr" to "French", "de" to "German", "ja" to "Japanese", "ko" to "Korean",
        "ru" to "Russian", "pt" to "Portuguese", "it" to "Italian", "ar" to "Arabic", "ta" to "Tamil", "te" to "Telugu", "bn" to "Bengali", "mr" to "Marathi",
        "pa" to "Punjabi", "ur" to "Urdu", "zh" to "Chinese", "tr" to "Turkish", "id" to "Indonesian", "th" to "Thai", "vi" to "Vietnamese", "ml" to "Malayalam",
        "kn" to "Kannada", "gu" to "Gujarati")
    private fun langName(code: String): String { val c = code.trim().lowercase(); return LANG[c] ?: LANG[c.substringBefore('-')] ?: code.uppercase() }

    private class SubSrc(val url: String, val headers: Map<String, String>)
    private val subs = ConcurrentHashMap<String, SubSrc>()

    /** Caption file for the player: the WebView asks /sub/<token>. VTT and SRT are passed through (the page parses both). */
    fun openSub(tok: String): WebResourceResponse? {
        val s = subs[tok] ?: return null
        return try {
            val c = URL(s.url).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 20000; c.instanceFollowRedirects = true
            for ((k, v) in s.headers) if (!k.equals("accept-encoding", true) && !k.equals("range", true) && !k.equals("host", true)) c.setRequestProperty(k, v)
            if (c.getRequestProperty("User-Agent") == null) c.setRequestProperty("User-Agent", UA)
            val body = try { c.inputStream.use { readLimited(it, 3_000_000) } } finally { c.disconnect() }
            WebResourceResponse("text/vtt", "utf-8", 200, "OK", mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store"), java.io.ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)))
        } catch (e: Exception) {
            WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", mapOf("Access-Control-Allow-Origin" to "*"), java.io.ByteArrayInputStream(ByteArray(0)))
        }
    }

    fun startWatch(json: String): String {
        val d = JSONObject(json)
        val j = newJob("watch")
        val cookie = cookiePath(d.optString("cookies_file", ""))
        val caps = d.optString("caps", "").split(',').filter { it.isNotEmpty() }.toSet()
        thread {
            try { runWatch(j, d.optString("url", "").trim(), cookie, caps, d.optBoolean("fresh", false)) }
            catch (e: Throwable) { j.fail(clean(e)) }
        }
        return j.id
    }

    private fun famOf(vc: String, ext: String): String {
        val v = vc.lowercase()
        return when {
            v.startsWith("avc") || v.startsWith("h264") -> "avc1"
            v.startsWith("vp9") || v.startsWith("vp09") -> "vp9"
            v.startsWith("av01") || v.startsWith("av1") -> "av1"
            v.startsWith("hvc") || v.startsWith("hev") || v.startsWith("h265") -> "hevc"
            v.isEmpty() && ext in setOf("mp4", "m4v", "mov") -> "avc1"
            else -> "other"
        }
    }

    private fun heightOf(o: JSONObject): Int {
        val h = o.optInt("height", 0); if (h > 0) return h
        for (k in listOf("resolution", "format_note", "format", "format_id")) {
            val x = str(o, k)
            Regex("(\\d{3,4})x(\\d{3,4})").find(x)?.let { return it.groupValues[2].toInt() }
            Regex("(?<!\\d)(\\d{3,4})p").find(x)?.let { return it.groupValues[1].toInt() }
        }
        val w = o.optInt("width", 0)
        return if (w > 0) w * 9 / 16 else 0
    }

    private fun runWatch(j: Job, url: String, cookie: String?, caps: Set<String>, fresh: Boolean) {
        j.status = "fetching"; j.stage = "Preparing player"; j.progress = 15
        if (url.isBlank()) { j.fail("Nothing to play."); return }
        val out: JSONObject
        if (url.startsWith("direct:")) {
            val u = url.removePrefix("direct:"); val e = extOf(u)
            val kind = if (e.isEmpty()) "video" else kindOfExt(e)
            val v = JSONObject().put("h", 0).put("label", if (kind == "audio") "Audio" else "Original").put("size", 0).put("enc", false).put("codec", "")
                .put("url", if (u.startsWith("http")) proxiedUrl(u, emptyMap(), if (kind == "audio") "audio/mpeg" else "video/mp4") else u).put("audioOnly", kind == "audio")
            out = JSONObject().put("title", nameOf(u, "file")).put("duration", JSONObject.NULL).put("sep", false)
                .put("audios", JSONArray()).put("videos", JSONArray().put(v)).put("subs", JSONArray())
            if (kind == "image") { j.fail("This is an image, not a video."); return }
        } else {
            if (!awaitReady(j)) return
            j.stage = "Finding the best streams"; j.progress = 40
            var raw = if (fresh) null else cacheGet(url)?.takeIf { it.contains("\"formats\"") }
            if (raw == null) raw = dump(url, "--no-playlist", cookie).also { cachePut(url, it) }
            var info = JSONObject(raw)
            if (info.has("entries")) info = info.getJSONArray("entries").optJSONObject(0) ?: throw Exception("No playable result.")
            out = buildWatch(info, caps)
        }
        slogAdd("watch ready: ${out.getJSONArray("videos").length()} quality(ies), ${out.getJSONArray("audios").length()} audio, ${out.getJSONArray("subs").length()} captions")
        j.result = out; j.stage = "Ready"; j.progress = 100; j.status = "watch_done"
    }

    private fun proxiedUrl(url: String, hs: Map<String, String>, mime: String): String {
        val tok = UUID.randomUUID().toString().replace("-", "")
        if (streams.size > 60) streams.clear()
        streams[tok] = StreamSrc(url, hs, mime)
        return "https://appassets.androidplatform.net/stream/$tok"
    }

    private fun buildWatch(info: JSONObject, caps: Set<String>): JSONObject {
        val dur = info.optDouble("duration", 0.0).let { if (it.isNaN() || it <= 0) 0.0 else it }
        val arr = info.optJSONArray("formats")
        val protoOk = setOf("https", "http", "m3u8", "m3u8_native")
        var fm = (0 until (arr?.length() ?: 0)).mapNotNull { arr!!.optJSONObject(it) }
            .filter { str(it, "url").startsWith("http") && (str(it, "protocol").ifEmpty { "https" }) in protoOk }
        if (fm.isEmpty() && str(info, "url").startsWith("http") && (str(info, "protocol").ifEmpty { "https" }) in protoOk) fm = listOf(info)
        if (fm.isEmpty()) throw Exception("No directly playable stream found for this link. Use Download instead.")
        val infoHd = HashMap<String, String>()
        info.optJSONObject("http_headers")?.let { h -> val ks = h.keys(); while (ks.hasNext()) { val k = ks.next(); infoHd[k] = h.optString(k) } }
        fun hdOf(o: JSONObject): Map<String, String> {
            val hs = HashMap<String, String>(); val h = o.optJSONObject("http_headers")
            if (h != null) { val ks = h.keys(); while (ks.hasNext()) { val k = ks.next(); hs[k] = h.optString(k) } } else hs.putAll(infoHd)
            return hs
        }
        fun isHttp(o: JSONObject) = str(o, "protocol").ifEmpty { "https" }.let { it == "https" || it == "http" }
        fun mimeOf(o: JSONObject, video: Boolean) = when (str(o, "ext")) {
            "mp4" -> if (video) "video/mp4" else "audio/mp4"; "m4a" -> "audio/mp4"
            "webm" -> if (video) "video/webm" else "audio/webm"; "mp3" -> "audio/mpeg"; "ogg", "opus" -> "audio/ogg"
            else -> "application/octet-stream"
        }
        fun play(o: JSONObject, video: Boolean) = if (isHttp(o)) proxiedUrl(str(o, "url"), hdOf(o), mimeOf(o, video)) else str(o, "url")
        fun novc(o: JSONObject) = str(o, "vcodec").let { it.isEmpty() || it == "none" }
        fun noac(o: JSONObject) = str(o, "acodec").let { it.isEmpty() || it == "none" }
        fun rate(o: JSONObject) = maxOf(o.optDouble("abr", 0.0).let { if (it.isNaN()) 0.0 else it }, o.optDouble("tbr", 0.0).let { if (it.isNaN()) 0.0 else it })
        fun fsize(o: JSONObject): Long {
            val s = maxOf(o.optLong("filesize", 0L), o.optLong("filesize_approx", 0L))
            return if (s > 0) s else if (dur > 0 && o.optDouble("tbr", 0.0) > 0) (o.optDouble("tbr", 0.0) * 125 * dur).toLong() else 0L
        }
        fun lname(o: JSONObject): String = str(o, "language").let { if (it.isEmpty()) "" else langName(it) }

        // ---- audio tracks: best stream per language (dubs), or the bitrate/codec variants of one language
        val aud = fm.filter { novc(it) && !noac(it) }.sortedWith(compareByDescending<JSONObject> { it.optInt("language_preference", 0) }.thenByDescending { rate(it) })
        val langs = LinkedHashMap<String, MutableList<JSONObject>>()
        for (f in aud) langs.getOrPut(lname(f)) { ArrayList() }.add(f)
        val picks: List<JSONObject> = if (langs.size > 1) langs.values.map { it[0] }.take(12) else {
            val seen = HashSet<String>(); val l = ArrayList<JSONObject>()
            for (f in aud) if (seen.add(str(f, "acodec") + "|" + Math.round(rate(f)) + "|" + if (rate(f) == 0.0) str(f, "url") else "")) l.add(f)
            l.take(6)
        }
        val auds = JSONArray()
        for (f in picks) {
            val ac = str(f, "acodec").substringBefore('.').let { if (it.startsWith("mp4a")) "aac" else it }
            val tail = if (rate(f) > 0) "$ac ${rate(f).toInt()}k" else ac
            val nm = lname(f)
            auds.put(JSONObject().put("url", play(f, false)).put("abr", rate(f).toInt()).put("label", if (nm.isNotEmpty()) "$nm · $tail" else tail))
        }

        // ---- video qualities
        val allv = fm.filter { f -> !novc(f) || (str(f, "vcodec").isEmpty() && str(f, "acodec").isEmpty() && str(f, "ext") in setOf("mp4", "webm", "mkv", "mov", "m4v", "flv", "ts")) }
        val sep = auds.length() > 0 && allv.any { str(it, "acodec") == "none" }
        val pool = if (sep) allv.filter { str(it, "acodec") == "none" } else allv
        class Best(val f: JSONObject, val fam: String, val ok: Boolean, val tbr: Double)
        val best = java.util.TreeMap<Triple<Int, Int, Int>, Best>(compareBy<Triple<Int, Int, Int>>({ it.first }, { it.second }, { it.third }))
        for (f in pool) {
            val fam = famOf(str(f, "vcodec"), str(f, "ext")); val ok = fam in caps; val h = heightOf(f)
            val key = Triple(h, if (f.optDouble("fps", 0.0) > 30) 1 else 0, if (h > 0) 0 else (f.optDouble("tbr", 0.0) / 150).toInt())
            val cur = best[key]; val tb = f.optDouble("tbr", 0.0).let { if (it.isNaN()) 0.0 else it }
            if (cur == null || (ok && !cur.ok) || (ok == cur.ok && tb > cur.tbr)) best[key] = Best(f, fam, ok, tb)
        }
        val anyOk = best.values.any { it.ok }
        val vids = JSONArray()
        for ((key, b) in best) {
            if (anyOk && !b.ok && caps.isNotEmpty()) continue        // this phone cannot decode it and something playable exists
            val f = b.f; val h = key.first
            val lab = if (h > 0) "${h}p" + (if (key.second == 1) (f.optDouble("fps", 60.0).toInt()).toString() else "")
                else str(f, "format_note").ifEmpty { str(f, "format_id").ifEmpty { if (f.optDouble("tbr", 0.0) > 0) "${f.optDouble("tbr", 0.0).toInt()}k" else "Auto" } }
            val alts = JSONArray()
            if (isHttp(f)) alts.put(JSONObject().put("label", "direct link").put("url", str(f, "url")))
            vids.put(JSONObject().put("h", h).put("label", lab).put("size", fsize(f)).put("enc", !b.ok)
                .put("codec", if (b.fam != "other") b.fam else str(f, "vcodec")).put("url", play(f, true)).put("alts", alts))
        }
        var sepOut = sep; var audsOut = auds
        if (vids.length() == 0 && aud.isNotEmpty()) {
            vids.put(JSONObject().put("h", 0).put("label", "Audio").put("size", 0).put("enc", false).put("codec", "").put("url", play(aud[0], false))
                .put("alts", JSONArray()).put("audioOnly", true))
            sepOut = false; audsOut = JSONArray()
        }
        if (vids.length() == 0) throw Exception("No playable stream found for this link.")

        // ---- captions (VTT / SRT only; other formats need ffmpeg)
        val sl = JSONArray()
        fun pick(l: JSONArray?): JSONObject? {
            for (x in listOf("vtt", "srt")) for (i in 0 until (l?.length() ?: 0)) { val e = l!!.optJSONObject(i) ?: continue; if (str(e, "ext") == x && str(e, "url").isNotEmpty()) return e }
            return null
        }
        fun addSub(lang: String, l: JSONArray?, auto: Boolean) {
            val e = pick(l) ?: return
            if (sl.length() >= 40) return
            val tok = UUID.randomUUID().toString().replace("-", "")
            if (subs.size > 200) subs.clear()
            subs[tok] = SubSrc(str(e, "url"), infoHd)
            sl.put(JSONObject().put("token", tok).put("label", str(e, "name").ifEmpty { langName(lang) } + if (auto) " (auto)" else "").put("auto", auto))
        }
        info.optJSONObject("subtitles")?.let { s -> val ks = s.keys(); while (ks.hasNext()) { val k = ks.next(); if (k != "live_chat") addSub(k, s.optJSONArray(k), false) } }
        info.optJSONObject("automatic_captions")?.let { ac ->
            val keys = ArrayList<String>(); val it = ac.keys(); while (it.hasNext()) keys.add(it.next())
            val want = keys.filter { it.endsWith("-orig") }.ifEmpty { listOf("en", "hi").filter { it in keys } }
            for (k in want.take(3)) addSub(k.replace("-orig", ""), ac.optJSONArray(k), true)
        }
        return JSONObject().put("title", str(info, "title")).put("duration", if (dur > 0) dur else JSONObject.NULL).put("thumbnail", str(info, "thumbnail"))
            .put("sep", sepOut).put("audios", audsOut).put("videos", vids).put("subs", sl)
    }

    // ---------------------------------------------------------------- Spotify
    // Spotify audio is DRM-protected, so (like the PC version) we read the track list from the public embed
    // page and download each song from YouTube by searching "Artist - Title".
    private class Track(val q: String, val dur: Double, val cover: String)

    private fun str(o: JSONObject, k: String): String {
        val v = o.opt(k)
        return if (v == null || v == JSONObject.NULL) "" else v.toString()
    }

    @Volatile private var spCapped = false

    private fun spotifyTracks(kind: String, sid: String, warn: (String) -> Unit = {}): Pair<String, List<Track>> {
        spCapped = false
        if (kind == "playlist") {       // full list (any length) through the web-player route, like the PC version's spotapi
            try {
                val (name, rows) = SpotifyWeb(prefs).playlist(sid)
                val tr = rows.mapNotNull { r ->
                    val t = r.title.trim()
                    if (t.isEmpty()) null
                    else Track("${r.artist.replace('\u00a0', ' ').trim()} - $t".trim(' ', '-'), if (r.ms > 0) r.ms / 1000 else 0.0, r.cover)
                }
                if (tr.isNotEmpty()) return name to tr
            } catch (e: Exception) {
                warn("Full-playlist route failed (${(e.message ?: e.javaClass.simpleName).take(90)}); using the public preview (first ~100 tracks).")
            }
        }
        val c = (URL("https://open.spotify.com/embed/$kind/$sid").openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000; readTimeout = 20000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36")
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        }
        val html = try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
        val bad = "Could not read this Spotify link (private, or Spotify changed its page format)."
        val m = Regex("<script id=\"__NEXT_DATA__\" type=\"application/json\">(.*?)</script>", RegexOption.DOT_MATCHES_ALL).find(html)
            ?: throw Exception(bad)
        val ent = JSONObject(m.groupValues[1]).optJSONObject("props")?.optJSONObject("pageProps")
            ?.optJSONObject("state")?.optJSONObject("data")?.optJSONObject("entity") ?: throw Exception(bad)
        val name = str(ent, "name").ifEmpty { str(ent, "title") }.ifEmpty { "Spotify $kind" }
        val srcs = ent.optJSONObject("coverArt")?.optJSONArray("sources")
            ?: ent.optJSONObject("visualIdentity")?.optJSONArray("image")
        val cover = if (srcs != null && srcs.length() > 0) str(srcs.getJSONObject(srcs.length() - 1), "url") else ""
        val list = ent.optJSONArray("trackList")
        val rows = ArrayList<Triple<String, String, Double>>()   // title, artist, duration ms
        if (list != null && list.length() > 0) {
            for (i in 0 until list.length()) {
                val t = list.optJSONObject(i) ?: continue
                rows.add(Triple(str(t, "title"), str(t, "subtitle"), t.optDouble("duration", 0.0)))
            }
        } else if (kind == "track") {
            val arts = ent.optJSONArray("artists")
            val artist = (0 until (arts?.length() ?: 0)).joinToString(", ") { str(arts!!.getJSONObject(it), "name") }
            rows.add(Triple(str(ent, "title").ifEmpty { str(ent, "name") }, artist, ent.optDouble("duration", 0.0)))
        }
        val tracks = rows.mapNotNull { (title, artist, ms) ->
            val t = title.trim()
            if (t.isEmpty()) null
            else Track("${artist.replace('\u00a0', ' ').trim()} - $t".trim(' ', '-'), if (ms.isNaN()) 0.0 else ms / 1000, cover)
        }
        if (tracks.isEmpty()) throw Exception("No tracks found in this Spotify link.")
        spCapped = kind != "track" && tracks.size >= 100
        if (kind == "playlist" && spCapped) {           // second full-list route: public Web API with the anonymous token the embed page hands out
            val tok = JSONObject(m.groupValues[1]).optJSONObject("props")?.optJSONObject("pageProps")?.optJSONObject("state")
                ?.optJSONObject("settings")?.optJSONObject("session")?.optString("accessToken", "") ?: ""
            if (tok.isNotEmpty()) try {
                val more = spotifyV1(sid, tok, cover)
                if (more.size > tracks.size) { spCapped = false; return name to more }
            } catch (e: Exception) { warn("Spotify web-API route failed (${(e.message ?: e.javaClass.simpleName).take(80)}).") }
        }
        return name to tracks
    }

    /** Playlist through api.spotify.com/v1 (100 per page, follows `next`, waits on 429). */
    private fun spotifyV1(sid: String, tok: String, cover: String): List<Track> {
        var url: String? = "https://api.spotify.com/v1/playlists/$sid/tracks?limit=100"
        val out = ArrayList<Track>(); var tries = 0
        while (url != null && out.size < 5000) {
            val c = URL(url).openConnection() as HttpURLConnection
            val code: Int; val body: String; var wait = 2
            try {
                c.connectTimeout = 20000; c.readTimeout = 20000
                c.setRequestProperty("Authorization", "Bearer $tok"); c.setRequestProperty("User-Agent", UA)
                c.setRequestProperty("Origin", "https://open.spotify.com"); c.setRequestProperty("Referer", "https://open.spotify.com/")
                code = c.responseCode
                wait = (c.getHeaderField("Retry-After") ?: "2").toIntOrNull() ?: 2
                body = ((if (code >= 400) c.errorStream else c.inputStream)?.use { readLimited(it, 4_000_000) }) ?: ""
            } finally { c.disconnect() }
            if (code == 429 && tries++ < 4) { Thread.sleep(minOf(wait, 8) * 1000L); continue }
            if (code !in 200..299) { if (out.isNotEmpty()) break; throw Exception("HTTP $code") }
            val js = JSONObject(body); val items = js.optJSONArray("items")
            for (i in 0 until (items?.length() ?: 0)) {
                val tr = items!!.optJSONObject(i)?.optJSONObject("track") ?: continue
                val title = str(tr, "name").trim(); if (title.isEmpty()) continue
                val arts = tr.optJSONArray("artists")
                val artist = (0 until (arts?.length() ?: 0)).joinToString(", ") { str(arts!!.optJSONObject(it) ?: JSONObject(), "name") }
                val imgs = tr.optJSONObject("album")?.optJSONArray("images")
                val cv = if (imgs != null && imgs.length() > 0) str(imgs.getJSONObject(imgs.length() - 1), "url") else cover
                out.add(Track("${artist.trim()} - $title".trim(' ', '-'), tr.optDouble("duration_ms", 0.0) / 1000, cv))
            }
            url = js.optString("next", "").takeIf { it.startsWith("http") }
        }
        return out
    }

    private fun runMultiProbe(j: Job, urls: List<String>, cookie: String?) {
        val c = Collected(); var capped = false; var lastErr: String? = null
        // start the page-scan fallbacks for all normal links at once so slow sites don't queue up
        val pend = urls.map { if (SPOTIFY.containsMatchIn(it) || extOf(it).isNotEmpty()) null else startFallback(it) }
        for ((i, u) in urls.withIndex()) {
            j.stage = "Reading ${i + 1}/${urls.size}"; j.progress = 20 + 70 * i / urls.size
            val m = SPOTIFY.find(u)
            try {
                if (m != null) {
                    val kind = m.groupValues[1]
                    j.addLog("Spotify $kind detected: reading track list…")
                    val (name, tracks) = spotifyTracks(kind, m.groupValues[2]) { j.addLog(it, "warn") }
                    if (kind != "track" && tracks.size >= 100 && spCapped) capped = true
                    for (t in tracks) {
                        c.add("ytsearch1:${t.q} audio", JSONObject().put("title", t.q).put("thumbnail", t.cover)
                            .put("duration", if (t.dur > 0) t.dur else JSONObject.NULL).toString())
                    }
                    j.addLog("Found ${tracks.size} track(s) in \"$name\".", "ok")
                } else if (extOf(u).isNotEmpty()) {
                    val k = kindOfExt(extOf(u))
                    addMedia(c, listOf(Media(u, k, nameOf(u, k), if (k == "image") u else "", true)))
                    j.addLog("Direct file link.", "ok")
                } else {
                    try {
                        val raw1 = dump(u, "--no-playlist", cookie); cachePut(u, raw1)
                        c.add(u, raw1); j.addLog("Read ${i + 1}/${urls.size}", "ok")
                    } catch (e: Exception) {
                        val items = pend[i]?.await() ?: emptyList()
                        if (items.isEmpty()) throw e
                        addMedia(c, items); j.addLog("Found ${items.size} file(s) by page scan: ${u.take(50)}", "ok")
                    }
                }
            } catch (e: Exception) { lastErr = clean(e); j.addLog("Could not read ${u.take(60)}: $lastErr", "warn") }
        }
        if (capped) j.addLog("Only the first ~100 tracks of a Spotify playlist can be read without a login (Spotify limit).", "warn")
        finishMulti(j, c, lastErr)
    }

    private fun finishMulti(j: Job, c: Collected, lastErr: String?) {
        if (c.urls.isEmpty()) {
            j.fail(lastErr ?: "Nothing downloadable was found. For private or login-only posts, upload cookies.txt (◍) and try again.")
            return
        }
        j.mode = "multiple"; j.urls = JSONArray(c.urls)
        for (r in c.raws) j.raw.put(r)
        j.stage = "Ready"; j.progress = 100; j.status = "probe_done"
    }

    // ------------------------------------------------ universal fallbacks (no yt-dlp)
    // Used when yt-dlp cannot read a link: direct file links, X/Twitter photos (fxtwitter API),
    // and a generic page scan (og:video/og:image/<video>/<source>/direct media URLs).
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    private val VIDEO_EXTS = setOf("mp4", "m4v", "webm", "mov", "mkv")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "ogg", "oga", "opus", "wav", "flac")
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic")
    private val MEDIA_URL = Regex("https?://[^\\s\"'<>\\\\)]+?\\.(?:mp4|m4v|webm|mov|mp3|m4a|ogg|opus|wav|flac|jpe?g|png|webp|gif|avif)(?:\\?[^\\s\"'<>\\\\)]*)?", RegexOption.IGNORE_CASE)
    private val JUNK_IMG = Regex("(?i)icon|logo|sprite|avatar|emoji|pixel|blank|spacer|favicon|badge|1x1")
    private val X_STATUS = Regex("(?:twitter|x|fxtwitter|vxtwitter)\\.com/([^/?#]+)/status/(\\d+)")
    private const val BOT_UA = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"   // link-preview crawler: public pages show their og: tags to it
    private val KEY_VIDEO = Regex("\"(?:video_url|videoUrl|playable_url_quality_hd|playable_url|browser_native_hd_url|browser_native_sd_url|hd_src|sd_src|contentUrl)\"\\s*:\\s*\"(https?://[^\"]+)\"")
    private val KEY_IMAGE = Regex("\"(?:display_url|image_url)\"\\s*:\\s*\"(https?://[^\"]+)\"")
    private val IG_POST = Regex("instagram\\.com/(?:[^/]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)")
    private val YT_HOST = Regex("(?i)youtube\\.com|youtu\\.be")

    private class Media(val url: String, val kind: String, val title: String, val thumb: String, val direct: Boolean)
    private class Collected {
        val urls = ArrayList<String>(); val raws = ArrayList<String>(); private val seen = HashSet<String>()
        fun add(u: String, raw: String) { if (seen.add(u)) { urls.add(u); raws.add(raw) } }
    }
    private class Pending {
        @Volatile var items: List<Media>? = null
        var t: Thread? = null
        fun await(ms: Long = 20000): List<Media> { t?.join(ms); return items ?: emptyList() }
    }

    private fun extOf(u: String): String = try {
        val e = URL(u).path.lowercase().substringAfterLast('.', "")
        if (e in VIDEO_EXTS || e in AUDIO_EXTS || e in IMAGE_EXTS) e else ""
    } catch (_: Exception) { "" }

    private fun kindOfExt(e: String) = if (e in VIDEO_EXTS) "video" else if (e in AUDIO_EXTS) "audio" else "image"

    private fun nameOf(u: String, kind: String): String {
        val seg = try { URL(u).path.substringAfterLast('/') } catch (_: Exception) { "" }
        val dec = try { java.net.URLDecoder.decode(seg, "UTF-8") } catch (_: Exception) { seg }
        return dec.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]+"), "_").trim(' ', '.').take(120).ifEmpty { kind }
    }

    private fun openUrl(u: String, ua: String = UA): HttpURLConnection {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 20000; c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", ua)
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        c.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/json,image/*,video/*,audio/*,*/*;q=0.8")
        return c
    }

    private fun readLimited(ins: java.io.InputStream, max: Int): String {
        val bo = java.io.ByteArrayOutputStream(); val buf = ByteArray(16384); var tot = 0
        while (tot < max) {
            val n = ins.read(buf, 0, minOf(buf.size, max - tot)); if (n < 0) break
            bo.write(buf, 0, n); tot += n
        }
        return bo.toString("UTF-8")
    }

    private fun addMedia(c: Collected, items: List<Media>) {
        for (m in items) {
            val o = JSONObject().put("title", m.title).put("_kind", m.kind)
            if (m.thumb.isNotEmpty()) o.put("thumbnail", m.thumb)
            if (m.direct) { o.put("webpage_url", "direct:" + m.url); c.add("direct:" + m.url, o.toString()) }
            else c.add(m.url, o.toString())
        }
    }

    private fun startFallback(u: String): Pending {
        val p = Pending()
        if (YT_HOST.containsMatchIn(u) || TERABOX.containsMatchIn(u)) { p.items = emptyList(); return p }   // YouTube: yt-dlp is right; Terabox pages are JS-only, a scan would return junk   // yt-dlp is the right tool for YouTube
        p.t = thread { p.items = try { fallbackItems(u) } catch (_: Throwable) { emptyList() } }
        return p
    }

    private fun fallbackItems(u: String): List<Media> {
        try { xTweet(u)?.takeIf { it.isNotEmpty() }?.let { return it } } catch (_: Exception) {}
        try { xTweetVx(u)?.takeIf { it.isNotEmpty() }?.let { return it } } catch (_: Exception) {}
        try { igEmbed(u)?.let { validate(it) }?.takeIf { it.isNotEmpty() }?.let { return it } } catch (_: Exception) {}
        try { validate(scrape(u, UA)).takeIf { it.isNotEmpty() }?.let { return it } } catch (_: Exception) {}
        return try { validate(scrape(u, BOT_UA)) } catch (_: Exception) { emptyList() }
    }

    /** Undo JSON/HTML escaping (also double-escaped JSON inside scripts) so media URLs can be matched. */
    private fun unesc(s: String): String {
        var t = s
        repeat(4) { t = t.replace("\\\"", "\"").replace("\\/", "/").replace("\\u0026", "&").replace("\\u003d", "=").replace("\\\\", "\\") }
        return t.replace("&amp;", "&")
    }

    /** Public Instagram posts/reels through the post's /embed/ page (works without login for public posts). */
    private fun igEmbed(u: String): List<Media>? {
        val code = IG_POST.find(u)?.groupValues?.get(1) ?: return null
        val c = openUrl("https://www.instagram.com/p/$code/embed/captioned/")
        try {
            val html = unesc(c.inputStream.use { readLimited(it, 3_000_000) })
            val vids = LinkedHashSet<String>(); val imgs = LinkedHashSet<String>()
            for (x in KEY_VIDEO.findAll(html)) vids.add(x.groupValues[1])
            for (x in KEY_IMAGE.findAll(html)) imgs.add(x.groupValues[1])
            for (tag in Regex("<img\\s[^>]*EmbeddedMediaImage[^>]*>", RegexOption.IGNORE_CASE).findAll(html))
                Regex("src\\s*=\\s*[\"']([^\"']+)[\"']").find(tag.value)?.groupValues?.get(1)?.let { imgs.add(it) }
            val title = "Instagram $code"; val thumb = imgs.firstOrNull() ?: ""
            val out = ArrayList<Media>()
            val vl = dedupe(vids.toList()).let { if (SINGLE_VIDEO.containsMatchIn(u)) it.take(1) else it.take(10) }
            if (vl.isNotEmpty()) vl.forEachIndexed { i, v -> out.add(Media(v, "video", if (vl.size > 1) "$title (${i + 1})" else title, thumb, true)) }
            else dedupe(imgs.toList()).take(20).forEachIndexed { i, v -> out.add(Media(v, "image", if (imgs.size > 1) "$title (${i + 1})" else title, v, true)) }
            return out
        } finally { c.disconnect() }
    }

    /** Second X/Twitter source (vxtwitter API) in case fxtwitter is down. */
    private fun xTweetVx(u: String): List<Media>? {
        val m = X_STATUS.find(u) ?: return null
        val c = openUrl("https://api.vxtwitter.com/${m.groupValues[1]}/status/${m.groupValues[2]}")
        try {
            val js = JSONObject(c.inputStream.use { readLimited(it, 2_000_000) })
            val arr = js.optJSONArray("media_extended") ?: return emptyList()
            val title = str(js, "text").replace('\n', ' ').take(80).ifEmpty { "tweet " + m.groupValues[2] }
            val out = ArrayList<Media>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = str(o, "url"); if (url.isEmpty()) continue
                val img = str(o, "type") == "image"
                val full = if (img && url.contains("pbs.twimg.com") && !url.contains("?")) "$url?name=orig" else url
                out.add(Media(full, if (img) "image" else "video", "$title (${i + 1})", if (img) url else str(o, "thumbnail_url"), true))
            }
            return out
        } finally { c.disconnect() }
    }

    /** X/Twitter photos and videos through the public fxtwitter API (yt-dlp only handles tweet videos). */
    private fun xTweet(u: String): List<Media>? {
        val m = X_STATUS.find(u) ?: return null
        val c = openUrl("https://api.fxtwitter.com/${m.groupValues[1]}/status/${m.groupValues[2]}")
        try {
            val tw = JSONObject(c.inputStream.use { readLimited(it, 2_000_000) }).optJSONObject("tweet") ?: return null
            val media = tw.optJSONObject("media") ?: return emptyList()
            val all = ArrayList<JSONObject>()
            val arr = media.optJSONArray("all")
            if (arr != null) {
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { all.add(it) }
            } else {
                for (k in listOf("photos", "videos")) {
                    val a2 = media.optJSONArray(k) ?: continue
                    for (i in 0 until a2.length()) a2.optJSONObject(i)?.let { all.add(it) }
                }
            }
            val title = str(tw, "text").replace('\n', ' ').take(80).ifEmpty { "tweet " + m.groupValues[2] }
            val out = ArrayList<Media>()
            for ((i, o) in all.withIndex()) {
                val url = str(o, "url"); if (url.isEmpty()) continue
                val img = str(o, "type") == "photo"
                val full = if (img && url.contains("pbs.twimg.com") && !url.contains("?")) "$url?name=orig" else url
                out.add(Media(full, if (img) "image" else "video", "$title (${i + 1})", if (img) url else str(o, "thumbnail_url"), true))
            }
            return out
        } finally { c.disconnect() }
    }

    private fun scrape(u: String, ua: String): List<Media> {
        val c = openUrl(u, ua)
        try {
            val ct = (c.contentType ?: "").substringBefore(';').trim().lowercase()
            val k = ct.substringBefore('/')
            if (k == "image" || k == "video" || k == "audio") return listOf(Media(u, k, nameOf(u, k), if (k == "image") u else "", true))
            val html = unesc(c.inputStream.use { readLimited(it, 3_000_000) })
            val base = URL(u)
            fun abs(r: String): String? = try { URL(base, r.trim()).toString().takeIf { it.startsWith("http") } } catch (_: Exception) { null }
            var title = ""
            val vids = LinkedHashSet<String>(); val pages = LinkedHashSet<String>(); val auds = LinkedHashSet<String>(); val imgs = LinkedHashSet<String>()
            for (tag in Regex("<meta\\s[^>]*>", RegexOption.IGNORE_CASE).findAll(html)) {
                val t = tag.value
                val key = Regex("(?:property|name)\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(t)?.groupValues?.get(1)?.lowercase() ?: continue
                val v = Regex("content\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE).find(t)?.groupValues?.get(1) ?: continue
                when (key) {
                    "og:video", "og:video:url", "og:video:secure_url", "twitter:player:stream" ->
                        abs(v)?.let { if (extOf(it) in VIDEO_EXTS) vids.add(it) else pages.add(it) }
                    "og:audio", "og:audio:url", "og:audio:secure_url" -> abs(v)?.let { auds.add(it) }
                    "og:image", "og:image:url", "og:image:secure_url", "twitter:image", "twitter:image:src" -> abs(v)?.let { imgs.add(it) }
                    "og:title", "twitter:title" -> if (title.isEmpty()) title = v
                }
            }
            // primary video sources first: structured keys (HD first) and <video>/<source> tags
            val hd = Regex("\"(?:playable_url_quality_hd|browser_native_hd_url|hd_src)\"\\s*:\\s*\"(https?://[^\"]+)\"").findAll(html).map { it.groupValues[1] }.toList()
            for (m in KEY_VIDEO.findAll(html)) vids.add(m.groupValues[1])
            for (m in Regex("<(?:video|source)\\s[^>]*?src\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).findAll(html))
                abs(m.groupValues[1])?.let { if (extOf(it) in VIDEO_EXTS) vids.add(it) }
            if (hd.isNotEmpty()) { val o = LinkedHashSet<String>(hd); o.addAll(vids); vids.clear(); vids.addAll(o) }
            // blind URL scan only when nothing structured was found
            val extraImgs = LinkedHashSet<String>()
            if (vids.isEmpty() && pages.isEmpty()) for (m in MEDIA_URL.findAll(html)) {
                val x = m.value; val e = extOf(x)
                when {
                    e in VIDEO_EXTS -> if (vids.size < 3) vids.add(x)
                    e in AUDIO_EXTS -> if (auds.size < 5) auds.add(x)
                    e in IMAGE_EXTS && !JUNK_IMG.containsMatchIn(x) -> extraImgs.add(x)
                }
            }
            if (imgs.isEmpty() && vids.isEmpty() && pages.isEmpty() && auds.isEmpty()) imgs.addAll(extraImgs.take(12))
            if (title.isEmpty()) title = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(html)?.groupValues?.get(1)?.trim()?.replace(Regex("\\s+"), " ")?.take(100) ?: ""
            val thumb = imgs.firstOrNull() ?: ""
            val single = SINGLE_VIDEO.containsMatchIn(u)
            val vl = dedupe(vids.toList()).let { if (single) it.take(1) else it.take(10) }
            val hasVideo = vl.isNotEmpty() || pages.isNotEmpty()
            val il = if (hasVideo) emptyList() else dedupe(imgs.toList()).take(20)    // images are only thumbnails when a video exists
            val al = if (hasVideo) emptyList() else dedupe(auds.toList()).take(10)
            val count = vl.size + pages.size.coerceAtMost(3) + al.size + il.size
            fun nm(url: String, kind: String, i: Int) = (title.ifEmpty { nameOf(url, kind) }) + if (count > 1) " (${i + 1})" else ""
            val out = ArrayList<Media>(); var n = 0
            for (x in vl) out.add(Media(x, "video", nm(x, "video", n++), thumb, true))
            for (x in pages.take(3)) out.add(Media(x, "video", nm(x, "video", n++), thumb, false))
            for (x in al) out.add(Media(x, "audio", nm(x, "audio", n++), thumb, true))
            for (x in il) out.add(Media(x, "image", nm(x, "image", n++), x, true))
            return out
        } finally { c.disconnect() }
    }

    private fun dedupe(l: List<String>): List<String> { val seen = HashSet<String>(); return l.filter { seen.add(it.substringBefore('?')) } }

    /** Keeps only candidates that really answer as a media file of the right type and a sane size (drops icons, GIF junk, dead links). */
    private fun validate(items: List<Media>): List<Media> {
        if (items.isEmpty()) return items
        val ok = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        val ts = items.filter { it.direct }.map { m ->
            thread {
                try {
                    val c = openUrl(m.url); c.setRequestProperty("Range", "bytes=0-0"); c.connectTimeout = 8000; c.readTimeout = 8000
                    try {
                        val code = c.responseCode
                        val ct = (c.contentType ?: "").substringBefore(';').trim().lowercase()
                        val size = if (code == 206) c.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L else c.contentLengthLong
                        val bin = ct.endsWith("octet-stream")
                        val good = code in 200..299 && when (m.kind) {
                            "image" -> ct.startsWith("image/") && (size < 0 || size >= 20_000)
                            "audio" -> ct.startsWith("audio/") || bin
                            else -> (ct.startsWith("video/") || bin) && (size < 0 || size >= 30_000)
                        }
                        ok[m.url] = good
                    } finally { c.disconnect() }
                } catch (_: Exception) { ok[m.url] = false }
            }
        }
        ts.forEach { it.join(12000) }
        return items.filter { !it.direct || ok[it.url] == true }
    }

    /** Plain HTTP download (images, direct media files): up to 8 parallel connections when the server supports ranges,
     *  with pause/resume (connections stay idle while paused and reconnect from where they stopped). */
    private fun directDownload(j: Job, t: Task, url: String, work: File) {
        var code = 0; var ct = ""; var total = -1L
        val probe = openUrl(url); probe.setRequestProperty("Range", "bytes=0-0")
        try {
            code = probe.responseCode
            ct = (probe.contentType ?: "").substringBefore(';').trim().lowercase()
            total = if (code == 206) probe.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L else probe.contentLengthLong
        } finally { probe.disconnect() }
        if (code >= 400) throw Exception("Server answered HTTP $code for this file")
        var name = nameOf(url, ct.substringBefore('/').ifEmpty { "file" })
        if (extOf("http://x/$name").isEmpty()) {
            val ext = when (ct) {
                "image/jpeg" -> "jpg"; "image/png" -> "png"; "image/webp" -> "webp"; "image/gif" -> "gif"; "image/avif" -> "avif"
                "video/mp4" -> "mp4"; "video/webm" -> "webm"; "audio/mpeg" -> "mp3"; "audio/mp4" -> "m4a"
                "audio/ogg" -> "ogg"; "audio/wav", "audio/x-wav" -> "wav"; "audio/flac" -> "flac"
                else -> ct.substringAfter('/', "bin").ifEmpty { "bin" }
            }
            name += ".$ext"
        }
        var f = File(work, name); var n = 1
        while (f.exists()) f = File(work, name.substringBeforeLast('.') + " (${n++})." + name.substringAfterLast('.'))
        j.currentFile = f.name
        if (total > 0) t.size = total
        val t0 = System.currentTimeMillis()
        if (code == 206 && total > 2_000_000) {
            val parts = 8
            val seg = total / parts
            val doneArr = java.util.concurrent.atomic.AtomicLongArray(parts)
            val err = AtomicReference<Throwable?>(null)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(parts)
            java.io.RandomAccessFile(f, "rw").use { raf ->
                raf.setLength(total)
                val ch = raf.channel
                val futures = (0 until parts).map { p ->
                    val start = p * seg; val end = if (p == parts - 1) total - 1 else start + seg - 1
                    pool.submit(Runnable {
                        try {
                            var pos = start; var tries = 0
                            while (pos <= end && err.get() == null && !j.cancel) {
                                while (j.paused && !j.cancel) Thread.sleep(250)
                                try {
                                    val cc = openUrl(url); cc.setRequestProperty("Range", "bytes=$pos-$end")
                                    try {
                                        if (cc.responseCode != 206) throw Exception("Server ignored the range request (${cc.responseCode})")
                                        cc.inputStream.use { ins ->
                                            val buf = ByteArray(64 * 1024)
                                            while (pos <= end && !j.cancel) {
                                                while (j.paused && !j.cancel) Thread.sleep(250)
                                                val r = ins.read(buf); if (r < 0) break
                                                val w = minOf(r.toLong(), end - pos + 1).toInt()
                                                ch.write(java.nio.ByteBuffer.wrap(buf, 0, w), pos)
                                                pos += w; doneArr.set(p, pos - start)
                                            }
                                        }
                                    } finally { cc.disconnect() }
                                    tries = 0
                                } catch (e: Exception) { if (++tries > 6) throw e; Thread.sleep(700L * tries) }
                            }
                        } catch (e: Throwable) { err.compareAndSet(null, e) }
                    })
                }
                try {
                    while (!futures.all { it.isDone }) {
                        if (j.cancel) { pool.shutdownNow(); throw Cancelled() }
                        var sum = 0L; for (i in 0 until parts) sum += doneArr.get(i)
                        t.bytes = sum
                        Thread.sleep(300)
                    }
                } finally { pool.shutdown() }
            }
            err.get()?.let { throw if (it is Exception) it else Exception(it.message) }
        } else {
            val c = openUrl(url)
            try {
                var done = 0L; var tick = 0L
                c.inputStream.use { ins ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (j.cancel) throw Cancelled()
                            while (j.paused && !j.cancel) Thread.sleep(250)
                            val r = ins.read(buf); if (r < 0) break
                            out.write(buf, 0, r); done += r
                            val now = System.currentTimeMillis()
                            if (now - tick > 400) { tick = now; t.bytes = done }
                        }
                    }
                }
            } finally { c.disconnect() }
        }
        t.bytes = maxOf(t.bytes, if (total > 0) total else t.bytes)
        j.addLog("Downloaded ${f.name}", "ok")
    }

    // --------------------------------------------------------------- download
    /** One file to fetch. Every task has its own folder inside the job's work folder, so files, bytes and rows map 1:1. */
    private class Task(val k: Int, val url: String, val title: String, var size: Long, val tmpl: String?, val fid: String,
                       val isList: Boolean, val dir: File) {
        @Volatile var state = "wait"        // wait | run | process | done | err
        @Volatile var bytes = 0L
        @Volatile var saved = 0L            // bytes already moved to Downloads (work files deleted): keeps the live % from dipping
        @Volatile var speed = 0.0
        @Volatile var linePct = 0.0         // 0..1 from yt-dlp's own progress line
        @Volatile var direct = false
        @Volatile var engine = "yt-dlp"
        @Volatile var err: String? = null
        @Volatile var lastB = 0L
        @Volatile var note = ""
        @Volatile var info: File? = null    // info fetched while probing: download straight from it (no second extraction)
        @Volatile var botTries = 0
    }

    private const val MAX_WORKERS = 3       // parallel yt-dlp processes per job (phones: each one is already multi-connection)

    private fun expandItems(spec: String, total: Int): List<Int> {
        val out = ArrayList<Int>()
        for (part in spec.split(',')) {
            val x = part.trim(); if (x.isEmpty()) continue
            val a = x.substringBefore('-').trim().toIntOrNull()
            val bs = if (x.contains('-')) x.substringAfter('-').trim() else ""
            val b = bs.toIntOrNull()
            if (a != null && b != null) { if (b >= a && b - a < 100000) for (i in a..b) out.add(i) }
            else if (a != null && bs.isEmpty()) out.add(a)
        }
        return if (out.isEmpty()) (1..total).toList() else out
    }

    private fun dirBytes(dir: File): Long = if (!dir.exists()) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** yt-dlp rewrites its cookie file on exit: parallel processes each get a private copy. */
    private fun copyCookie(src: String, tag: String): String? = try {
        val dst = File(File(ctx.filesDir, "cookies").apply { mkdirs() }, "tmp_$tag.txt")
        File(src).copyTo(dst, overwrite = true); dst.absolutePath
    } catch (_: Exception) { null }

    private fun jobPct(j: Job): Int {
        val v = if (j.overallPct >= 0) j.overallPct else (j.completed + j.currentPct / 100.0) / j.total.coerceAtLeast(1) * 100
        return v.toInt().coerceIn(0, 99)
    }

    /** One notification for all running downloads. */
    private fun notifyProgress() {
        val now = System.currentTimeMillis()
        if (now - lastNotif < 1000) return
        lastNotif = now
        val act = jobs.values.filter { it.kind == "download" && it.status == "running" }
        if (act.isEmpty()) return
        val pct = act.map { jobPct(it) }.average().toInt()
        KeepAliveService.update(ctx, if (act.size == 1) "Downloading… $pct%" else "${act.size} downloads · $pct%", pct)
    }

    fun startDownload(json: String): String {
        val d = JSONObject(json)
        val j = newJob("download")
        j.mode = d.optString("mode", "single")
        j.title = d.optString("title", "")
        KeepAliveService.start(ctx)
        thread {
            try { runDownload(j, d) }
            catch (e: Cancelled) { cancelled(j) }
            catch (e: YoutubeDL.CanceledException) { cancelled(j) }
            catch (e: Throwable) { if (j.cancel) cancelled(j) else { j.fail(clean(e)); File(workRoot(), j.id).deleteRecursively(); KeepAliveService.done(ctx, "Download failed") } }
            finally { KeepAliveService.stopIfIdle(ctx) }
        }
        return j.id
    }

    private fun cancelled(j: Job) {
        j.status = "cancelled"; j.stage = "Cancelled"; j.addLog("Cancelled. Partial files removed.", "warn")
        File(workRoot(), j.id).deleteRecursively()
    }

    private fun workRoot() = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "work")

    private fun speedOf(m: MatchResult): Double {
        val n = m.groupValues[1].toDoubleOrNull() ?: return 0.0
        val u = m.groupValues[2].uppercase()
        val mul = when { u.startsWith("K") -> 1024.0; u.startsWith("M") -> 1048576.0; u.startsWith("G") -> 1073741824.0; else -> 1.0 }
        return n * mul
    }

    private fun onLine(j: Job, t: Task, p: Float, raw: String) {
        val s = raw.trim()
        if (s.isEmpty()) return
        if (s.startsWith("[download]") && s.contains("%")) {
            t.linePct = (p / 100.0).coerceIn(0.0, 1.0); t.state = "run"
            if (t.isList) j.currentPct = p.toDouble()          // single-process playlist fallback: the job has no per-file rows
            return
        }
        when {
            s.startsWith("[Merger]") || s.startsWith("[VideoRemuxer]") || s.startsWith("[VideoConvertor]") || s.startsWith("[Fixup") -> { t.state = "process"; t.note = "Merging…" }
            s.startsWith("[ExtractAudio]") -> { t.state = "process"; t.note = "Converting audio…" }
            s.startsWith("[download] Destination:") -> { j.currentFile = File(s.substringAfter("Destination:").trim()).name; t.state = "run" }
        }
        if (t.isList) RX_ITEM.find(s)?.let { j.completed = (it.groupValues[1].toInt() - 1).coerceAtLeast(0); try { j.onItem?.invoke() } catch (_: Exception) {} }
        j.addLog(s.take(300), if (s.startsWith("ERROR")) "error" else if (s.startsWith("WARNING")) "warn" else "info")
    }

    private fun runDownload(j: Job, d: JSONObject) {
        j.status = "running"; j.stage = "Preparing download"
        if (!awaitReady(j)) return
        val media = d.optString("media_type", "video")
        val res = d.optInt("resolution", 0)
        val arr = d.getJSONArray("urls")
        val urls = (0 until arr.length()).map { arr.getString(it) }
        j.total = d.optInt("total_items", urls.size).coerceAtLeast(1)
        val cookie = cookiePath(d.optString("cookies_file", ""))
        val work = File(workRoot(), j.id).apply { mkdirs() }
        val fl = d.optJSONArray("formats")
        val titles = d.optJSONArray("titles")
        val sizes = d.optJSONArray("sizes")
        val expected = d.optLong("expected_bytes", 0L)
        val playlist = j.mode == "playlist"

        // ---- what to download: one task per file (playlist items come from the list read while probing: no second fetch)
        val tasks = ArrayList<Task>()
        fun tdir(k: Int) = File(work, "t" + k.toString().padStart(3, '0')).apply { mkdirs() }
        fun title(i: Int, fallback: String) = (titles?.optString(i, "") ?: "").ifEmpty { fallback }
        fun size(i: Int) = sizes?.optLong(i, 0L) ?: 0L
        if (playlist) {
            val ents = plGet(urls[0]) ?: run {
                j.addLog("Reading the playlist again…")
                try { plParse(dump(urls[0], "--flat-playlist", cookie)).also { l -> if (l.isNotEmpty()) synchronized(plCache) { plCache[urls[0]] = System.currentTimeMillis() to l } } }
                catch (e: Exception) { j.addLog("Playlist list unavailable (${clean(e).take(80)}); using the single-process path.", "warn"); emptyList() }
            }
            if (ents.isNotEmpty()) {
                j.addLog("Playlist list reused (${ents.size} items): no second fetch.", "ok")
                val idx = expandItems(d.optString("playlist_items", ""), ents.size)
                val wd = ents.size.toString().length
                val seen = HashSet<String>()
                for ((pos, i) in idx.withIndex()) {
                    if (i !in 1..ents.size) continue
                    val e = ents[i - 1]
                    if (e.url.isEmpty() || !seen.add(e.url)) continue
                    val k = tasks.size
                    tasks.add(Task(k, e.url, title(pos, e.title.ifEmpty { e.url.take(60) }), size(pos), "${i.toString().padStart(wd, '0')} - %(title).120B.%(ext)s", "", false, tdir(k)))
                }
            }
            if (tasks.isEmpty()) tasks.add(Task(0, urls[0], j.title.ifEmpty { "playlist" }, expected, null, "", true, work))
        } else {
            for ((i, u) in urls.withIndex())
                tasks.add(Task(i, u, title(i, u.removePrefix("direct:").substringAfterLast('/').ifEmpty { u }.take(70)), size(i), null, fl?.optString(i, "") ?: "", false, tdir(i))
                    .also { it.info = infoFileFor(j.id, i, u) })
            if (tasks.any { it.info != null }) j.addLog("Using the links from the fetch step: no second extraction.", "ok")
        }
        val listMode = tasks.size == 1 && tasks[0].isList
        val nW = if (tasks.size > 1) minOf(MAX_WORKERS, tasks.size) else 1
        j.workers = nW; j.total = if (listMode) j.total else tasks.size
        if (nW > 1) j.addLog("Downloading with $nW parallel workers…")

        val phase = java.util.concurrent.atomic.AtomicBoolean(true)            // false once the downloads are over (the monitor then stops touching stage/speed)
        // live progress from the bytes on disk: works even when yt-dlp/aria2c print no percentage lines
        val monitor = thread(name = "mon-${j.id}") {
            var lastT = System.currentTimeMillis(); var best = 0.0
            while (j.status != "done" && j.status != "error" && j.status != "cancelled") {
                try { Thread.sleep(500) } catch (_: InterruptedException) { return@thread }
                val now = System.currentTimeMillis(); val dt = (now - lastT).coerceAtLeast(1); lastT = now
                var total = 0L; var spd = 0.0; var doneN = 0; var runFrac = 0.0
                var nRun = 0; var nWait = 0; var nProc = 0; var proc = ""
                for (t in tasks) {
                    val st = t.state
                    val b = if (t.direct) t.bytes else if (st == "wait") 0L else dirBytes(t.dir) + t.saved
                    if (!t.direct) t.bytes = b
                    val inst = if (j.paused || st != "run") 0.0 else ((b - t.lastB) * 1000.0 / dt).coerceAtLeast(0.0)
                    t.speed = if (t.speed <= 0.0) inst else t.speed * 0.6 + inst * 0.4
                    if (inst == 0.0 && st != "run") t.speed = 0.0
                    t.lastB = b
                    total += b; spd += t.speed
                    when (st) {
                        "done", "err" -> { doneN += if (st == "done") 1 else 0; runFrac += 0.0 }
                        "wait" -> nWait++
                        "process" -> { nProc++; proc = t.note; runFrac += 1.0 }
                        else -> { nRun++; runFrac += if (t.size > 0) minOf(1.0, b.toDouble() / t.size) else t.linePct }
                    }
                }
                j.bytes = total
                if (phase.get() && !j.paused && !listMode) {
                    j.live = nRun
                    j.stage = if (nRun > 0 || nWait > 0) "Downloading" else if (nProc > 0) (if (proc.startsWith("Conv")) "Running FFmpegExtractAudio" else "Running Merger") else j.stage
                    j.speed = spd
                    j.eta = if (spd > 1 && expected > total) ((expected - total) / spd).toLong() else 0L
                    j.completed = doneN; j.currentPct = runFrac * 100.0
                    if (expected > 0) { best = maxOf(best, minOf(99.0, total * 100.0 / expected)); j.overallPct = best }
                } else if (phase.get() && !j.paused && listMode) {
                    j.stage = "Downloading"; j.speed = spd
                    j.eta = if (spd > 1 && expected > total) ((expected - total) / spd).toLong() else 0L
                    if (expected > 0) { best = maxOf(best, minOf(99.0, total * 100.0 / expected)); j.overallPct = best }
                }
                // rows for the dock: what is happening now, not 200 lines for a big playlist
                val rows = tasks.map { t ->
                    val fr = when (t.state) { "done" -> 1.0; "run" -> if (t.size > 0) minOf(1.0, t.bytes.toDouble() / t.size) else t.linePct; "process" -> 1.0; else -> 0.0 }
                    JSONObject().put("key", "t${t.k}").put("name", t.title).put("state", t.state).put("engine", t.engine)
                        .put("size", t.size).put("bytes", t.bytes).put("speed", t.speed).put("live", if (t.state == "run") 1 else 0)
                        .put("frac", fr).put("note", t.note).put("err", t.err ?: "")
                }
                val keep = rows.filter { it.optString("state") == "run" || it.optString("state") == "process" } +
                    rows.filter { it.optString("state") == "wait" }.take(4) +
                    rows.filter { it.optString("state") == "done" || it.optString("state") == "err" }.takeLast(6)
                j.items = JSONArray(rows.filter { it in keep })
                notifyProgress()
            }
        }

        val h = if (res > 0) "[height<=$res]" else ""
        val af = d.optString("audio_format", "mp3").lowercase().let { if (it == "ogg") "vorbis" else it }
            .takeIf { it in setOf("mp3", "m4a", "opus", "vorbis", "wav", "flac", "aac", "best") } ?: "mp3"
        val aq = d.optString("audio_quality", "0").takeIf { it.matches(Regex("\\d{1,3}")) } ?: "0"
        val vf = d.optString("video_format", "mp4").lowercase().takeIf { it in setOf("mp4", "mkv", "webm", "best") } ?: "mp4"
        val fmt = if (media == "audio") "bestaudio/best" else when (vf) {
            "webm" -> "bv*[ext=webm]$h+ba[ext=webm]/bv*$h+ba/b$h/b"
            "mkv", "best" -> "bv*$h+ba/b$h/b"
            else -> "bv*[ext=mp4]$h+ba[ext=m4a]/bv*$h+ba/b$h/b"
        }
        j.addLog("Mode: ${j.mode} · $media · format: $fmt")

        val ariaOn = java.util.concurrent.atomic.AtomicBoolean(ariaReady)
        // cover art + tags for mp3/m4a (what YTDLnis/Seal do); switched off by itself if embedding fails
        val embedOn = java.util.concurrent.atomic.AtomicBoolean(media == "audio" && (af == "mp3" || af == "m4a"))
        fun req(t: Task, extra: List<String>, aria: Boolean, ck: String?): YoutubeDLRequest {
            val u = t.url
            val inf = t.info
            val r = if (inf != null) YoutubeDLRequest(emptyList<String>()).also { it.addOption("--load-info-json", inf.absolutePath) } else YoutubeDLRequest(u)
            r.addOption("-f", if (t.fid.isNotEmpty()) "${t.fid}/$fmt" else fmt)
            val tpl = t.tmpl ?: if (u.startsWith("ytsearch")) {   // name Spotify tracks "Artist - Title"
                val nm = u.substringAfter(":").removeSuffix(" audio").replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]+"), "_")
                    .trim(' ', '.').take(150).ifEmpty { "track" }.replace("%", "%%")
                "$nm.%(ext)s"
            } else "%(title).120B.%(ext)s"
            r.addOption("-o", t.dir.absolutePath + "/" + tpl)
            if (media == "audio" && embedOn.get()) { r.addOption("--embed-metadata"); r.addOption("--embed-thumbnail"); r.addOption("--convert-thumbnails", "jpg") }
            if (media == "audio") { r.addOption("-x"); r.addOption("--audio-format", af); r.addOption("--audio-quality", if (aq == "0") "0" else minOf(aq.toInt(), if (af == "mp3") 320 else 512).toString() + "K") }
            else r.addOption("--merge-output-format", if (vf == "best") "mkv" else vf)
            if (t.isList) {
                val items = d.optString("playlist_items", "").trim()
                if (items.isNotEmpty()) r.addOption("--playlist-items", items)
            } else r.addOption("--no-playlist")
            r.addOption("--newline"); r.addOption("--no-mtime")
            r.addOption("-N", "8")      // parallel fragments (HLS/DASH)
            if (aria) {                 // multi-connection downloads for normal files
                val c = if (nW > 1) 8 else 16
                r.addOption("--downloader", "libaria2c.so")
                ariaArgs(c)?.let { r.addCommands(listOf("--downloader-args", it)) }   // commands come after the library's options, so ours win
            }
            if (ck != null) r.addOption("--cookies", ck)
            r.addCommands(commonArgs()); if (inf == null) r.addCommands(jsArgs())
            if (extra.isNotEmpty()) r.addCommands(extra)
            return r
        }

        fun runYt(t: Task, pid: String, ck: String?) {
            val g0 = j.pauseGen
            fun interrupted() = j.cancel || j.paused || j.pauseGen != g0
            val cb: (Float, Long, String) -> Unit = { p, _, line -> onLine(j, t, p, line) }
            j.procIds.add(pid)
            fun attempt(extra: List<String>) {
                try { YoutubeDL.getInstance().execute(req(t, extra, ariaOn.get(), ck), pid, cb) }
                catch (e: Exception) {
                    if (interrupted()) throw e
                    if (ariaOn.get() && !FALLBACK.containsMatchIn(e.message ?: "")) {
                        ariaOn.set(false); j.addLog("Fast downloader failed; retrying with the standard one…", "warn")
                        t.engine = "standard"
                        YoutubeDL.getInstance().execute(req(t, extra, false, ck), pid, cb)
                    } else throw e
                }
            }
            try { attempt(emptyList()) }
            catch (e: YoutubeDL.CanceledException) { throw e }
            catch (e: Exception) {
                if (interrupted()) throw e
                val m = e.message ?: ""
                if (embedOn.get() && Regex("(?i)postprocessing.*(thumbnail|embed|metadata)|mutagen|atomicparsley|embed-thumbnail").containsMatchIn(m)) {
                    embedOn.set(false); j.addLog("Cover art could not be embedded; retrying without it…", "warn")
                    return runYt(t, pid, ck)
                }
                if (t.info != null) {      // the saved links may have expired: extract again from the page
                    j.addLog("Saved stream links did not work; extracting again…", "warn")
                    t.info = null
                    return runYt(t, pid, ck)
                }
                if (FALLBACK.containsMatchIn(m)) {
                    j.addLog("Retrying with alternate YouTube clients…", "warn")
                    attempt(fallbackArgs(cookie))
                } else throw e
            }
        }

        // ---- fast save (the app's version of fastdl: big chunks, several files at once, start saving while the rest still downloads)
        val saved = java.util.Collections.synchronizedList(mutableListOf<SavedFile>())
        val queued = ConcurrentHashMap.newKeySet<String>()
        val futures = java.util.Collections.synchronizedList(mutableListOf<java.util.concurrent.Future<*>>())
        fun saveFile(f: File, meter: CopyMeter?) {
            val size = f.length()
            val uri = publish(f) { n -> if (j.cancel) throw Cancelled(); meter?.add(n, f.name) }
            val owner = tasks.firstOrNull { f.path.startsWith(it.dir.path + File.separator) }
            if (f.delete()) { if (owner != null) owner.saved += size }
            val mb = Math.round(size / 1048576.0 * 10) / 10.0
            addSaved(f.name, uri, mb)
            saved.add(SavedFile(f.name, uri, mb))
        }
        // strict = while yt-dlp is still running (only files that are surely finished); otherwise everything that is not a partial download
        fun flush(strict: Boolean, meter: CopyMeter?, root: File = work) {
            val now = System.currentTimeMillis()
            for (f in root.walkTopDown().filter { it.isFile }.sortedBy { it.name }) {
                val n = f.name
                if (n.endsWith(".part") || n.endsWith(".ytdl") || n.endsWith(".aria2")) continue
                if (strict && (n.endsWith(".tmp") || n.contains(".temp.") || INTERMEDIATE.containsMatchIn(n) || now - f.lastModified() < 4000)) continue
                if (!queued.add(f.path)) continue
                futures.add(SAVE_POOL.submit(Runnable {
                    try { saveFile(f, meter) }
                    catch (e: Cancelled) { }
                    catch (e: Exception) { queued.remove(f.path); j.addLog("Could not save ${f.name} yet (${e.message}); will retry.", "warn") }
                }))
            }
        }
        if (listMode) j.onItem = { flush(true, null) }   // item N is finished the moment item N+1 starts

        // ---- workers: each takes the next file from the queue
        val queue = java.util.concurrent.ConcurrentLinkedQueue(tasks)
        val firstErr = AtomicReference<String?>(null)
        val fatal = AtomicReference<Throwable?>(null)
        fun runTask(t: Task, w: Int) {
            val pid = "${j.id}-$w"
            val ck = cookie?.let { copyCookie(it, pid) }
            val isDirect = t.url.startsWith("direct:")
            try {
                while (true) {
                    if (j.cancel) throw Cancelled()
                    if (j.paused) { waitResume(j); continue }               // never start new work while paused
                    if (!isDirect) while (!GATE.tryAcquire(300, java.util.concurrent.TimeUnit.MILLISECONDS)) { if (j.cancel) throw Cancelled() }
                    val g = j.pauseGen
                    var again = false
                    try {
                        // spacing between YouTube extractions + cool-down after a bot check: bursts are what trigger it
                        if (!isDirect) synchronized(startLock) {
                            val yt = t.info == null && YT_HOST.containsMatchIn(t.url)
                            var left = maxOf(botUntil - System.currentTimeMillis(), if (yt) lastYtStart + 1200 - System.currentTimeMillis() else 0L)
                            while (left > 0 && !j.cancel) { Thread.sleep(minOf(left, 250L)); left -= 250 }
                            if (yt) lastYtStart = System.currentTimeMillis()
                        }
                        if (j.cancel) throw Cancelled()
                        t.state = "run"
                        if (isDirect) { t.direct = true; t.engine = "direct ×8"; directDownload(j, t, t.url.removePrefix("direct:"), t.dir) }
                        else { if (t.engine == "yt-dlp" && ariaOn.get()) t.engine = "aria2c ×" + (if (nW > 1) 8 else 16); runYt(t, pid, ck) }
                    } catch (e: Exception) {
                        if (j.cancel) throw Cancelled()
                        if (j.paused || j.pauseGen != g) again = true
                        else if (BOT.containsMatchIn(e.message ?: "") && t.botTries < 2) {
                            t.botTries++; botUntil = System.currentTimeMillis() + 8000L * t.botTries; again = true
                            j.addLog("YouTube asked for a sign-in check. Waiting a few seconds, then trying again (${t.botTries}/2)…", "warn")
                        } else throw e
                    } finally { if (!isDirect) GATE.release() }
                    if (!again) break
                    if (j.paused) waitResume(j)
                }
                t.state = "done"; t.linePct = 1.0; t.note = ""
                flush(false, null, t.dir)       // this file is finished: save it while the others download
            } catch (e: Cancelled) { throw e }
            catch (e: Exception) {
                t.state = "err"; t.err = clean(e); firstErr.compareAndSet(null, t.err)
                j.addLog("Failed: ${t.title.take(60)} — ${t.err}", "error")
            } finally { ck?.let { File(it).delete() }; t.info?.delete() }
        }
        val workers = (0 until nW).map { w ->
            thread(name = "dl-${j.id}-$w") {
                try { while (!j.cancel) { val t = queue.poll() ?: break; runTask(t, w) } }
                catch (e: Cancelled) { }
                catch (e: Throwable) { fatal.compareAndSet(null, e); queue.clear() }
            }
        }
        try { workers.forEach { it.join() } }
        finally { phase.set(false) }
        fatal.get()?.let { throw it }
        j.onItem = null
        if (j.cancel) throw Cancelled()

        j.stage = "Saving to Downloads"; j.currentPct = 100.0; j.speed = 0.0; j.live = 0
        val rest = { work.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".aria2") }.sortedBy { it.name }.toList() }
        val meter = CopyMeter(j, rest().filter { it.path !in queued }.sumOf { it.length() })
        flush(false, meter)
        for (fu in futures.toList()) { try { fu.get() } catch (_: Exception) {} }
        if (j.cancel) throw Cancelled()
        for (f in rest()) saveFile(f, meter)          // whatever a background save could not finish: foreground retry (errors surface as before)
        if (saved.isEmpty()) { j.fail(firstErr.get() ?: "No file was produced — open the log (≡) for details."); work.deleteRecursively(); return }
        val failed = tasks.count { it.state == "err" }
        if (failed > 0) j.addLog("${saved.size} saved, $failed failed (see the log above).", "warn")
        val links = JSONArray()
        for (sf in saved.sortedBy { it.name }) links.put(JSONObject().put("name", sf.name).put("size_mb", sf.mb).put("url", "#").put("uri", sf.uri).put("is_zip", false))
        work.deleteRecursively()
        j.links = links; j.completed = j.total; j.currentPct = 100.0
        j.stage = "Complete"; j.status = "done"; j.addLog("Saved to Downloads/5D-Downloader.", "ok")
        monitor.interrupt()
        KeepAliveService.done(ctx, "Saved ${saved.size} file(s) to Downloads/5D-Downloader")
    }

    // ------------------------------------------------------- Downloads folder
    private fun mimeOf(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "mp4" -> "video/mp4"; "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"; "opus", "ogg" -> "audio/ogg"; "wav" -> "audio/wav"; else -> "application/octet-stream"
    }

    private class SavedFile(val name: String, val uri: String, val mb: Double)

    /** Speed / ETA of the final "Saving to Downloads" step, shared by the files that are copied at the same time. */
    private class CopyMeter(val j: Job, val total: Long) {
        private val done = java.util.concurrent.atomic.AtomicLong(); private val t0 = System.currentTimeMillis()
        fun add(n: Long, name: String) {
            val d = done.addAndGet(n); val sec = ((System.currentTimeMillis() - t0) / 1000.0).coerceAtLeast(0.3)
            j.speed = d / sec; j.eta = if (j.speed > 0 && total > d) ((total - d) / j.speed).toLong() else 0; j.currentFile = name
        }
    }

    // like fastdl.py's SEND_MAX: move the file in big pieces, never in tiny 64 KB writes (every small write is a round trip through Android's storage layer)
    private const val COPY_CHUNK = 8L shl 20
    private val INTERMEDIATE = Regex("""\.f[\w-]+\.[A-Za-z0-9]+$""")      // title.f137.mp4 = an unmerged video/audio piece
    private val SAVE_POOL = java.util.concurrent.Executors.newFixedThreadPool(3)   // up to 3 files saved at once

    private fun fastCopy(src: File, os: java.io.FileOutputStream, onBytes: (Long) -> Unit) {
        java.io.FileInputStream(src).use { ins ->
            val inCh = ins.channel; val outCh = os.channel
            val size = inCh.size(); var pos = 0L
            try {                                       // kernel-assisted copy (sendfile / mapped) in 8 MB pieces
                while (pos < size) {
                    val n = inCh.transferTo(pos, minOf(COPY_CHUNK, size - pos), outCh)
                    if (n <= 0L) break
                    pos += n; onBytes(n)
                }
            } catch (e: java.io.IOException) { /* this storage cannot do it: finish with the buffered loop below */ }
            if (pos < size) {
                inCh.position(pos); outCh.position(pos)
                val buf = ByteArray(4 shl 20)
                while (true) { val n = ins.read(buf); if (n <= 0) break; os.write(buf, 0, n); onBytes(n.toLong()) }
            }
        }
    }

    private fun publish(f: File, onBytes: (Long) -> Unit = {}): String =
        if (Build.VERSION.SDK_INT >= 29) publishMediaStore(f, onBytes) else publishLegacy(f, onBytes)

    /** Android 7-9: write straight into Downloads/5D-Downloader (needs the storage permission; if it was refused, use the app's own folder). */
    @Suppress("DEPRECATION")
    private fun publishLegacy(f: File, onBytes: (Long) -> Unit): String {
        var dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "5D-Downloader")
        if (!((dir.isDirectory || dir.mkdirs()) && dir.canWrite()))
            dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir, "5D-Downloader").also { it.mkdirs() }
        val stem = f.name.substringBeforeLast('.', f.name); val ext = f.name.substringAfterLast('.', "")
        var dest = File(dir, f.name); var k = 1
        while (dest.exists()) dest = File(dir, "$stem ($k)" + if (ext.isNotEmpty()) ".$ext" else "").also { k++ }
        try {
            java.io.FileOutputStream(dest).use { os -> fastCopy(f, os, onBytes) }
        } catch (e: Exception) { dest.delete(); throw e }     // never leave a half-written file behind
        try { MediaScannerConnection.scanFile(ctx, arrayOf(dest.path), null, null) } catch (_: Exception) {}
        return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", dest).toString()
    }

    private fun publishMediaStore(f: File, onBytes: (Long) -> Unit): String {
        val cr = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, f.name)
            put(MediaStore.Downloads.MIME_TYPE, mimeOf(f.name))
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/5D-Downloader")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw Exception("Could not create a file in Downloads")
        try {
            val pfd = cr.openFileDescriptor(uri, "w") ?: throw Exception("Could not open the file in Downloads")
            ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { os -> fastCopy(f, os, onBytes) }
        } catch (e: Exception) {
            try { cr.delete(uri, null, null) } catch (_: Exception) {}     // never leave a half-written file behind
            throw e
        }
        cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0); cr.update(uri, cv, null, null)
        return uri.toString()
    }

    @Synchronized private fun addSaved(name: String, uri: String, mb: Double) {
        val arr = JSONArray(prefs.getString("saved", "[]"))
        arr.put(JSONObject().put("name", name).put("uri", uri).put("mb", mb))
        prefs.edit().putString("saved", arr.toString()).apply()
    }

    private fun exists(uri: String): Boolean = try {
        ctx.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { true } ?: false
    } catch (e: Exception) { false }

    @Synchronized fun listSaved(): String {
        val arr = JSONArray(prefs.getString("saved", "[]"))
        val keep = JSONArray(); val out = JSONArray()
        for (i in 0 until arr.length()) { val o = arr.getJSONObject(i); if (exists(o.getString("uri"))) keep.put(o) }
        prefs.edit().putString("saved", keep.toString()).apply()
        for (i in keep.length() - 1 downTo 0) {
            val o = keep.getJSONObject(i)
            val n = o.getString("name")
            out.put(JSONObject().put("name", n).put("path", o.getString("uri")).put("uri", o.getString("uri")).put("url", "#")
                .put("size_mb", o.getDouble("mb")).put("is_zip", false)
                .put("kind", if (n.substringAfterLast('.').lowercase() in setOf("mp3", "m4a", "opus", "wav")) "audio" else "video"))
        }
        return out.toString()
    }

    @Synchronized fun deleteSaved(uri: String) {
        try { ctx.contentResolver.delete(Uri.parse(uri), null, null) } catch (e: Exception) {}
        val arr = JSONArray(prefs.getString("saved", "[]")); val keep = JSONArray()
        for (i in 0 until arr.length()) { val o = arr.getJSONObject(i); if (o.getString("uri") != uri) keep.put(o) }
        prefs.edit().putString("saved", keep.toString()).apply()
    }

    // ----------------------------------------------------------- yt-dlp update
    fun startEngineUpdate(): String {
        val j = newJob("update")
        thread {
            try {
                if (!awaitReady(j)) return@thread
                j.status = "running"
                val s = YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.NIGHTLY)
                prefs.edit().putLong("last_update", System.currentTimeMillis()).apply()
                j.message = if (s == YoutubeDL.UpdateStatus.DONE) "Engine updated ✓" else "Engine already up to date ✓"
                j.status = "done"
            } catch (e: Throwable) { j.fail(clean(e)) }
        }
        return j.id
    }

    fun engineVersion(): String = try { YoutubeDL.getInstance().versionName(ctx) ?: "?" } catch (e: Throwable) { "?" }
}
