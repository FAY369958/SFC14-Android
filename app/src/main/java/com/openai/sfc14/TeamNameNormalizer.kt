package com.openai.sfc14

/**
 * Normalises team name strings so that data from different sources can be
 * cross-referenced despite variations like:
 *  - 上海申花 vs 上海申花队 vs Shanghai Shenhua vs SH Shenhua
 *  - 北京国安 vs 北京中赫国安 vs Beijing Guoan
 *  - 广州恒大 vs 广州恒大淘宝 vs 广州队
 *
 * This is intentionally conservative: we never invent a canonical name, only
 * strip noise characters and unify well-known suffixes/abbreviations.
 */
object TeamNameNormalizer {
    private val noisePatterns = listOf(
        Regex("""\s*$\s*"""),          // trailing spaces
        Regex("""^[\s·•\-]+|\s+$"""),  // outer decoration
        Regex("""[（(].*?[）)]"""),    // parenthetical notes
    )

    /**
     * Prefix brand words that sit between a city name and the club identity.
     * Order matters: longest match first to avoid partial replacement.
     * E.g. "北京中赫国安" → strip "中赫" → "北京国安".
     */
    private val brandWords = listOf(
        "中赫", "淘宝", "恒大淘宝", "恒大", "广汽",
        "华夏幸福", "河北华夏幸福",
        "绿地申花", "苏宁", "鲁能泰山", "鲁能",
        "泰达权健", "权健", "泰达",
        "当代力帆", "力帆", "建业", "亚泰",
        "黄海", "永昌", "卓尔", "队徽",
    )

    private val suffixStripes = listOf(
        Regex("""足球俱乐部$"""),
        Regex("""足球会$"""),
        Regex("""俱乐部$"""),
        Regex("""FC$"""),
        Regex("""F\.C\.$"""),
        Regex("""SC$"""),
        Regex("""United$"""),
        Regex("""City$"""),
        Regex("""男足$"""),
        Regex("""女足$"""),
    )
    private val teamSuffix = Regex("""队$""")

    /** Lowercase trimmed canonical-ish name. */
    fun normalize(raw: String): String {
        var s = raw.trim().lowercase()
        noisePatterns.forEach { s = s.replace(it, "") }

        // Strip known brand words (longest first). Track whether any brand was removed.
        var brandStripped = false
        brandWords.sortedByDescending { it.length }.forEach { brand ->
            val before = s
            s = s.replace(brand, "")
            if (s != before) brandStripped = true
        }

        suffixStripes.forEach { s = s.replace(it, "") }

        // Only strip trailing "队" if no brand was removed.
        // Rationale: "广州恒大淘宝队" → brand stripped → "广州队" (keep).
        //            "上海申花队"  → no brand → strip → "上海申花".
        if (!brandStripped) {
            s = s.replace(teamSuffix, "")
        }

        s = s.trim()
        s = s.replace(Regex("""\s+"""), "")
        return s
    }

    /**
     * Return true when two name strings likely refer to the same club.
     * Uses both strict equality of normalised forms AND a fuzzy substring
     * check so "山东泰山" matches "山东泰山队".
     */
    fun looksLikeSameTeam(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isBlank() || nb.isBlank()) return false
        if (na == nb) return true
        if (na.length >= 2 && nb.length >= 2) {
            if (na.contains(nb) || nb.contains(na)) return true
        }
        return false
    }

    /** Pair of (主队名, 客队名) → pair of normalised strings. */
    fun normalisePair(home: String, away: String): Pair<String, String> =
        normalize(home) to normalize(away)
}
