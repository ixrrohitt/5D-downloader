package com.ixrrohitt.fived

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/** FastDL style download of a NewPipe result: ranged 4 MB pieces, 8 at a time, merged on the phone. No yt-dlp process. */
object NpFast {
    private const val CHUNK = 4L shl 20

    /** false = not something this can do (the caller then uses yt-dlp). */
    fun grab(infoPath: String, dir: File, res: Int, fid: String, stop: () -> Boolean, paused: () -> Boolean): Boolean {
        val info = JSONObject(File(infoPath).readText())
        if (!info.optBoolean("_np")) return false
        val arr = info.getJSONArray("formats")
        val all = (0 until arr.length()).map { arr.getJSONObject(it) }
        // H.264 + AAC only: what every phone can merge into mp4
        val videos = all.filter { it.optString("vcodec").startsWith("avc") && it.optString("acodec") == "none" && it.optString("ext") == "mp4" }
        val want = fid.substringBefore('+').substringBefore('/')
        val v = if (want.isNotEmpty()) videos.firstOrNull { it.optString("format_id") == want }
        else {
            val top = all.filter { it.optString("vcodec") != "none" }.maxOfOrNull { it.optInt("height") } ?: 0
            val target = if (res > 0) minOf(res, top) else top
            videos.filter { it.optInt("height") <= target }.maxByOrNull { it.optInt("height") * 100000.0 + it.optDouble("tbr", 0.0) }
                ?.takeIf { it.optInt("height") >= target }      // never silently give a lower quality
        } ?: return false
        val a = all.filter { it.optString("vcodec") == "none" && it.optString("ext") == "m4a" }.maxByOrNull { it.optDouble("abr", 0.0) } ?: return false

        val tmp = File(dir, "np").apply { mkdirs() }
        try {
            val vf = fetch(v, tmp, "v", stop, paused)
            val af = fetch(a, tmp, "a", stop, paused)
            val name = info.optString("title", "video").replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_").take(60).trim()
            val out = File(dir, "$name [${v.optInt("height")}p].mp4")
            val part = File(tmp, "out.tmp")
            merge(vf, af, part)
            if (!part.renameTo(out)) throw IOException("could not save the merged file")
            return true
        } finally { tmp.deleteRecursively() }
    }

    private fun open(f: JSONObject, range: String) = (URL(f.getString("url")).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10000; readTimeout = 20000
        f.optJSONObject("http_headers")?.let { h -> h.keys().forEach { setRequestProperty(it, h.getString(it)) } }
        setRequestProperty("Accept-Encoding", "identity")
        setRequestProperty("Range", range)
    }

    private fun fetch(f: JSONObject, dir: File, tag: String, stop: () -> Boolean, paused: () -> Boolean): File {
        val probe = open(f, "bytes=0-0")
        val code = probe.responseCode
        val total = probe.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
        probe.disconnect()
        if (code != 206 || total <= 0) throw IOException("HTTP $code")
        val parts = (0 until (total + CHUNK - 1) / CHUNK).map { File(dir, "$tag.$it.part") }
        val pool = Executors.newFixedThreadPool(8)
        try {
            parts.mapIndexed { i, file ->
                pool.submit {
                    val start = i * CHUNK
                    val end = minOf(start + CHUNK, total) - 1
                    var tries = 0
                    while (true) {
                        while (paused() && !stop()) Thread.sleep(250)
                        if (stop()) throw IOException("stopped")
                        try {
                            val c = open(f, "bytes=$start-$end")
                            if (c.responseCode != 206) throw IOException("HTTP ${c.responseCode}")
                            c.inputStream.use { input -> file.outputStream().use { input.copyTo(it, 1 shl 16) } }
                            if (file.length() != end - start + 1) throw IOException("short piece")
                            break
                        } catch (e: Exception) { if (stop() || ++tries > 4) throw e; Thread.sleep(500L * tries) }
                    }
                }
            }.forEach { it.get() }
        } finally { pool.shutdownNow(); pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS) }
        val whole = File(dir, "$tag.whole.part")
        whole.outputStream().use { o -> parts.forEach { p -> p.inputStream().use { it.copyTo(o) }; p.delete() } }
        return whole
    }

    private fun merge(video: File, audio: File, out: File) {
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val inputs = ArrayList<Pair<MediaExtractor, Int>>()
        try {
            for ((file, kind) in listOf(video to "video/", audio to "audio/")) {
                val x = MediaExtractor().apply { setDataSource(file.path) }
                val i = (0 until x.trackCount).first { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(kind) }
                x.selectTrack(i)
                inputs.add(x to muxer.addTrack(x.getTrackFormat(i)))
            }
            muxer.start()
            val buf = ByteBuffer.allocate(8 shl 20)
            val meta = MediaCodec.BufferInfo()
            for ((x, track) in inputs) while (true) {
                val n = x.readSampleData(buf, 0)
                if (n < 0) break
                meta.set(0, n, x.sampleTime, if (x.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(track, buf, meta)
                x.advance()
            }
            muxer.stop()
        } finally {
            inputs.forEach { it.first.release() }
            runCatching { muxer.release() }
        }
    }
}
