package com.arkprogress.data

import org.json.JSONObject
import java.io.InputStream

/** 一个剧情节点（对应 PRTS 上的一个页面，例如「CW-1 迷雾重重/BEG」）。 */
data class Story(
    val pageTitle: String,
    val title: String,
    val key: String,
    val section: String,
) {
    val sectionLabel: String get() = Sections.label(section)
}

/** 剧情一览中的一章：一个活动 / 一本书，例如「孤星 · 支线」。 */
data class Chapter(
    val category: String,
    val activity: String,
    val name: String,
    val stories: List<Story>,
) {
    val label: String
        get() = when {
            activity.isBlank() && name.isBlank() -> "未命名"
            activity.isBlank() || activity == name -> name
            name.isBlank() -> activity
            else -> "$activity · $name"
        }
}

/** 同一关卡的多个剧情节点（行动前 / 行动后 / 剧情）。 */
data class Stage(
    val key: String,
    val title: String,
    val stories: List<Story>,
) {
    val first: Story get() = stories.first()
}

/**
 * 内置离线剧情目录（assets/catalog.json）。
 * 顺序即 PRTS「剧情一览」的展示顺序，也用于「下一未读」的前进方向。
 */
class Catalog(
    val categories: List<Category>,
    val chapters: List<Chapter>,
    val stories: List<Story>,
    val generatedAt: String = "",
    val source: String = "",
) {
    data class Category(val name: String, val chapters: List<Chapter>)

    private val storyIndex = HashMap<String, Int>(stories.size)
    private val chapterIndex = HashMap<String, Int>(chapters.size)

    init {
        stories.forEachIndexed { i, s -> storyIndex[s.pageTitle] = i }
        chapters.forEachIndexed { ci, ch -> ch.stories.forEach { chapterIndex[it.pageTitle] = ci } }
    }

    val size: Int get() = stories.size

    fun story(pageTitle: String): Story? = storyIndex[pageTitle]?.let(stories::get)

    fun chapterOf(story: Story): Chapter = chapters[chapterIndex.getValue(story.pageTitle)]

    fun stageOf(story: Story): Stage {
        val chapter = chapterOf(story)
        val members = chapter.stories.filter { it.key == story.key }
        return Stage(story.key, members.firstOrNull()?.title ?: story.title, members)
    }

    fun positionOf(story: Story): Int = storyIndex[story.pageTitle] ?: -1

    /** 从 [after] 的下一条开始，找第一条未标记的剧情；到结尾返回 null。 */
    fun nextUnread(after: Story?, isDone: (String) -> Boolean): Story? {
        val start = if (after == null) 0 else positionOf(after) + 1
        if (start < 0) return null
        for (i in start until stories.size) {
            if (!isDone(stories[i].pageTitle)) return stories[i]
        }
        return null
    }

    fun readCount(isDone: (String) -> Boolean): Int = stories.count { isDone(it.pageTitle) }

    companion object {
        fun load(input: InputStream): Catalog =
            parse(JSONObject(input.readBytes().toString(Charsets.UTF_8)))

        fun parse(root: JSONObject): Catalog {
            val cats = ArrayList<Category>()
            val chapters = ArrayList<Chapter>()
            val stories = ArrayList<Story>()
            val catArray = root.optJSONArray("categories")
                ?: throw IllegalArgumentException("catalog.json 缺少 categories")

            for (ci in 0 until catArray.length()) {
                val catJson = catArray.getJSONObject(ci)
                val catName = catJson.optString("name", "")
                val catChapters = ArrayList<Chapter>()
                val chapterArray = catJson.optJSONArray("chapters") ?: continue

                for (hi in 0 until chapterArray.length()) {
                    val chJson = chapterArray.getJSONObject(hi)
                    val storyArray = chJson.optJSONArray("stories") ?: continue
                    val list = ArrayList<Story>(storyArray.length())
                    for (si in 0 until storyArray.length()) {
                        val o = storyArray.getJSONObject(si)
                        val pageTitle = o.optString("pageTitle")
                        if (pageTitle.isBlank()) continue
                        list.add(
                            Story(
                                pageTitle = pageTitle,
                                title = o.optString("title", pageTitle),
                                key = o.optString("key", pageTitle.substringBefore('/')),
                                section = o.optString("section", pageTitle.substringAfter('/', "")),
                            )
                        )
                    }
                    if (list.isEmpty()) continue
                    val chapter = Chapter(
                        category = catName,
                        activity = chJson.optString("activity", ""),
                        name = chJson.optString("name", ""),
                        stories = list,
                    )
                    catChapters.add(chapter)
                    chapters.add(chapter)
                    stories.addAll(list)
                }
                if (catChapters.isNotEmpty()) cats.add(Category(catName, catChapters))
            }
            return Catalog(
                categories = cats,
                chapters = chapters,
                stories = stories,
                generatedAt = root.optString("generatedAt", ""),
                source = root.optString("source", ""),
            )
        }
    }
}
