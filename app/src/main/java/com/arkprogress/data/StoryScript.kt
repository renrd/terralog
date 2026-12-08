package com.arkprogress.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList

/** 剧本里的一行（含旁白）。index 从 1 开始，对应用户看到的「第几行」。 */
data class ScriptLine(val index: Int, val speaker: String, val text: String) {
    val normalized: String by lazy { TextMatcher.normalize(text) }
}

/**
 * 解析 PRTS 剧情页里的剧本（<pre id="datas_txt">…</pre>）。
 * 行格式：`[name="说话人"]台词`；不带 name 且不以 `[` 开头的是旁白；其余是指令。
 */
object ScriptParser {

    private val pre = Regex("""<pre\b[^>]*id="datas_txt"[^>]*>([\s\S]*?)</pre>""")
    private val namedLine = Regex("""^\[name="([^"]*)"\](.*)$""")
    private val htmlTag = Regex("<[^>]+>")
    private val brTag = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)

    fun parse(html: String): List<ScriptLine> {
        val block = pre.find(html)?.groupValues?.get(1) ?: return emptyList()
        val content = decodeEntities(block)
            .replace(brTag, "\n")
            .replace(htmlTag, "")
            .replace("\r\n", "\n")
            .replace('\r', '\n')

        val result = ArrayList<ScriptLine>()
        var index = 0
        for (raw in content.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty()) continue

            val named = namedLine.find(line)
            val speaker: String
            val text: String
            if (named != null) {
                speaker = decodeEntities(named.groupValues[1]).trim()
                text = named.groupValues[2].trim()
            } else if (line.startsWith("[")) {
                continue
            } else {
                speaker = ""
                text = line
            }
            if (text.isEmpty()) continue
            index++
            result.add(ScriptLine(index, speaker, text))
        }
        return result
    }

    fun decodeEntities(source: String): String {
        var out = source
        out = Regex("""&#x([0-9a-fA-F]+);""").replace(out) { m ->
            runCatching { String(Character.toChars(m.groupValues[1].toInt(16))) }.getOrDefault("")
        }
        out = Regex("""&#(\d+);""").replace(out) { m ->
            runCatching { String(Character.toChars(m.groupValues[1].toInt())) }.getOrDefault("")
        }
        return out
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'")
    }
}

/** 归一化 + 3-gram 相似度，把 OCR 文本匹配到剧本行。 */
object TextMatcher {

    private val drop = Regex("[^\\u4e00-\\u9fffa-zA-Z0-9]")

    fun normalize(text: String): String =
        text.lowercase().replace(drop, "")

    private fun trigrams(text: String): Set<String> {
        if (text.length < 3) return if (text.isEmpty()) emptySet() else setOf(text)
        val set = HashSet<String>(text.length)
        for (i in 0..text.length - 3) set.add(text.substring(i, i + 3))
        return set
    }

    fun score(query: String, candidate: String): Double {
        if (query.isEmpty() || candidate.isEmpty()) return 0.0
        if (query.length >= 4 && candidate.contains(query)) return 0.95
        if (candidate.length >= 4 && query.contains(candidate)) {
            return 0.90 * candidate.length.toDouble() / query.length.coerceAtLeast(1)
        }
        val q = trigrams(query)
        val c = trigrams(candidate)
        if (q.isEmpty()) return 0.0
        var hit = 0
        for (g in q) if (g in c) hit++
        return hit.toDouble() / q.size
    }

    data class Match(val line: ScriptLine, val score: Double, val runnerUp: Double)

    /** 最高分明显高于第二名才认，避免相近台词误判。 */
    fun match(queryText: String, lines: List<ScriptLine>, minScore: Double = 0.45): Match? {
        val query = normalize(queryText)
        if (query.length < 4 || lines.isEmpty()) return null

        var best: ScriptLine? = null
        var bestScore = 0.0
        var second = 0.0
        for (line in lines) {
            val s = score(query, line.normalized)
            if (s > bestScore) {
                second = bestScore
                bestScore = s
                best = line
            } else if (s > second) {
                second = s
            }
        }
        val match = best ?: return null
        if (bestScore < minScore) return null
        // 与第二名太接近时宁可不更新，避免在两句相似台词间来回跳。
        if (bestScore - second < 0.06) return null
        return Match(match, bestScore, second)
    }
}

/**
 * 按剧情节点抓取并缓存剧本。剧本是静态文本，抓到后落盘复用。
 */
class ScriptRepository(private val cacheDir: File) {

    private var cachedTitle: String? = null
    private var cachedLines: List<ScriptLine> = emptyList()

    @Synchronized
    fun linesFor(pageTitle: String): List<ScriptLine> {
        if (pageTitle == cachedTitle && cachedLines.isNotEmpty()) return cachedLines

        val file = File(cacheDir, "script_" + pageTitle.hashCode().toUInt().toString(16) + ".json")
        val cached = if (file.exists()) {
            runCatching { read(file) }.getOrNull()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val lines = cached ?: runCatching { fetch(pageTitle) }.getOrNull()
            ?.takeIf { it.size >= 5 }
            ?.also { runCatching { write(file, it) } }

        if (!lines.isNullOrEmpty()) {
            cachedTitle = pageTitle
            cachedLines = lines
        }
        return lines.orEmpty()
    }

    private fun fetch(pageTitle: String): List<ScriptLine> {
        val encoded = pageTitle.split('/').joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        val connection = URL("https://prts.wiki/w/$encoded").openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 12; HBN_AL00) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
        )
        connection.setRequestProperty("Accept", "text/html,application/xhtml+xml")
        connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        connection.setRequestProperty("Referer", "https://prts.wiki/")
        connection.setRequestProperty("Accept-Encoding", "identity")
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("PRTS HTTP $code")
            val html = connection.inputStream.readBytes().toString(Charsets.UTF_8)
            return ScriptParser.parse(html)
        } finally {
            connection.disconnect()
        }
    }

    private fun read(file: File): List<ScriptLine> {
        val array = JSONArray(file.readText())
        val lines = ArrayList<ScriptLine>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            lines.add(
                ScriptLine(
                    index = obj.optInt("index", i + 1),
                    speaker = obj.optString("speaker", ""),
                    text = obj.optString("text", ""),
                ),
            )
        }
        return lines
    }

    private fun write(file: File, lines: List<ScriptLine>) {
        val array = JSONArray()
        for (line in lines) {
            array.put(
                JSONObject()
                    .put("index", line.index)
                    .put("speaker", line.speaker)
                    .put("text", line.text),
            )
        }
        file.parentFile?.mkdirs()
        file.writeText(array.toString())
    }
}

/** 自动识别的运行状态，供 UI/悬浮窗观察。 */
object AutoState {
    @Volatile
    var running: Boolean = false
        private set

    @Volatile
    var status: String = "未开启"
        private set

    @Volatile
    var lastText: String = ""
        private set

    /** 每次状态更新 +1，界面可据此判断是否有新的识别结果。 */
    @Volatile
    var revision: Long = 0L
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun update(running: Boolean? = null, status: String? = null, lastText: String? = null) {
        if (running != null) this.running = running
        if (status != null) this.status = status
        if (lastText != null) this.lastText = lastText
        revision++
        listeners.forEach { runCatching { it() } }
    }
}
