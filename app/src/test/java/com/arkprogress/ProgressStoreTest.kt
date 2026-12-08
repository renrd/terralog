package com.arkprogress.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProgressStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun file(): File = temp.newFile()

    @Test
    fun persistsCurrentEntryAndLineAcrossRestart() {
        val file = file()
        val store = ProgressStore(file)
        store.setCurrent("CW-1 迷雾重重/BEG")
        store.setDone("CW-1 迷雾重重/BEG", true)
        store.stepLine("CW-1 迷雾重重/BEG", 3)

        val reloaded = ProgressStore(file)
        assertEquals("CW-1 迷雾重重/BEG", reloaded.currentPageTitle)
        val entry = reloaded.entry("CW-1 迷雾重重/BEG")!!
        assertTrue(entry.done)
        assertEquals(3, entry.lineIndex)
        assertTrue(reloaded.isDone("CW-1 迷雾重重/BEG"))
        assertEquals(1, reloaded.doneCount())
    }

    @Test
    fun togglingAndLineClamp() {
        val store = ProgressStore(file())
        store.stepLine("A/BEG", 1)
        store.stepLine("A/BEG", -5)
        assertEquals(0, store.entry("A/BEG")!!.lineIndex)

        assertTrue(store.toggleDone("A/BEG"))
        assertTrue(store.isDone("A/BEG"))
        assertFalse(store.toggleDone("A/BEG"))
        assertFalse(store.isDone("A/BEG"))
    }

    @Test
    fun replaceAllRestoresExportedJson() {
        val source = ProgressStore(file())
        source.setCurrent("A/BEG")
        source.setDone("A/BEG", true)
        source.setLine("A/BEG", 12)
        source.save("章节A", "A/BEG", 12)
        source.setCurrent("B/END")
        source.setLine("B/END", 5)
        source.save("章节B", "B/END", 5)
        val exported = source.toJson()

        val target = ProgressStore(file())
        target.replaceAll(exported)
        assertEquals("B/END", target.currentPageTitle)
        assertEquals(12, target.entry("A/BEG")!!.lineIndex)
        assertEquals(5, target.entry("B/END")!!.lineIndex)
        assertEquals(listOf("章节B", "章节A"), target.saves().map { it.chapterKey })
        assertEquals("A/BEG", target.saves()[1].pageTitle)
        assertEquals(12, target.saves()[1].lineIndex)
    }

    @Test
    fun saveOverwritesSameChapterAndAppendsDifferentOnes() {
        val file = file()
        val store = ProgressStore(file)

        store.setCurrent("A/BEG")
        store.setLine("A/BEG", 10)
        store.save("章节A", "A/BEG", 10)

        store.setCurrent("B/END")
        store.setLine("B/END", 3)
        store.save("章节B", "B/END", 3)

        // 同一章节再存档 → 覆盖，不新增
        store.setCurrent("C/BEG")
        store.save("章节A", "C/BEG", 0)

        assertEquals(listOf("章节A", "章节B"), store.saves().map { it.chapterKey })
        assertEquals("C/BEG", store.saves()[0].pageTitle)
        assertEquals(2, store.saves().size)

        // 被覆盖/移除的旧位置，其行号与已看记录仍保留
        assertEquals(10, store.entry("A/BEG")!!.lineIndex)
        assertEquals(3, store.entry("B/END")!!.lineIndex)

        val reloaded = ProgressStore(file)
        assertEquals(listOf("章节A", "章节B"), reloaded.saves().map { it.chapterKey })
        assertEquals(10, reloaded.entry("A/BEG")!!.lineIndex)

        reloaded.removeSave("章节B")
        assertEquals(1, reloaded.saves().size)
        // 只删存档槽，不清进度
        assertEquals(3, reloaded.entry("B/END")!!.lineIndex)
    }

    @Test
    fun undoSaveRestoresPreviousPositionAllowingBackward() {
        val file = file()
        val store = ProgressStore(file)
        store.setCurrent("A/BEG")
        store.setLine("A/BEG", 5)
        store.save("章节A", "A/BEG", 5)

        // 往回/往前都允许存档；覆盖前会把旧档留进历史
        store.setLine("A/BEG", 2)
        store.save("章节A", "A/BEG", 2)
        assertTrue(store.canUndoSave("章节A"))

        val restored = store.undoSave("章节A")
        assertNotNull(restored)
        assertEquals(5, restored!!.lineIndex)
        assertEquals(5, store.saves()[0].lineIndex)
        assertEquals(5, store.entry("A/BEG")!!.lineIndex)
        assertEquals("A/BEG", store.currentPageTitle)

        // 回退后持久化仍然有效
        val reloaded = ProgressStore(file)
        assertEquals(5, reloaded.saves()[0].lineIndex)
        assertFalse(reloaded.canUndoSave("章节A"))
    }

    @Test
    fun importRejectsBadVersionWithoutTouchingData() {
        val store = ProgressStore(file())
        store.setCurrent("A/BEG")
        store.setDone("A/BEG", true)

        val bad = JSONObject().put("version", 99).put("entries", JSONObject())
        val error = runCatching { store.replaceAll(bad) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(store.isDone("A/BEG"))
    }

    @Test
    fun corruptFileIsBackedUpAndReset() {
        val file = temp.newFile("progress.json")
        file.writeText("{not-json")
        val store = ProgressStore(file)
        assertNull(store.currentPageTitle)
        assertEquals(0, store.doneCount())
        val backups = file.parentFile!!.listFiles()?.filter { it.name.startsWith("progress.json.corrupt-") }.orEmpty()
        assertTrue(backups.isNotEmpty())
    }
}
