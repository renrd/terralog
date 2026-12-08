package com.arkprogress

import android.content.Context
import com.arkprogress.data.Catalog
import com.arkprogress.data.Chapter
import com.arkprogress.data.Story
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate

/**
 * 剧情目录自动更新。
 *
 * 数据源就是 PRTS「剧情一览」：新增活动/关卡后页面会先更新，
 * 应用在打开时（每天最多一次）或手动点击「检查更新」时重新抓取并解析，
 * 与当前目录比较；有变化就写入 catalog_remote.json 并热替换，没有则保持内置副本。
 *
 * 不在游戏进程里做任何事，只读取公开 Wiki 页面。
 */
object CatalogUpdater {

    private const val SOURCE_URL = "https://prts.wiki/w/%E5%89%A7%E6%83%85%E4%B8%80%E8%A7%88"
    private const val PREFS = "settings"
    const val KEY_AUTO_UPDATE = "auto_update_catalog"
    private const val KEY_CHECKED_AT = "catalog_checked_at"
    private const val MIN_INTERVAL_MS = 24L * 60 * 60 * 1000

    data class Result(
        val updated: Boolean,
        val total: Int,
        val added: Int,
        val removed: Int,
        val message: String,
    )

    /** 打开应用时调用：仅在开启自动更新且距上次检查超过 24 小时时联网。 */
    fun autoCheck(app: App): Result? {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_AUTO_UPDATE, true)) return null
        val last = prefs.getLong(KEY_CHECKED_AT, 0L)
        if (System.currentTimeMillis() - last < MIN_INTERVAL_MS) return null
        return runCatching { checkAndUpdate(app) }.getOrNull()
    }

    /** 手动检查：忽略 24 小时间隔。 */
    fun checkAndUpdate(app: App): Result {
        val html = fetch(SOURCE_URL)
        val remote = parseCatalog(html)
        val local = app.catalog
        val oldTitles = local.stories.map { it.pageTitle }
        val newTitles = remote.stories.map { it.pageTitle }
        val added = (newTitles.toSet() - oldTitles.toSet()).size
        val removed = (oldTitles.toSet() - newTitles.toSet()).size

        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_CHECKED_AT, System.currentTimeMillis())
            .apply()

        if (oldTitles == newTitles) {
            return Result(
                updated = false,
                total = local.size,
                added = 0,
                removed = 0,
                message = "已是最新 · ${local.size} 条",
            )
        }

        install(app, remote)
        return Result(
            updated = true,
            total = remote.size,
            added = added,
            removed = removed,
            message = buildString {
                append("目录已更新 · 新增 ").append(added).append(" 条")
                if (removed > 0) append(" · 移除 ").append(removed).append(" 条")
                append(" · 共 ").append(remote.size).append(" 条")
            },
        )
    }

    private fun install(app: App, catalog: Catalog) {
        val file = File(app.filesDir, App.REMOTE_CATALOG)
        val tmp = File(app.filesDir, App.REMOTE_CATALOG + ".tmp")
        tmp.writeText(toJson(catalog).toString())
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        app.reloadCatalog()
    }

    fun toJson(catalog: Catalog): JSONObject {
        val categories = JSONArray()
        for (category in catalog.categories) {
            val chapters = JSONArray()
            for (chapter in category.chapters) {
                val stories = JSONArray()
                for (story in chapter.stories) {
                    stories.put(
                        JSONObject()
                            .put("pageTitle", story.pageTitle)
                            .put("title", story.title)
                            .put("key", story.key)
                            .put("section", story.section),
                    )
                }
                chapters.put(
                    JSONObject()
                        .put("activity", chapter.activity)
                        .put("name", chapter.name)
                        .put("stories", stories),
                )
            }
            categories.put(JSONObject().put("name", category.name).put("chapters", chapters))
        }
        return JSONObject()
            .put("version", 1)
            .put("source", "PRTS 剧情一览")
            .put("generatedAt", LocalDate.now().toString())
            .put("categories", categories)
    }

    // ---- 抓取 ----

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 12; HBN_AL00) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
        )
        connection.setRequestProperty(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        )
        connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        connection.setRequestProperty("Referer", "https://prts.wiki/")
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.setRequestProperty("Connection", "keep-alive")
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("PRTS 返回 HTTP $code")
            return connection.inputStream.readBytes().toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    // ---- 解析 PRTS「剧情一览」 ----
    //
    // 与 tools/build-catalog.mjs 保持同一套规则：table.wikitable → tr → th/td → 剧情链接。
    // 页面结构若大改，这里会因解析条数异常而拒绝更新，继续使用旧目录。

    private val tablePattern =
        Regex("""<table\b[^>]*class="wikitable[^"]*"[^>]*>([\s\S]*?)</table>""", RegexOption.IGNORE_CASE)
    private val rowPattern = Regex("""<tr\b[^>]*>([\s\S]*?)</tr>""", RegexOption.IGNORE_CASE)
    private val cellPattern = Regex("""<(th|td)\b([^>]*)>([\s\S]*?)</\1>""", RegexOption.IGNORE_CASE)
    private val anchorPattern = Regex("""<a\b([^>]*)>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val headerPattern = Regex("""<th\b[^>]*colspan=[^>]*>([\s\S]*?)</th>""", RegexOption.IGNORE_CASE)
    private val rowspanPattern = Regex("""\browspan\s*=""")
    private val sectionSuffixPattern = Regex("""\s*(行动前|行动后)(\s+.*)?$""")
    private val tagPattern = Regex("<[^>]*>")
    private val spacePattern = Regex("""\s+""")

    fun parseCatalog(html: String): Catalog {
        val seen = HashSet<String>()
        val categories = ArrayList<Catalog.Category>()
        val allChapters = ArrayList<Chapter>()
        val allStories = ArrayList<Story>()

        for (table in tablePattern.findAll(html)) {
            val body = table.groupValues[1]
            val header = headerPattern.find(body) ?: continue
            val categoryName = stripTags(header.groupValues[1])
            if (categoryName.isBlank()) continue
            val rows = rowPattern.findAll(body).toList()
            if (rows.size <= 1) continue

            var currentGroup = ""
            val categoryChapters = ArrayList<Chapter>()

            for (index in 1 until rows.size) {
                val cells = cellPattern.findAll(rows[index].groupValues[1]).map { m ->
                    Cell(m.groupValues[1].lowercase(), m.groupValues[2], stripTags(m.groupValues[3]), m.groupValues[3])
                }.toList()
                val tds = cells.filter { it.tag == "td" }
                if (tds.isEmpty()) continue
                val ths = cells.filter { it.tag == "th" }

                val activityValue: String?
                val leaf: String
                when {
                    ths.isEmpty() -> {
                        activityValue = null
                        leaf = "未分类"
                    }
                    ths.size == 1 -> {
                        val text = ths[0].text
                        activityValue = currentGroup.ifBlank { null }
                        leaf = text.ifBlank { currentGroup.ifBlank { "未分类" } }
                    }
                    else -> {
                        val first = ths.first().text
                        val last = ths.last().text
                        currentGroup = if (rowspanPattern.containsMatchIn(ths.first().attrs)) first else ""
                        activityValue = first.ifBlank { null }
                        leaf = last.ifBlank { currentGroup.ifBlank { "未分类" } }
                    }
                }
                val activity = activityValue?.takeIf { it != leaf }

                val stories = ArrayList<Story>()
                for (anchor in anchorPattern.findAll(tds.last().html)) {
                    val attrs = anchor.groupValues[1]
                    val href = attr(attrs, "href")
                    if (!href.startsWith("/w/")) continue
                    var pageTitle = attr(attrs, "title")
                    if (pageTitle.isBlank()) {
                        pageTitle = runCatching {
                            java.net.URLDecoder.decode(href.substring(3), "UTF-8")
                        }.getOrDefault(href.substring(3))
                    }
                    pageTitle = pageTitle.replace(spacePattern, " ").trim()
                    if (pageTitle.isBlank()) continue
                    val display = stripTags(anchor.groupValues[2])
                    if (display.isBlank()) continue
                    if (!seen.add(pageTitle)) continue
                    val slash = pageTitle.indexOf('/')
                    stories.add(
                        Story(
                            pageTitle = pageTitle,
                            title = cleanTitle(display),
                            key = if (slash >= 0) pageTitle.substring(0, slash) else pageTitle,
                            section = if (slash >= 0) pageTitle.substring(slash + 1) else "",
                        ),
                    )
                }
                if (stories.isEmpty()) continue
                val chapter = Chapter(categoryName, activity ?: "", leaf, stories)
                categoryChapters.add(chapter)
                allChapters.add(chapter)
                allStories.addAll(stories)
            }
            if (categoryChapters.isNotEmpty()) {
                categories.add(Catalog.Category(categoryName, categoryChapters))
            }
        }

        if (allStories.size < 300) {
            throw IllegalStateException("剧情一览解析结果异常（${allStories.size} 条），已放弃更新")
        }

        return Catalog(
            categories = categories,
            chapters = allChapters,
            stories = allStories,
            generatedAt = LocalDate.now().toString(),
            source = "PRTS 剧情一览",
        )
    }

    private data class Cell(val tag: String, val attrs: String, val text: String, val html: String)

    private fun attr(attrs: String, name: String): String {
        val match = Regex("\\b" + name + "=\"([^\"]*)\"").find(attrs) ?: return ""
        return decodeEntities(match.groupValues[1])
    }

    private fun cleanTitle(title: String): String {
        val cleaned = title.replace(sectionSuffixPattern, "").trim()
        return cleaned.ifBlank { title }
    }

    private fun stripTags(source: String): String =
        decodeEntities(source.replace(tagPattern, " ")).replace(spacePattern, " ").trim()

    private fun decodeEntities(source: String): String {
        var out = source
        out = Regex("""&#x([0-9a-fA-F]+);""").replace(out) { m ->
            codepoint(m.groupValues[1].toInt(16))
        }
        out = Regex("""&#(\d+);""").replace(out) { m ->
            codepoint(m.groupValues[1].toInt())
        }
        return out
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'")
    }

    private fun codepoint(value: Int): String =
        runCatching { String(Character.toChars(value)) }.getOrDefault("")
}
