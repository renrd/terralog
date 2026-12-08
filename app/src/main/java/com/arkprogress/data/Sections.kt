package com.arkprogress.data

/**
 * 剧情节点类型 → 中文标签。
 * PRTS 页面以 `关卡名/BEG`、`关卡名/END`、`关卡名/NBT` 等形式组织剧情节点。
 */
object Sections {
    fun label(section: String): String {
        if (section.isEmpty()) return "剧情"
        return when {
            section == "BEG" -> "行动前"
            section == "END" -> "行动后"
            section == "NBT" -> "剧情"
            section == "ENTRY" -> "序曲"
            section.startsWith("BEG/") -> "行动前 · " + section.removePrefix("BEG/")
            section.startsWith("END/") -> "行动后 · " + section.removePrefix("END/")
            section.startsWith("NBT/") -> "剧情 · " + section.removePrefix("NBT/")
            else -> section
        }
    }
}
