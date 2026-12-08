package com.arkprogress

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.arkprogress.data.Chapter
import com.arkprogress.data.Story

/**
 * 内置剧情目录：按分类 → 章节 → 剧情节点的顺序浏览、搜索与选择当前位置。
 * 点击选择当前剧情；长按直接切换「已看 / 未看」。
 */
class CatalogActivity : AppCompatActivity() {

    private val app: App by lazy { App.of(this) }
    private val store get() = app.progress

    private lateinit var listView: ListView
    private lateinit var etSearch: EditText
    private lateinit var tvEmpty: TextView
    private lateinit var tvCount: TextView
    private lateinit var adapter: RowAdapter

    private val rows = ArrayList<Row>()
    private var query = ""

    private sealed class Row {
        data class Header(val title: String) : Row()
        data class ActivityRow(val chapter: Chapter) : Row()
        data class StoryRow(val story: Story, val chapter: Chapter) : Row()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_catalog)

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
        listView = findViewById(R.id.listView)
        etSearch = findViewById(R.id.etSearch)
        tvEmpty = findViewById(R.id.tvEmpty)
        tvCount = findViewById(R.id.tvCount)

        adapter = RowAdapter()
        listView.adapter = adapter
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                rebuild()
            }
        })

        rebuild()
        scrollToCurrent()
    }

    private fun rebuild() {
        rows.clear()
        val needle = query.trim()
        if (needle.isEmpty()) {
            for (category in app.catalog.categories) {
                rows.add(Row.Header(category.name))
                for (chapter in category.chapters) {
                    rows.add(Row.ActivityRow(chapter))
                    for (story in chapter.stories) rows.add(Row.StoryRow(story, chapter))
                }
            }
        } else {
            val lower = needle.lowercase()
            val matched = app.catalog.stories.filter { story ->
                val chapter = app.catalog.chapterOf(story)
                story.title.lowercase().contains(lower) ||
                    story.pageTitle.lowercase().contains(lower) ||
                    story.key.lowercase().contains(lower) ||
                    chapter.label.lowercase().contains(lower) ||
                    story.sectionLabel.lowercase().contains(lower)
            }
            rows.add(Row.Header("搜索结果 · ${matched.size} 条"))
            for (story in matched) rows.add(Row.StoryRow(story, app.catalog.chapterOf(story)))
        }
        adapter.notifyDataSetChanged()
        tvEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        updateCount()
    }

    private fun updateCount() {
        tvCount.text = "已看 ${store.doneCount()} / ${app.catalog.size}"
    }

    private fun scrollToCurrent() {
        val current = store.currentPageTitle ?: return
        val index = rows.indexOfFirst { it is Row.StoryRow && it.story.pageTitle == current }
        if (index >= 0) listView.setSelection((index - 4).coerceAtLeast(0))
    }

    private fun select(story: Story) {
        store.setCurrent(story.pageTitle)
        val chapter = app.catalog.chapterOf(story)
        Toast.makeText(
            this,
            "已切换到：${chapter.activity.ifBlank { chapter.name }} · ${story.title}",
            Toast.LENGTH_SHORT,
        ).show()
        finish()
    }

    private inner class RowAdapter : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 3

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Header -> 0
            is Row.ActivityRow -> 1
            is Row.StoryRow -> 2
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val inflater = LayoutInflater.from(this@CatalogActivity)
            return when (val row = rows[position]) {
                is Row.Header -> {
                    val view = convertView ?: inflater.inflate(R.layout.item_catalog_category, parent, false)
                    view.findViewById<TextView>(R.id.tvCategory).text = row.title
                    view
                }

                is Row.ActivityRow -> {
                    val view = convertView ?: inflater.inflate(R.layout.item_catalog_activity, parent, false)
                    val chapter = row.chapter
                    val done = chapter.stories.count { store.isDone(it.pageTitle) }
                    view.findViewById<TextView>(R.id.tvActivity).text =
                        chapter.activity.ifBlank { chapter.name }
                    view.findViewById<TextView>(R.id.tvActivitySub).text = buildString {
                        if (chapter.name.isNotBlank() && chapter.name != chapter.activity) {
                            append(chapter.name).append(" · ")
                        }
                        append("已看 ").append(done).append("/").append(chapter.stories.size)
                    }
                    view.setOnClickListener(null)
                    view
                }

                is Row.StoryRow -> {
                    val view = convertView ?: inflater.inflate(R.layout.item_catalog_story, parent, false)
                    val story = row.story
                    val done = store.isDone(story.pageTitle)
                    val entry = store.entry(story.pageTitle)
                    val current = store.currentPageTitle == story.pageTitle

                    val dot = view.findViewById<TextView>(R.id.tvDot)
                    dot.text = if (done) "●" else "○"
                    dot.setTextColor(if (done) 0xFF7FD1A0.toInt() else 0xFF98A2B3.toInt())

                    val title = view.findViewById<TextView>(R.id.tvStoryTitle)
                    title.text = story.title
                    title.setTextColor(if (current) 0xFFE8C470.toInt() else 0xFFF2F4F8.toInt())

                    val sub = view.findViewById<TextView>(R.id.tvStorySub)
                    sub.text = buildString {
                        append(story.sectionLabel)
                        if (done) append(" · 已看")
                        val line = entry?.lineIndex ?: 0
                        if (line > 0) append(" · 第 ").append(line).append(" 行")
                    }

                    val state = view.findViewById<TextView>(R.id.tvStoryState)
                    state.text = when {
                        current -> "当前"
                        done -> "已看"
                        else -> ""
                    }

                    view.setOnClickListener { select(story) }
                    view.setOnLongClickListener {
                        val now = store.toggleDone(story.pageTitle)
                        notifyDataSetChanged()
                        updateCount()
                        Toast.makeText(
                            this@CatalogActivity,
                            if (now) "已标记：${story.title}" else "已取消：${story.title}",
                            Toast.LENGTH_SHORT,
                        ).show()
                        true
                    }
                    view
                }
            }
        }
    }
}
