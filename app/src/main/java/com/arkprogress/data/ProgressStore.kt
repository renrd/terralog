package com.arkprogress.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 本机进度存储。数据只写一个 JSON 文件，原子替换，便于导出/导入与备份。
 *
 * {
 *   "version": 1,
 *   "currentPageTitle": "CW-1 迷雾重重/BEG",
 *   "updatedAt": 1790000000000,
 *   "saves": [
 *     { "chapterKey": "孤星 · 支线", "pageTitle": "CW-1 迷雾重重/BEG", "lineIndex": 42, "updatedAt": 1790000000000 }
 *   ],
 *   "saveHistory": { "孤星 · 支线": [ { "pageTitle": "CW-1 迷雾重重/BEG", "lineIndex": 30, "updatedAt": 1789999999999 } ] },
 *   "entries": {
 *     "CW-1 迷雾重重/BEG": { "done": true, "lineIndex": 42, "updatedAt": 1790000000000 }
 *   }
 * }
 */
class ProgressStore(private val file: File) {

    data class Entry(val done: Boolean, val lineIndex: Int, val updatedAt: Long)

    /** 一条存档：按「章节/活动」去重，指向该章节里最近保存的剧情节点与行号。 */
    data class Save(
        val chapterKey: String,
        val pageTitle: String,
        val lineIndex: Int,
        val updatedAt: Long,
    )

    var currentPageTitle: String? = null
        private set

    private val entries = HashMap<String, Entry>()
    private val saves = ArrayList<Save>()

    /** 每个章节被覆盖前的旧存档，用于回退。 */
    private val saveHistory = HashMap<String, MutableList<Save>>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    init {
        load()
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    @Synchronized
    fun entry(pageTitle: String?): Entry? = pageTitle?.let { entries[it] }

    @Synchronized
    fun isDone(pageTitle: String): Boolean = entries[pageTitle]?.done == true

    @Synchronized
    fun doneCount(): Int = entries.values.count { it.done }

    @Synchronized
    fun setCurrent(pageTitle: String?) {
        if (currentPageTitle == pageTitle) return
        currentPageTitle = pageTitle
        persist()
    }

    /**
     * 保存当前剧情位置到所属章节/活动。
     * 同一章节已有存档则覆盖，不同章节则新增一条；覆盖前会把旧档压入回退历史。
     */
    @Synchronized
    fun save(chapterKey: String, pageTitle: String, lineIndex: Int) {
        val existing = saves.firstOrNull { it.chapterKey == chapterKey }
        if (existing != null && (existing.pageTitle != pageTitle || existing.lineIndex != lineIndex)) {
            val history = saveHistory.getOrPut(chapterKey) { ArrayList() }
            history.add(existing)
            if (history.size > MAX_HISTORY) history.removeAt(0)
        }
        saves.removeAll { it.chapterKey == chapterKey }
        saves.add(0, Save(chapterKey, pageTitle, lineIndex.coerceAtLeast(0), now()))
        persist()
    }

    @Synchronized
    fun saves(): List<Save> = saves.toList()

    @Synchronized
    fun saveFor(chapterKey: String): Save? = saves.firstOrNull { it.chapterKey == chapterKey }

    @Synchronized
    fun canUndoSave(chapterKey: String): Boolean = saveHistory[chapterKey]?.isNotEmpty() == true

    /**
     * 回退到该章节上一次的存档（允许往回存档）。
     * 同时把当前剧情和行号恢复到旧位置，方便继续看或重新存档。
     */
    @Synchronized
    fun undoSave(chapterKey: String): Save? {
        val history = saveHistory[chapterKey] ?: return null
        val previous = history.removeLastOrNull() ?: return null
        saves.removeAll { it.chapterKey == chapterKey }
        saves.add(0, previous)
        currentPageTitle = previous.pageTitle
        val oldEntry = entries[previous.pageTitle]
        entries[previous.pageTitle] = Entry(oldEntry?.done ?: false, previous.lineIndex, now())
        persist()
        return previous
    }

    /** 只删除存档槽位，不清除该节点的已看/行号记录。 */
    @Synchronized
    fun removeSave(chapterKey: String) {
        val removed = saves.removeAll { it.chapterKey == chapterKey }
        saveHistory.remove(chapterKey)
        if (removed) persist()
    }

    @Synchronized
    fun setDone(pageTitle: String, done: Boolean) {
        val old = entries[pageTitle]
        entries[pageTitle] = Entry(done, old?.lineIndex ?: 0, now())
        persist()
    }

    @Synchronized
    fun toggleDone(pageTitle: String): Boolean {
        val next = !(entries[pageTitle]?.done ?: false)
        val old = entries[pageTitle]
        entries[pageTitle] = Entry(next, old?.lineIndex ?: 0, now())
        persist()
        return next
    }

    @Synchronized
    fun stepLine(pageTitle: String, delta: Int) {
        val old = entries[pageTitle]
        val line = ((old?.lineIndex ?: 0) + delta).coerceAtLeast(0)
        entries[pageTitle] = Entry(old?.done ?: false, line, now())
        persist()
    }

    @Synchronized
    fun setLine(pageTitle: String, lineIndex: Int) {
        val old = entries[pageTitle]
        entries[pageTitle] = Entry(old?.done ?: false, lineIndex.coerceAtLeast(0), now())
        persist()
    }

    @Synchronized
    fun toJson(): JSONObject {
        val root = JSONObject()
        root.put("version", 1)
        root.put("currentPageTitle", currentPageTitle ?: JSONObject.NULL)
        root.put("updatedAt", now())
        root.put("saves", JSONArray().apply {
            for (save in saves) put(saveJson(save))
        })
        val historyJson = JSONObject()
        for ((chapterKey, history) in saveHistory) {
            historyJson.put(chapterKey, JSONArray().apply { history.forEach { put(saveJson(it, withChapter = false)) } })
        }
        root.put("saveHistory", historyJson)
        val jsonEntries = JSONObject()
        for ((key, value) in entries) {
            jsonEntries.put(
                key,
                JSONObject()
                    .put("done", value.done)
                    .put("lineIndex", value.lineIndex)
                    .put("updatedAt", value.updatedAt),
            )
        }
        root.put("entries", jsonEntries)
        return root
    }

    /** 用导入的数据整体替换当前进度；校验失败时抛异常且不改动现有数据。 */
    @Synchronized
    fun replaceAll(root: JSONObject) {
        val version = root.optInt("version", 0)
        if (version != 1) throw IllegalArgumentException("不支持的进度文件版本：$version")
        val jsonEntries = root.optJSONObject("entries")
            ?: throw IllegalArgumentException("进度文件缺少 entries")

        val parsed = HashMap<String, Entry>()
        val keys = jsonEntries.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val obj = jsonEntries.optJSONObject(key) ?: continue
            parsed[key] = Entry(
                done = obj.optBoolean("done", false),
                lineIndex = obj.optInt("lineIndex", 0).coerceAtLeast(0),
                updatedAt = obj.optLong("updatedAt", 0L),
            )
        }

        entries.clear()
        entries.putAll(parsed)
        val current = root.optString("currentPageTitle", "")
        currentPageTitle = current.takeIf { it.isNotBlank() }

        saves.clear()
        saveHistory.clear()
        val savesArray = root.optJSONArray("saves")
        if (savesArray != null) {
            for (i in 0 until savesArray.length()) {
                val obj = savesArray.optJSONObject(i) ?: continue
                val save = parseSave(obj) ?: continue
                if (saves.any { it.chapterKey == save.chapterKey }) continue
                saves.add(save)
            }
        }
        val historyJson = root.optJSONObject("saveHistory")
        if (historyJson != null) {
            val chapters = historyJson.keys()
            while (chapters.hasNext()) {
                val chapterKey = chapters.next()
                val array = historyJson.optJSONArray(chapterKey) ?: continue
                val history = ArrayList<Save>()
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val save = parseSave(obj, chapterKeyOverride = chapterKey) ?: continue
                    history.add(save)
                }
                if (history.isNotEmpty()) saveHistory[chapterKey] = history
            }
        }
        persist()
    }

    private fun saveJson(save: Save, withChapter: Boolean = true): JSONObject = JSONObject().apply {
        if (withChapter) put("chapterKey", save.chapterKey)
        put("pageTitle", save.pageTitle)
        put("lineIndex", save.lineIndex)
        put("updatedAt", save.updatedAt)
    }

    private fun parseSave(obj: JSONObject, chapterKeyOverride: String? = null): Save? {
        val chapterKey = chapterKeyOverride ?: obj.optString("chapterKey", "")
        val pageTitle = obj.optString("pageTitle", "")
        if (chapterKey.isBlank() || pageTitle.isBlank()) return null
        return Save(
            chapterKey = chapterKey,
            pageTitle = pageTitle,
            lineIndex = obj.optInt("lineIndex", 0).coerceAtLeast(0),
            updatedAt = obj.optLong("updatedAt", 0L),
        )
    }

    private fun now(): Long = System.currentTimeMillis()

    private fun persist() {
        save()
        listeners.forEach { runCatching { it() } }
    }

    private fun save() {
        val payload = toJson().toString()
        val parent = file.parentFile
        parent?.mkdirs()
        val tmp = File(parent, file.name + ".tmp")
        tmp.writeText(payload)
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
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText())
            val current = root.optString("currentPageTitle", "")
            currentPageTitle = current.takeIf { it.isNotBlank() }

            val savesArray = root.optJSONArray("saves")
            if (savesArray != null) {
                for (i in 0 until savesArray.length()) {
                    val obj = savesArray.optJSONObject(i) ?: continue
                    val save = parseSave(obj) ?: continue
                    if (saves.any { it.chapterKey == save.chapterKey }) continue
                    saves.add(save)
                }
            }

            val historyJson = root.optJSONObject("saveHistory")
            if (historyJson != null) {
                val chapters = historyJson.keys()
                while (chapters.hasNext()) {
                    val chapterKey = chapters.next()
                    val array = historyJson.optJSONArray(chapterKey) ?: continue
                    val history = ArrayList<Save>()
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        val save = parseSave(obj, chapterKeyOverride = chapterKey) ?: continue
                        history.add(save)
                    }
                    if (history.isNotEmpty()) saveHistory[chapterKey] = history
                }
            }

            val jsonEntries = root.optJSONObject("entries") ?: return
            val keys = jsonEntries.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = jsonEntries.optJSONObject(key) ?: continue
                entries[key] = Entry(
                    done = obj.optBoolean("done", false),
                    lineIndex = obj.optInt("lineIndex", 0).coerceAtLeast(0),
                    updatedAt = obj.optLong("updatedAt", 0L),
                )
            }
        } catch (_: Exception) {
            // 文件损坏：留一份备份，避免静默丢数据，然后从空进度开始。
            runCatching {
                val backup = File(file.parentFile, file.name + ".corrupt-" + System.currentTimeMillis())
                file.copyTo(backup, overwrite = true)
            }
            entries.clear()
            saves.clear()
            saveHistory.clear()
            currentPageTitle = null
        }
    }

    companion object {
        private const val MAX_HISTORY = 5
    }
}
