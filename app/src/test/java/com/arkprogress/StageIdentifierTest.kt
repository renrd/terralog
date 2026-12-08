package com.arkprogress

import com.arkprogress.data.Catalog
import com.arkprogress.data.StageIdentifier
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StageIdentifierTest {

    private val json = """
        {
          "version": 1,
          "categories": [
            {
              "name": "活动剧情一览",
              "chapters": [
                {
                  "activity": "星星不愿入睡",
                  "name": "支线",
                  "stories": [
                    {"pageTitle": "DS-ST-1 童话伊始/NBT", "title": "DS-ST-1 童话伊始", "key": "DS-ST-1 童话伊始", "section": "NBT"},
                    {"pageTitle": "DS-1 小仙女/BEG", "title": "DS-1 小仙女", "key": "DS-1 小仙女", "section": "BEG"},
                    {"pageTitle": "DS-1 小仙女/END", "title": "DS-1 小仙女", "key": "DS-1 小仙女", "section": "END"},
                    {"pageTitle": "DS-2 藏宝屋/BEG", "title": "DS-2 藏宝屋", "key": "DS-2 藏宝屋", "section": "BEG"},
                    {"pageTitle": "DS-10 远方的花/BEG", "title": "DS-10 远方的花", "key": "DS-10 远方的花", "section": "BEG"}
                  ]
                },
                {
                  "activity": "黑暗时代·上",
                  "name": "主线",
                  "stories": [
                    {"pageTitle": "0-2 守卫/BEG", "title": "0-2 守卫", "key": "0-2 守卫", "section": "BEG"},
                    {"pageTitle": "0-2 守卫/END", "title": "0-2 守卫", "key": "0-2 守卫", "section": "END"}
                  ]
                }
              ]
            }
          ]
        }
    """.trimIndent()

    private fun catalog(): Catalog = Catalog.parse(JSONObject(json))

    @Test
    fun identifiesStageFromOperationHeader() {
        val match = StageIdentifier.identify(
            listOf("OPERATION DS-1", "小仙女", "剧情", "行动前", "行动后"),
            catalog(),
        )
        assertNotNull(match)
        assertEquals("DS-1 小仙女/BEG", match!!.pageTitle)
    }

    @Test
    fun prefersActionAfterWhenOnlyThatButtonShown() {
        val match = StageIdentifier.identify(
            listOf("OPERATION DS-1", "小仙女", "行动后"),
            catalog(),
        )
        assertNotNull(match)
        assertEquals("DS-1 小仙女/END", match!!.pageTitle)
    }

    @Test
    fun identifiesNumericStageCode() {
        val match = StageIdentifier.identify(
            listOf("0-2 守卫", "行动前", "开始行动"),
            catalog(),
        )
        assertNotNull(match)
        assertEquals("0-2 守卫/BEG", match!!.pageTitle)
    }

    @Test
    fun identifiesPureStoryStageWithMultiSegmentCode() {
        val match = StageIdentifier.identify(
            listOf("OPERATION DS-ST-1", "童话伊始", "剧情"),
            catalog(),
        )
        assertNotNull(match)
        assertEquals("DS-ST-1 童话伊始/NBT", match!!.pageTitle)
        assertEquals("NBT", match.section)
    }

    @Test
    fun identifiesStageByTitleWhenCodeIsUnreadable() {
        val match = StageIdentifier.identify(
            listOf("STORY", "童话伊始"),
            catalog(),
        )
        assertNotNull(match)
        assertEquals("DS-ST-1 童话伊始/NBT", match!!.pageTitle)
    }

    @Test
    fun doesNotUseTitleFallbackOnPlainDialogue() {
        assertNull(StageIdentifier.identify(listOf("传说很久以前", "童话伊始"), catalog()))
    }

    @Test
    fun toleratesOneVsCapitalIInCode() {
        val match = StageIdentifier.identify(
            listOf("OPERATION DS-ST-I", "童话伊始", "剧情"),
            catalog(),
        )
        assertNotNull(match)
        assertEquals("DS-ST-1 童话伊始/NBT", match!!.pageTitle)
    }

    @Test
    fun fallsBackToUniqueStageCodeWhenNameIsMisread() {
        val match = StageIdentifier.identify(
            listOf("OPERATION DS-1", "小仵女", "行动前"),
            catalog(),
        )
        assertNotNull(match)
        assertEquals("DS-1 小仙女/BEG", match!!.pageTitle)
    }

    @Test
    fun doesNotMatchLongerCodeWithSamePrefix() {
        val match = StageIdentifier.identify(
            listOf("OPERATION DS-10", "远方的花", "行动前"),
            catalog(),
        )
        assertNotNull(match)
        assertEquals("DS-10 远方的花/BEG", match!!.pageTitle)
    }

    @Test
    fun unknownOrAmbiguousTextReturnsNull() {
        assertNull(StageIdentifier.identify(listOf("今天天气不错", "行动前"), catalog()))
        assertNull(StageIdentifier.identify(listOf("OPERATION ZZ-9", "不存在的关卡"), catalog()))
    }
}
