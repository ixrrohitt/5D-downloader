package com.ixrrohitt.fived

import java.net.URL

/**
 * Pure helpers (no Android classes, so they can be unit-tested on a normal JVM):
 *  - find(): video files, HLS/DASH manifests and iframes inside a page's source
 *  - rewriteHls(): rewrites every URL of an HLS playlist so the player fetches it through the app (with the right headers)
 */
object PageScan {
    class Result(val manifests: List<String>, val files: List<String>, val frames: List<String>)

    private val JUNK_URL = Regex("(?i)doubleclick|googlesyndication|adservice|adserver|/ads?/|[?&/]ad[_-]?(?:id|tag|break)|preroll|pre-roll|midroll|postroll|vpaid|adsystem|ima3|[/_.-]ads?[/_.-]|analytics|tracking|pixel|beacon|favicon|sprite|logo|\\.(?:gif|svg|css|js)(?:\\?|#|\$)")
    private val JUNK_FRAME = Regex("(?i)doubleclick|googletagmanager|googlesyndication|facebook\\.com/(?:plugins|tr)|disqus|twitter\\.com/widgets|recaptcha|^about:|^javascript:|^data:")
    private val ABS_MEDIA = Regex("https?:(?:\\\\?/){2}[^\\s\"'<>)]+?\\.(?:m3u8|mpd|mp4|m4v|webm|mov|mkv|flv|avi|3gp|wmv|mpg|mpeg|ogv|mp3|m4a|ogg|opus|wav|flac)(?:\\?[^\\s\"'<>)]*)?", RegexOption.IGNORE_CASE)
    private val REL_MEDIA = Regex("[\"'`]((?!https?:|data:|javascript:)[^\"'`\\s<>]+?\\.(?:m3u8|mpd|mp4|m4v|webm|mov|mkv|flv|avi|3gp|wmv|mpg|mpeg|ogv)(?:\\?[^\"'`\\s<>]*)?)[\"'`]", RegexOption.IGNORE_CASE)
    private val IFRAME = Regex("<iframe\\b[^>]*?\\b(?:src|data-src)\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
    private val VIDEO_TAG = Regex("<(?:video|source)\\b[^>]*?\\bsrc\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
    private val META = Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val META_KEY = Regex("(?:property|name)\\s*=\\s*[\"'](og:video(?::url|:secure_url)?|twitter:player:stream)[\"']", RegexOption.IGNORE_CASE)
    private val META_VAL = Regex("content\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
    private val STREAM_OR_FILE = Regex("\\.(?:m3u8|mpd|mp4|m4v|webm|mov|mkv|flv|avi|3gp|wmv|mpg|mpeg|ogv)(?:\\?|#|\$)", RegexOption.IGNORE_CASE)
    private val URI_ATTR = Regex("URI=\"([^\"]*)\"")

    /** Undo JSON/HTML escaping (also double-escaped JSON inside scripts) so URLs can be matched. */
    fun unesc(s: String): String {
        var t = s
        repeat(4) { t = t.replace("\\\"", "\"").replace("\\/", "/").replace("\\u0026", "&").replace("\\u003d", "=").replace("\\u002F", "/").replace("\\\\", "\\") }
        return t.replace("&amp;", "&")
    }

    fun resolve(base: String, ref: String): String? = try {
        URL(URL(base), ref.trim()).toString().takeIf { it.startsWith("http") }
    } catch (_: Exception) { null }

    fun isManifest(u: String): Boolean = try {
        URL(u).path.lowercase().let { it.endsWith(".m3u8") || it.endsWith(".mpd") }
    } catch (_: Exception) { false }

    fun find(rawHtml: String, base: String): Result {
        val html = unesc(rawHtml)
        val found = LinkedHashSet<String>()
        fun add(u: String) { val a = resolve(base, u) ?: return; if (!JUNK_URL.containsMatchIn(a)) found.add(a) }
        for (tag in META.findAll(html)) {
            if (META_KEY.containsMatchIn(tag.value)) {
                val v = META_VAL.find(tag.value)?.groupValues?.get(1) ?: continue
                if (STREAM_OR_FILE.containsMatchIn(v)) add(v)
            }
        }
        for (m in VIDEO_TAG.findAll(html)) add(m.groupValues[1])
        for (m in ABS_MEDIA.findAll(html)) add(m.value.replace("\\/", "/"))
        for (m in REL_MEDIA.findAll(html)) add(m.groupValues[1])
        for (m in Regex("[\"'](//[^\"'\\s<>]+?\\.(?:m3u8|mpd|mp4|webm)(?:\\?[^\"'\\s<>]*)?)[\"']", RegexOption.IGNORE_CASE).findAll(html)) add(m.groupValues[1])
        val seen = HashSet<String>()
        val uniq = found.filter { seen.add(it.substringBefore('?')) }
        val frames = LinkedHashSet<String>()
        for (m in IFRAME.findAll(html)) {
            val f = resolve(base, m.groupValues[1]) ?: continue
            if (!JUNK_FRAME.containsMatchIn(f)) frames.add(f)
        }
        return Result(uniq.filter { isManifest(it) }, uniq.filter { !isManifest(it) }, frames.toList())
    }

    /** Rewrites an HLS playlist: variant playlists, segments, keys, init maps, renditions → proxy(absoluteUrl). */
    fun rewriteHls(text: String, base: String, proxy: (String) -> String): String {
        val sb = StringBuilder(text.length + 256)
        for (line in text.lines()) {
            val t = line.trim()
            when {
                t.isEmpty() -> sb.append(line)
                t.startsWith("#") -> sb.append(URI_ATTR.replace(line) { m ->
                    val u = m.groupValues[1]
                    if (u.isEmpty() || u.startsWith("data:")) m.value else "URI=\"" + proxy(resolve(base, u) ?: u) + "\""
                })
                else -> sb.append(proxy(resolve(base, t) ?: t))
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    private val PLAYLIST_MARK = "#EXTM3U"
    fun looksLikePlaylist(bytes: ByteArray): Boolean {
        var i = 0
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) i = 3   // UTF-8 BOM
        if (bytes.size < i + PLAYLIST_MARK.length) return false
        for (k in PLAYLIST_MARK.indices) if (bytes[i + k].toInt().toChar() != PLAYLIST_MARK[k]) return false
        return true
    }

    private val SAFE_ID = Regex("[A-Za-z0-9_.=\\-]+")
    /** A format id goes into yt-dlp's -f selector: ids with ( ) [ ] spaces , / would make the whole selector invalid, so only plain ids are used. */
    fun safeFid(fid: String): String =
        if (fid.isNotEmpty() && fid.split('+').all { it.isNotEmpty() && SAFE_ID.matches(it) }) fid else ""
}
