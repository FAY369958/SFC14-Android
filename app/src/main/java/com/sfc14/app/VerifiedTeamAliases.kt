package com.sfc14.app

/**
 * Applies only an explicitly verified official-name -> provider-name mapping.
 * No transliteration, substring, edit-distance or fuzzy matching is performed.
 */
object VerifiedTeamAliases {
    fun providerName(
        officialName: String,
        verifiedAliases: Map<String, String>
    ): String {
        require(officialName.isNotBlank()) { "官方球队名称不能为空" }
        val key = normalize(officialName)
        val matches = verifiedAliases.entries.filter { normalize(it.key) == key }
            .map { it.value.trim() }
            .distinct()
        require(matches.size <= 1) { "球队别名映射冲突：$officialName" }
        return matches.singleOrNull()?.also {
            require(it.isNotBlank()) { "球队别名映射目标不能为空" }
        } ?: officialName.trim()
    }

    private fun normalize(value: String): String =
        value.trim().lowercase().replace(Regex("\\s+"), " ")
}
