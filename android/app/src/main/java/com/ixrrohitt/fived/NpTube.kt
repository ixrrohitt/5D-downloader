package com.ixrrohitt.fived

import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.net.HttpURLConnection
import java.net.URL

/** Fast YouTube read on the JVM (no Python). Returns yt-dlp shaped JSON, or null so yt-dlp takes over. */
object NpTube : Downloader() {
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
    private val VIDEO_ID = Regex("(?:youtube\\.com/(?:watch\\?(?:[^#]*&)?v=|shorts/|live/|embed/)|youtu\\.be/)([\\w-]{11})")

    init { NewPipe.init(this) }

    override fun execute(r: Request): Response {
        val c = URL(r.url()).openConnection() as HttpURLConnection
        c.requestMethod = r.httpMethod(); c.connectTimeout = 8000; c.readTimeout = 10000
        c.setRequestProperty("User-Agent", UA)
        r.headers().forEach { (k, v) -> v.forEachIndexed { i, x -> if (i == 0) c.setRequestProperty(k, x) else c.addRequestProperty(k, x) } }
        r.dataToSend()?.let { d -> c.doOutput = true; c.outputStream.use { it.write(d) } }
        val code = c.responseCode
        if (code == 429) throw ReCaptchaException("YouTube rate limit (429)", r.url())
        val body = (if (code >= 400) c.errorStream else c.inputStream)?.bufferedReader()?.use { it.readText() } ?: ""
        return Response(code, c.responseMessage, c.headerFields.filterKeys { it != null }, body, c.url.toString())
    }

    private fun usable(s: Stream) = s.isUrl && s.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && s.format != null

    private class Job(val task: java.util.concurrent.FutureTask<String?>) { val at = System.currentTimeMillis() }
    private val jobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /** One shared read per video: a tap joins the read the browser already started. Kept 10 minutes. */
    private fun job(id: String): java.util.concurrent.FutureTask<String?> {
        jobs.entries.removeAll { System.currentTimeMillis() - it.value.at > 600_000 }
        val new = Job(java.util.concurrent.FutureTask<String?> {
            val t0 = System.currentTimeMillis()
            fun secs() = (System.currentTimeMillis() - t0) / 1000.0
            try {
                read(id).also { note = if (it != null) "Engine: NewPipe, ${secs()}s" else "NewPipe had no usable streams (${secs()}s)" }
            } catch (e: Throwable) {
                android.util.Log.w("5D", "fast read failed", e)
                note = "NewPipe failed (${secs()}s): ${e.javaClass.simpleName}: ${e.message?.take(200)}"
                null
            }
        })
        val old = jobs.putIfAbsent(id, new) ?: return new.task.also { t -> kotlin.concurrent.thread { t.run() } }
        return old.task
    }

    /** What happened last, shown in the fetch log. */
    @Volatile var note = ""

    fun prefetch(url: String) { VIDEO_ID.find(url)?.let { job(it.groupValues[1]) } }

    fun dump(url: String): String? {
        val id = VIDEO_ID.find(url)?.groupValues?.get(1) ?: return null
        val out = job(id).get()
        if (out == null) jobs.remove(id)
        return out
    }

    private fun read(id: String): String? {
        val page = "https://www.youtube.com/watch?v=$id"
        val s = StreamInfo.getInfo(ServiceList.YouTube, page)
        if (s.duration <= 0) return null                                   // live: yt-dlp handles it
        // dubbed videos share itags: ORIGINAL first, so it is the one kept for each itag
        val audios = s.audioStreams.filter { usable(it) }.sortedByDescending { it.audioTrackType?.name == "ORIGINAL" }
        val formats = JSONArray()
        val seen = HashSet<Int>()

        fun add(st: Stream, itag: Int, v: String, a: String, bps: Int): JSONObject? {
            if (itag <= 0 || !seen.add(itag)) return null
            val o = JSONObject().put("format_id", itag.toString()).put("url", st.content)
                .put("ext", st.format!!.suffix).put("protocol", "https").put("vcodec", v).put("acodec", a)
                .put("http_headers", JSONObject().put("User-Agent", UA))
                .put("downloader_options", JSONObject().put("http_chunk_size", 10485760))   // unchunked YouTube downloads get throttled
            if (bps > 0) o.put("tbr", bps / 1000.0)
            val len = st.itagItem?.contentLength ?: 0L
            if (len > 0) o.put("filesize", len)
            formats.put(o)
            return o
        }

        for (a in audios) {
            val codec = a.codec ?: if (a.format!!.suffix == "m4a") "mp4a.40.2" else "opus"
            add(a, a.itag, "none", codec, a.bitrate)?.apply { if (a.averageBitrate > 0) put("abr", a.averageBitrate) }
        }
        val videos = s.videoOnlyStreams.map { it to false } + s.videoStreams.map { it to true }
        var hasVideo = false
        for ((v, muxed) in videos) {
            if (!usable(v)) continue
            val codec = v.codec ?: if (v.format!!.suffix == "mp4") "avc1" else "vp9"
            val o = add(v, v.itag, codec, if (muxed) "mp4a.40.2" else "none", v.bitrate) ?: continue
            val h = if (v.height > 0) v.height else v.resolution.substringBefore('p').toIntOrNull() ?: 0
            o.put("height", h).put("width", v.width).put("fps", v.fps).put("format_note", v.resolution)
            hasVideo = true
        }
        if (!hasVideo || audios.isEmpty()) return null

        val subs = JSONObject()
        val autos = JSONObject()
        for (t in s.subtitles) {
            if (!t.isUrl || t.format?.suffix != "vtt") continue
            val into = if (t.isAutoGenerated) autos else subs
            into.put(t.languageTag, JSONArray().put(JSONObject().put("ext", "vtt").put("url", t.content)))
        }

        return JSONObject()
            .put("_np", true).put("extractor", "youtube").put("extractor_key", "Youtube")
            .put("id", id).put("title", s.name).put("duration", s.duration).put("webpage_url", page)
            .put("thumbnail", s.thumbnails.maxByOrNull { it.height }?.url ?: "")
            .put("http_headers", JSONObject().put("User-Agent", UA))
            .put("formats", formats).put("subtitles", subs).put("automatic_captions", autos)
            .toString()
    }
}
