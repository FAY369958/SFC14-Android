package com.sfc14.app

/**
 * Adapter for the public open-matchday results CSV schema.
 *
 * CSV records are parsed with RFC-4180 quoting (including commas and doubled
 * quotes inside fields). Empty or malformed score cells remain unavailable;
 * they are never converted to zero. The caller supplies the verified league
 * and season because a CSV file's folder is the authoritative competition ID.
 */
object OpenMatchdayCsvParser {
    fun parseResults(
        csv: String,
        leagueName: String,
        season: Int
    ): List<OpenLigaMatch> {
        require(leagueName.isNotBlank()) { "联赛名称不能为空" }
        require(season in 1990..2100) { "赛季年份无效" }
        val rows = parseCsv(csv)
        require(rows.isNotEmpty()) { "CSV 文件为空" }
        val header = rows.first().map { it.trim().removePrefix("\uFEFF").lowercase() }
        val columns = listOf("date", "time", "home", "away", "ft_home", "ft_away")
        val indexes = columns.associateWith { name ->
            header.indexOf(name).also { require(it >= 0) { "CSV 缺少必要列：$name" } }
        }

        return rows.drop(1).mapIndexedNotNull { index, row ->
            fun cell(name: String): String = row.getOrNull(indexes.getValue(name))?.trim().orEmpty()
            val date = cell("date")
            val home = cell("home")
            val away = cell("away")
            if (date.isBlank() || home.isBlank() || away.isBlank()) return@mapIndexedNotNull null
            val homeGoals = cell("ft_home").toIntOrNull()?.takeIf { it >= 0 }
            val awayGoals = cell("ft_away").toIntOrNull()?.takeIf { it >= 0 }
            val time = cell("time")
            val dateTime = if (time.isNotBlank()) "${date}T$time" else date
            OpenLigaMatch(
                matchId = index + 1,
                dateTime = dateTime,
                leagueName = leagueName,
                season = season,
                homeTeam = home,
                awayTeam = away,
                homeTeamId = null,
                awayTeamId = null,
                finished = homeGoals != null && awayGoals != null,
                homeGoals = homeGoals,
                awayGoals = awayGoals
            )
        }
    }

    private fun parseCsv(input: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            when {
                quoted && ch == '"' && i + 1 < input.length && input[i + 1] == '"' -> {
                    field.append('"')
                    i++
                }
                ch == '"' -> quoted = !quoted
                ch == ',' && !quoted -> {
                    row.add(field.toString())
                    field.setLength(0)
                }
                (ch == '\n' || ch == '\r') && !quoted -> {
                    if (ch == '\r' && i + 1 < input.length && input[i + 1] == '\n') i++
                    row.add(field.toString())
                    field.setLength(0)
                    if (row.any { it.isNotEmpty() }) rows.add(row)
                    row = mutableListOf()
                }
                else -> field.append(ch)
            }
            i++
        }
        require(!quoted) { "CSV 引号未闭合" }
        row.add(field.toString())
        if (row.any { it.isNotEmpty() }) rows.add(row)
        return rows
    }
}
