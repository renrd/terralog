package com.arkprogress.data

/**
 * 从画面上的关卡标题反查剧情节点。
 *
 * 关卡界面通常有「OPERATION DS-1 / 小仙女」或「DS-ST-1 / 童话伊始」，
 * 再配合「行动前 / 行动后 / 剧情」按钮，就能在离线目录里定位到具体剧情节点。
 *
 * 代码匹配直接以目录里的关卡代码为准（`key` 的第一段），所以多段代码
 * 如 DS-ST-1、RO5-END-5、BD-ST1 都能认；不再用固定正则去猜代码。
 */
data class StageMatch(
    val pageTitle: String,
    val code: String,
    val title: String,
    val section: String,
    val score: Double,
)

object StageIdentifier {

    fun identify(ocrLines: List<String>, catalog: Catalog): StageMatch? {
        // OCR 常把连字符读成破折号/全角横线，统一成 ASCII 连字符再解析。
        val joined = ocrLines.joinToString(" ")
            .replace('—', '-')
            .replace('–', '-')
            .replace('－', '-')
            .replace('−', '-')
        if (joined.isBlank()) return null
        val normalizedJoined = TextMatcher.normalize(joined)
        val section = preferredSection(joined, catalog)

        // 1) 先按目录里的关卡代码匹配。代码唯一时，即使关卡名被 OCR 认错也能兜底。
        val matched = LinkedHashMap<String, Pair<List<Story>, Double>>()
        for (story in catalog.stories) {
            val code = story.key.substringBefore(' ').trim()
            if (code.length < 2) continue
            if (!codeMatches(joined, code)) continue
            val keyNorm = TextMatcher.normalize(story.key)
            val nameScore = when {
                keyNorm.length >= 3 && normalizedJoined.contains(keyNorm) -> 0.95
                else -> TextMatcher.score(TextMatcher.normalize(story.title), normalizedJoined)
            }
            val prev = matched[story.key]
            if (prev == null || nameScore > prev.second) {
                matched[story.key] = catalog.stories.filter { it.key == story.key } to nameScore
            }
        }
        if (matched.isNotEmpty()) {
            val singleKey = matched.size == 1
            var best: StageMatch? = null
            for ((key, entry) in matched) {
                val (members, nameScore) = entry
                if (nameScore < 0.6 && !singleKey) continue
                val preferred = members.firstOrNull { section == null || sectionOf(it.section) == section }
                    ?: members.first()
                val match = StageMatch(
                    pageTitle = preferred.pageTitle,
                    code = key.substringBefore(' '),
                    title = preferred.title,
                    section = preferred.section,
                    score = maxOf(nameScore, if (singleKey) 0.6 else 0.0),
                )
                if (best == null || match.score > best!!.score) best = match
            }
            if (best != null) return best
        }

        // 2) 看不到代码时，用关卡名兜底：只接受唯一匹配，避免同名关卡误判。
        return titleOnlyMatch(joined, normalizedJoined, catalog, section)
    }

    /** 代码按「完整一段」匹配，允许 OCR 把连字符读成其他横线或省略；1/I、0/O 视为同一字符。 */
    private fun codeMatches(joined: String, code: String): Boolean {
        val parts = code.split('-').filter { it.isNotBlank() }
        if (parts.isEmpty()) return false
        val escaped = parts.map { part ->
            buildString {
                for (ch in part) {
                    when (ch) {
                        '1' -> append("[1I]")
                        '0' -> append("[0O]")
                        else -> if (ch.isLetterOrDigit()) append(ch) else append(Regex.escape(ch.toString()))
                    }
                }
            }
        }
        return if (escaped.size == 1) {
            Regex("(?i)(?<![A-Za-z0-9])" + escaped[0] + "(?![A-Za-z0-9])")
                .containsMatchIn(joined)
        } else {
            val body = escaped.joinToString("""\s*[-—–－−]?\s*""")
            Regex("(?i)(?<![A-Za-z0-9])$body(?![A-Za-z0-9])").containsMatchIn(joined)
        }
    }

    /** 只有像关卡界面时才用名字兜底，避免把对白里提到的名字当成关卡名。 */
    private fun looksLikeStageScreen(joined: String): Boolean =
        joined.contains("OPERATION", ignoreCase = true) ||
            joined.contains("STORY", ignoreCase = true) ||
            joined.contains("行动前") ||
            joined.contains("行动后") ||
            joined.contains("剧情")

    private fun titleOnlyMatch(
        joined: String,
        normalizedJoined: String,
        catalog: Catalog,
        section: String?,
    ): StageMatch? {
        if (!looksLikeStageScreen(joined)) return null
        val byKey = LinkedHashMap<String, List<Story>>()
        for (story in catalog.stories) {
            // 目录里 title 形如「DS-ST-1 童话伊始」，名字兜底只比对代码后面的部分。
            val name = story.title.substringAfter(' ', story.title).ifBlank { story.title }
            val nameNorm = TextMatcher.normalize(name)
            if (nameNorm.length < 2) continue
            if (!normalizedJoined.contains(nameNorm)) continue
            byKey.getOrPut(story.key) { catalog.stories.filter { it.key == story.key } }
        }
        // 只接受唯一关卡名，避免「行动前/行动后」或同名活动误判。
        if (byKey.size != 1) return null
        val (key, members) = byKey.entries.first()
        val preferred = members.firstOrNull { section == null || sectionOf(it.section) == section }
            ?: members.first()
        return StageMatch(
            pageTitle = preferred.pageTitle,
            code = key.substringBefore(' '),
            title = preferred.title,
            section = preferred.section,
            score = 0.75,
        )
    }

    /** 行动前 / 行动后 / 剧情，按画面里出现的按钮判断；两个都出现时默认行动前。 */
    private fun preferredSection(joined: String, catalog: Catalog): String? {
        val hasBefore = joined.contains("行动前")
        val hasAfter = joined.contains("行动后")
        val hasStory = joined.contains("剧情")
        return when {
            hasBefore && hasAfter -> "BEG"
            hasAfter -> "END"
            hasBefore -> "BEG"
            hasStory && catalog.stories.any { sectionOf(it.section) == "NBT" } -> "NBT"
            else -> null
        }
    }

    private fun sectionOf(section: String): String = when {
        section.startsWith("BEG") -> "BEG"
        section.startsWith("END") -> "END"
        section.startsWith("NBT") -> "NBT"
        else -> section
    }
}
