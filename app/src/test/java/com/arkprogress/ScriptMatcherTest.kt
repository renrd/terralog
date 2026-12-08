package com.arkprogress

import com.arkprogress.data.ScriptParser
import com.arkprogress.data.TextMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ScriptMatcherTest {

    private val html = """
        <html><body>
        <pre class="hidden" id="datas_txt">[HEADER(key=&quot;title_test&quot;, is_skippable=true)]
        [Blocker(a=0, r=0, g=0, b=0, fadetime=2, block=true)]
        这些星辰自古以来就在泰拉的天顶闪耀。
        [dialog]
        [name=&quot;克丽斯腾&quot;]6152.31米，这就是泰拉天空的高度。
        [name=&quot;娜斯提&quot;]所以，才会有几百年前乌萨斯诗人那首蹩脚的诗。
        [name=&quot;克丽斯腾&quot;]“星荚”。
        </pre>
        </body></html>
    """.trimIndent()

    @Test
    fun parsesScriptLinesAndSkipsDirectives() {
        val lines = ScriptParser.parse(html)
        assertEquals(4, lines.size)
        assertEquals(1, lines[0].index)
        assertEquals("", lines[0].speaker)
        assertEquals("这些星辰自古以来就在泰拉的天顶闪耀。", lines[0].text)
        assertEquals("克丽斯腾", lines[1].speaker)
        assertEquals("6152.31米，这就是泰拉天空的高度。", lines[1].text)
    }

    @Test
    fun normalizesPunctuationAndSpaces() {
        assertEquals("615231米这就是泰拉天空的高度", TextMatcher.normalize("6152.31 米，这就是泰拉天空的高度。"))
    }

    @Test
    fun matchesPartialOcrTextToLine() {
        val lines = ScriptParser.parse(html)
        val match = TextMatcher.match("6152.31米 这就是泰拉天空的高度", lines)
        assertNotNull(match)
        assertEquals(2, match!!.line.index)
        assert(match.score > 0.75)
    }

    @Test
    fun rejectsShortOrNoisyText() {
        val lines = ScriptParser.parse(html)
        assertNull(TextMatcher.match("米", lines))
        assertNull(TextMatcher.match("完全无关的一串文字内容", lines))
    }

    @Test
    fun exactLineWinsButSharedPrefixIsRejected() {
        val lines = ScriptParser.parse(
            """
            <pre id="datas_txt">
            [name=&quot;甲&quot;]今天天气很好，我们去外面走走吧。
            [name=&quot;乙&quot;]今天天气很好，我们去外面看看吧。
            </pre>
            """.trimIndent(),
        )
        // 完整一句完全一致：即使有近似句也应命中
        val exact = TextMatcher.match("今天天气很好，我们去外面走走吧", lines)
        assertNotNull(exact)
        assertEquals(1, exact!!.line.index)

        // 只截到两句共同的前缀：无法区分，宁可不更新行号
        assertNull(TextMatcher.match("今天天气很好", lines))
    }
}
