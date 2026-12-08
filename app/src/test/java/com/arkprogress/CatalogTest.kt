package com.arkprogress

import com.arkprogress.data.Catalog
import com.arkprogress.data.Sections
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogTest {

    private val json = """
        {
          "version": 1,
          "generatedAt": "2026-12-05",
          "source": "test",
          "categories": [
            {
              "name": "主线剧情一览",
              "chapters": [
                {
                  "activity": "黑暗时代·上",
                  "name": "主线",
                  "stories": [
                    {"pageTitle": "0-1 坍塌/BEG", "title": "0-1 坍塌", "key": "0-1 坍塌", "section": "BEG"},
                    {"pageTitle": "0-1 坍塌/END", "title": "0-1 坍塌", "key": "0-1 坍塌", "section": "END"},
                    {"pageTitle": "0-2 守卫/BEG", "title": "0-2 守卫", "key": "0-2 守卫", "section": "BEG"}
                  ]
                }
              ]
            },
            {
              "name": "活动剧情一览",
              "chapters": [
                {
                  "activity": "孤星",
                  "name": "支线",
                  "stories": [
                    {"pageTitle": "CW-ST-1 阴云密布/NBT", "title": "CW-ST-1 阴云密布", "key": "CW-ST-1 阴云密布", "section": "NBT"},
                    {"pageTitle": "CW-1 迷雾重重/BEG", "title": "CW-1 迷雾重重", "key": "CW-1 迷雾重重", "section": "BEG"},
                    {"pageTitle": "CW-1 迷雾重重/END", "title": "CW-1 迷雾重重", "key": "CW-1 迷雾重重", "section": "END"}
                  ]
                }
              ]
            }
          ]
        }
    """.trimIndent()

    private fun catalog(): Catalog = Catalog.parse(JSONObject(json))

    @Test
    fun parsesCategoriesAndStories() {
        val catalog = catalog()
        assertEquals(2, catalog.categories.size)
        assertEquals(2, catalog.chapters.size)
        assertEquals(6, catalog.size)
        assertEquals("黑暗时代·上 · 主线", catalog.chapterOf(catalog.stories.first()).label)
        assertEquals("孤星 · 支线", catalog.chapterOf(catalog.stories.last()).label)
        assertEquals("2026-12-05", catalog.generatedAt)
        assertFalse(catalog.chapters.any { it.stories.isEmpty() })
    }

    @Test
    fun groupsStageSectionsInOrder() {
        val catalog = catalog()
        val story = catalog.story("0-1 坍塌/BEG")!!
        val stage = catalog.stageOf(story)
        assertEquals("0-1 坍塌", stage.title)
        assertEquals(2, stage.stories.size)
        assertEquals("BEG", stage.stories[0].section)
        assertEquals("END", stage.stories[1].section)
        assertEquals("行动前", stage.stories[0].sectionLabel)
    }

    @Test
    fun nextUnreadWalksForwardAndStopsAtEnd() {
        val catalog = catalog()
        val done = mutableSetOf<String>()

        assertEquals("0-1 坍塌/BEG", catalog.nextUnread(null) { it in done }!!.pageTitle)

        done += "0-1 坍塌/BEG"
        assertEquals("0-1 坍塌/END", catalog.nextUnread(catalog.story("0-1 坍塌/BEG")) { it in done }!!.pageTitle)

        done += catalog.stories.map { it.pageTitle }
        assertNull(catalog.nextUnread(catalog.story("CW-1 迷雾重重/END")) { it in done })
        assertEquals(6, catalog.readCount { it in done })
    }

    @Test
    fun parseRejectsMissingCategories() {
        val error = runCatching { Catalog.parse(JSONObject("{}")) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun sectionLabelsCoverGameKinds() {
        assertEquals("行动前", Sections.label("BEG"))
        assertEquals("行动后", Sections.label("END"))
        assertEquals("剧情", Sections.label("NBT"))
        assertEquals("序曲", Sections.label("ENTRY"))
        assertEquals("行动后 · SP1", Sections.label("END/SP1"))
        assertEquals("剧情", Sections.label(""))
    }
}
