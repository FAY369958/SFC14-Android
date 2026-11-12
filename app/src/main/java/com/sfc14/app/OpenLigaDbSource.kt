package com.sfc14.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class OpenLigaLeague(
    val name: String,
    val shortcut: String,
    val season: Int
)

data class OpenLigaMatch(
    val matchId: Int,
    val dateTime: String?,
    val leagueName: String?,
    val season: Int,
    val homeTeam: String,
    val awayTeam: String,
    val homeTeamId: Int?,
    val awayTeamId: Int?,
    val finished: Boolean,
    val homeGoals: Int?,
    val awayGoals: Int?
)

/**
 * Free community-maintained results source.
 *
 * This adapter deliberately returns raw provider records. It does not guess
 * Chinese-to-English team aliases or map an SFC fixture to a league. Those
 * mappings must be verified before a forecast can consume these records.
 */
object OpenLigaDbSource {
    private const val BASE = "https://api.openligadb.de"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    fun fetchAvailableLeagues(): List<OpenLigaLeague> {
        val array = JSONArray(getJson("$BASE/getavailableleagues"))
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val shortcut = item.optString("leagueShortcut").trim()
                val name = item.optString("leagueName").trim()
                val season = item.optString("leagueSeason").toIntOrNull()
                    ?: item.optInt("leagueSeason", -1)
                if (shortcut.isNotBlank() && name.isNotBlank() && season > 0) {
                    add(OpenLigaLeague(name, shortcut, season))
                }
            }
        }.distinctBy { Triple(it.shortcut, it.season, it.name) }
    }

    fun fetchSeasonMatches(leagueShortcut: String, season: Int): List<OpenLigaMatch> {
        require(leagueShortcut.matches(Regex("[A-Za-z0-9_-]{1,20}"))) {
            "联赛代码格式无效"
        }
        require(season in 1990..2100) { "赛季年份无效" }
        val array = JSONArray(getJson("$BASE/getmatchdata/$leagueShortcut/$season"))
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val team1 = item.optJSONObject("team1") ?: continue
                val team2 = item.optJSONObject("team2") ?: continue
                val results = item.optJSONArray("matchResults") ?: JSONArray()
                var homeGoals: Int? = null
                var awayGoals: Int? = null
                for (j in 0 until results.length()) {
                    val result = results.optJSONObject(j) ?: continue
                    // OpenLigaDB resultTypeID=2 denotes the full-time result.
                    if (result.optInt("resultTypeID", -1) == 2) {
                        homeGoals = result.optInt(" pointsTeam1", result.optInt("pointsTeam1", -1))
                            .takeIf { it >= 0 }
                        awayGoals = result.optInt("pointsTeam2", -1).takeIf { it >= 0 }
                    }
                }
                add(
                    OpenLigaMatch(
                        matchId = item.optInt("matchID", -1),
                        dateTime = item.optString("matchDateTime").takeIf { it.isNotBlank() && it != "null" },
                        leagueName = item.optString("leagueName").takeIf { it.isNotBlank() && it != "null" },
                        season = item.optInt("leagueSeason", season),
                        homeTeam = team1.optString("teamName"),
                        awayTeam = team2.optString("teamName"),
                        homeTeamId = team1.optInt("teamId", -1).takeIf { it >= 0 },
                        awayTeamId = team2.optInt("teamId", -1).takeIf { it >= 0 },
                        finished = item.optBoolean("matchIsFinished", false),
                        homeGoals = homeGoals,
                        awayGoals = awayGoals
                    )
                )
            }
        }
    }

    private fun getJson(address: String): String {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "SFC14-Android/1.0")
        }
        try {
            val code = connection.responseCode
            require(code in 200..299) { "OpenLigaDB 请求失败：HTTP $code" }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
