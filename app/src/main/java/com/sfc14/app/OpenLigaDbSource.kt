package com.sfc14.app

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import java.security.MessageDigest

data class OpenLigaLeague(
    val name: String,
    val shortcut: String,
    val season: Int,
    val sportId: Int,
    val sportName: String
)


data class OpenLigaTeam(
    val id: Int,
    val name: String,
    val shortName: String?,
    val teamGroupName: String?
)

data class TeamHistorySummary(
    val teamName: String,
    val matches: Int,
    val goalsForPerMatch: Double,
    val goalsAgainstPerMatch: Double,
    val wins: Int,
    val draws: Int,
    val losses: Int,
    val sampleFrom: String?,
    val sampleTo: String?
)

/** Pre-kickoff-only summary. Team matching is exact after trimming/case folding. */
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
    private const val LEAGUE_CACHE_MS = 6 * 60 * 60 * 1000L
    private const val TEAM_CACHE_MS = 24 * 60 * 60 * 1000L
    private const val MATCH_CACHE_MS = 6 * 60 * 60 * 1000L
    private const val MAX_ATTEMPTS = 3

    private data class CachedJson(val savedAtMs: Long, val body: String)
    private val responseCache = ConcurrentHashMap<String, CachedJson>()
    @Volatile private var persistentCacheDirectory: File? = null

    /** Enables an app-private disk cache that survives process death. */
    fun configurePersistentCache(directory: File) {
        directory.mkdirs()
        require(directory.isDirectory) { "无法创建历史数据缓存目录" }
        persistentCacheDirectory = directory
    }

    private fun diskCacheFile(address: String): File? {
        val directory = persistentCacheDirectory ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(address.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory, "openligadb_$digest.json")
    }

    private fun writeDiskCache(file: File?, body: String) {
        if (file == null) return
        runCatching {
            val temporary = File(file.parentFile, file.name + ".tmp")
            temporary.writeText(body, Charsets.UTF_8)
            if (!temporary.renameTo(file)) {
                temporary.copyTo(file, overwrite = true)
                temporary.delete()
            }
        }
    }

    fun fetchAvailableLeagues(): List<OpenLigaLeague> {
        val array = JSONArray(getJson("$BASE/getavailableleagues", LEAGUE_CACHE_MS))
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val shortcut = item.optString("leagueShortcut").trim()
                val name = item.optString("leagueName").trim()
                val season = item.optString("leagueSeason").toIntOrNull()
                    ?: item.optInt("leagueSeason", -1)
                val sport = item.optJSONObject("sport")
                val sportId = sport?.optInt("sportId", -1) ?: -1
                val sportName = sport?.optString("sportName").orEmpty()
                // SFC14 is association football: exclude ice hockey, handball,
                // darts, basketball, American football and test competitions.
                if (shortcut.isNotBlank() && name.isNotBlank() &&
                    season > 0 && sportId == 1
                ) {
                    add(OpenLigaLeague(name, shortcut, season, sportId, sportName))
                }
            }
        }.distinctBy { Triple(it.shortcut, it.season, it.name) }
    }

    /** Returns the provider's authoritative team catalogue for one league season. */
    fun fetchAvailableTeams(leagueShortcut: String, season: Int): List<OpenLigaTeam> {
        require(leagueShortcut.matches(Regex("[A-Za-z0-9_-]{1,20}"))) {
            "联赛代码格式无效"
        }
        require(season in 1990..2100) { "赛季年份无效" }
        val array = JSONArray(getJson("$BASE/getavailableteams/$leagueShortcut/$season", TEAM_CACHE_MS))
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optInt("teamId", -1)
                val name = item.optString("teamName").trim()
                if (id >= 0 && name.isNotBlank()) {
                    add(
                        OpenLigaTeam(
                            id = id,
                            name = name,
                            shortName = item.optString("shortName")
                                .takeIf { it.isNotBlank() && it != "null" },
                            teamGroupName = item.optString("teamGroupName")
                                .takeIf { it.isNotBlank() && it != "null" }
                        )
                    )
                }
            }
        }.distinctBy { it.id }
    }

    /** Exact-only resolver; returns null instead of guessing on ambiguous names. */
    fun resolveExactTeam(teams: List<OpenLigaTeam>, sourceName: String): OpenLigaTeam? {
        val key = sourceName.trim().lowercase()
        if (key.isBlank()) return null
        val matches = teams.filter {
            it.name.trim().lowercase() == key ||
                it.shortName?.trim()?.lowercase() == key
        }.distinctBy { it.id }
        return matches.singleOrNull()
    }

    fun fetchSeasonMatches(leagueShortcut: String, season: Int): List<OpenLigaMatch> {
        require(leagueShortcut.matches(Regex("[A-Za-z0-9_-]{1,20}"))) {
            "联赛代码格式无效"
        }
        require(season in 1990..2100) { "赛季年份无效" }
        val array = JSONArray(getJson("$BASE/getmatchdata/$leagueShortcut/$season", MATCH_CACHE_MS))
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
                        homeGoals = result.optInt("pointsTeam1", -1)
                            .takeIf { it >= 0 }
                        awayGoals = result.optInt("pointsTeam2", -1).takeIf { it >= 0 }
                    }
                }
                add(
                    OpenLigaMatch(
                        matchId = item.optInt("matchID", -1),
                        // The provider explicitly labels this field UTC.
                        // Append Z when its serialized value omits the offset.
                        dateTime = item.optString("matchDateTimeUTC")
                            .takeIf { it.matches(Regex("^20\\d{2}-.*")) }
                            ?.let { utc ->
                                if (utc.endsWith("Z", true) ||
                                    Regex("[+-]\\d{2}:?\\d{2}$").containsMatchIn(utc)
                                ) utc else "${utc.replace(' ', 'T')}Z"
                            }
                            ?: item.optString("matchDateTime")
                                .takeIf { it.isNotBlank() && it != "null" },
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


    /**
     * Summarizes a team's most recent completed matches strictly before cutoffIso.
     * cutoffIso must be an ISO-8601 timestamp comparable to provider matchDateTime.
     * Returns null if the provider has fewer than minMatches usable records.
     */
    fun summarizeTeam(
        matches: List<OpenLigaMatch>,
        teamName: String,
        cutoffIso: String,
        maxMatches: Int = 10,
        minMatches: Int = 5
    ): TeamHistorySummary? {
        require(teamName.isNotBlank())
        val cutoffInstant = MatchTime.parseInstant(cutoffIso)
            ?: throw IllegalArgumentException("开赛时间无法解析为统一时间")
        require(maxMatches >= minMatches && minMatches >= 1)

        val key = teamName.trim().lowercase()
        val history = matches.asSequence()
            .filter { it.finished && it.homeGoals != null && it.awayGoals != null }
            .filter { MatchTime.isStrictlyBefore(it.dateTime, cutoffIso) }
            .filter {
                it.homeTeam.trim().lowercase() == key ||
                    it.awayTeam.trim().lowercase() == key
            }
            .sortedByDescending { MatchTime.parseInstant(it.dateTime) }
            .take(maxMatches)
            .toList()

        if (history.size < minMatches) return null

        var goalsFor = 0
        var goalsAgainst = 0
        var wins = 0
        var draws = 0
        var losses = 0
        for (match in history) {
            val isHome = match.homeTeam.trim().lowercase() == key
            val scored = if (isHome) match.homeGoals!! else match.awayGoals!!
            val conceded = if (isHome) match.awayGoals!! else match.homeGoals!!
            goalsFor += scored
            goalsAgainst += conceded
            when {
                scored > conceded -> wins++
                scored == conceded -> draws++
                else -> losses++
            }
        }
        return TeamHistorySummary(
            teamName = teamName,
            matches = history.size,
            goalsForPerMatch = goalsFor.toDouble() / history.size,
            goalsAgainstPerMatch = goalsAgainst.toDouble() / history.size,
            wins = wins,
            draws = draws,
            losses = losses,
            sampleFrom = history.last().dateTime,
            sampleTo = history.first().dateTime
        )
    }

    /**
     * Process-local TTL cache reduces repeated provider traffic. Retries are
     * limited to transient network failures and HTTP 429/5xx responses.
     * An app-private disk cache is used as an offline fallback when configured.
     */
    private fun getJson(address: String, cacheTtlMs: Long): String {
        val now = System.currentTimeMillis()
        responseCache[address]?.let { cached ->
            if (now - cached.savedAtMs < cacheTtlMs) return cached.body
            responseCache.remove(address, cached)
        }
        val diskFile = diskCacheFile(address)
        val staleDiskBody = diskFile?.takeIf { it.isFile && it.length() > 0L }
            ?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }

        var lastError: Exception? = null
        for (attempt in 0 until MAX_ATTEMPTS) {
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
                if (code in 200..299) {
                    val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    responseCache[address] = CachedJson(System.currentTimeMillis(), body)
                    writeDiskCache(diskFile, body)
                    return body
                }
                val message = "OpenLigaDB 请求失败：HTTP $code"
                if (code !in listOf(429, 500, 502, 503, 504)) throw IllegalStateException(message)
                lastError = IOException(message)
                if (attempt < MAX_ATTEMPTS - 1) {
                    val retryAfter = connection.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(0, 4) ?: 0L
                    val backoff = (500L shl attempt).coerceAtMost(4000L)
                    Thread.sleep(maxOf(backoff, retryAfter * 1000L))
                }
            } catch (e: IOException) {
                lastError = e
                if (attempt < MAX_ATTEMPTS - 1) {
                    Thread.sleep(500L shl attempt)
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("OpenLigaDB 请求重试被中断", e)
            } finally {
                connection.disconnect()
            }
        }
        if (!staleDiskBody.isNullOrBlank()) {
            responseCache[address] = CachedJson(0L, staleDiskBody)
            return staleDiskBody
        }
        throw IOException("OpenLigaDB 多次请求失败", lastError)
    }
}
