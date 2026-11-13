package com.sfc14.app

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Free, non-commercial CSV source adapter for oladeeayo/open-matchday.
 *
 * A successful download is saved locally so the last known dataset remains
 * available offline. Stale cache is used only when the network request fails.
 * The caller must still establish the competition and exact team identities;
 * this class never guesses team aliases.
 */
object OpenMatchdayCsvSource {
    private const val RAW_BASE_URL =
        "https://raw.githubusercontent.com/oladeeayo/open-matchday/master"
    private const val BASE_URL = "$RAW_BASE_URL/data"
    private const val INDEX_URL = "$RAW_BASE_URL/LEAGUE_INDEX.md"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val MAX_ATTEMPTS = 2

    private val calendarYearCountries = setOf("BRA", "ARG", "MEX", "USA", "JPN", "CHN")

    data class CompetitionFile(
        val folder: String,
        val seasonCode: String,
        val leagueName: String = folder,
        val country: String = ""
    )

    /**
     * Parses the public league index and returns only safe, supported folder
     * names. Calendar-year competitions use the current year; other leagues
     * use the football season spanning the current date.
     */
    fun parseCompetitionIndex(markdown: String): List<CompetitionFile> {
        val folderPattern = Regex("`([A-Z0-9]+_[A-Z0-9]+_[a-z0-9-]+)`")
        return markdown.lineSequence().mapNotNull { line ->
            val folder = folderPattern.find(line)?.groupValues?.getOrNull(1)
                ?: return@mapNotNull null
            val columns = line.split('|').map { it.trim() }
            val leagueName = columns.getOrNull(2)
                ?.takeIf { columns.size >= 6 && it.isNotBlank() }
                ?: folder
            val country = columns.getOrNull(3)
                ?.takeIf { columns.size >= 6 && it.isNotBlank() }
                .orEmpty()
            val code = folder.substringBefore('_')
            val today = java.time.LocalDate.now()
            val seasonStart = if (isCalendarYearCode(code)) today.year
                else if (today.monthValue >= 7) today.year else today.year - 1
            val season = if (isCalendarYearCode(code)) seasonStart.toString()
                else "${(seasonStart % 100).toString().padStart(2, '0')}${((seasonStart + 1) % 100).toString().padStart(2, '0')}"
            CompetitionFile(folder, season, leagueName, country)
        }.distinctBy { it.folder }.toList()
    }

    /** Downloads and caches the public competition index for automatic discovery. */
    fun fetchCompetitionIndex(cacheDirectory: File): List<CompetitionFile> {
        val cacheFile = File(cacheDirectory, "open_matchday_league_index.md")
        // The league index is static metadata, not live match information.
        // Reuse a valid local copy for 24h instead of blocking every launch.
        val cachedIndex = cacheFile.takeIf {
            it.isFile && it.length() > 0L &&
                System.currentTimeMillis() - it.lastModified() < 24 * 60 * 60 * 1000L
        }
        val markdown = if (cachedIndex != null) {
            cachedIndex.readText(Charsets.UTF_8)
        } else try {
            download(INDEX_URL).also { body ->
                cacheDirectory.mkdirs()
                val temporary = File(cacheDirectory, cacheFile.name + ".tmp")
                temporary.writeText(body, Charsets.UTF_8)
                if (!temporary.renameTo(cacheFile)) {
                    temporary.copyTo(cacheFile, overwrite = true)
                    temporary.delete()
                }
            }
        } catch (error: Exception) {
            if (cacheFile.isFile && cacheFile.length() > 0L) {
                cacheFile.readText(Charsets.UTF_8)
            } else {
                // An unavailable optional league index must not block the
                // official fixture's market/sparse-history prediction path.
                return emptyList()
            }
        }
        return parseCompetitionIndex(markdown)
    }

    /**
     * Fetches one competition's finished results. A stale local CSV is a
     * deliberate offline fallback, never mixed with a fresh response.
     */
    fun fetchResults(
        cacheDirectory: File,
        folder: String,
        seasonCode: String
    ): List<OpenLigaMatch> {
        require(folder.matches(Regex("[A-Z0-9]+_[A-Z0-9]+_[a-z0-9-]+"))) {
            "赛事目录名称无效"
        }
        require(seasonCode.matches(Regex("(?:20\\d{2}|\\d{4})"))) {
            "赛事赛季代码格式无效"
        }
        val cacheFile = File(cacheDirectory, "open_matchday_${folder}_${seasonCode}.csv")
        val address = "$BASE_URL/$folder/results_$seasonCode.csv"

        val csv = try {
            download(address).also { body ->
                cacheDirectory.mkdirs()
                val temporary = File(cacheDirectory, cacheFile.name + ".tmp")
                temporary.writeText(body, Charsets.UTF_8)
                if (!temporary.renameTo(cacheFile)) {
                    temporary.copyTo(cacheFile, overwrite = true)
                    temporary.delete()
                }
            }
        } catch (error: Exception) {
            if (cacheFile.isFile && cacheFile.length() > 0L) {
                cacheFile.readText(Charsets.UTF_8)
            } else {
                throw IOException(
                    "赛事数据获取失败，且没有可用离线缓存：$folder/$seasonCode",
                    error
                )
            }
        }

        val leagueLabel = "$folder ($seasonCode)"
        val seasonStartYear = seasonStartYear(seasonCode)
        return OpenMatchdayCsvParser.parseResults(csv, leagueLabel, seasonStartYear)
    }

    /**
     * Loads the current season plus up to [seasonsBack] prior seasons.
     * Missing older files are skipped; all returned records retain unique IDs.
     */
    fun fetchHistoricalResults(
        cacheDirectory: File,
        folder: String,
        currentSeasonCode: String,
        seasonsBack: Int = 3
    ): List<OpenLigaMatch> {
        require(seasonsBack in 0..8)
        val codes = buildList {
            add(currentSeasonCode)
            var year = seasonStartYear(currentSeasonCode)
            repeat(seasonsBack) {
                year -= 1
                add(if (isCalendarYearCode(folder.substringBefore('_'))) {
                    year.toString()
                } else {
                    "${(year % 100).toString().padStart(2, '0')}${((year + 1) % 100).toString().padStart(2, '0')}"
                })
            }
        }.distinct()
        return codes.flatMap { code ->
            runCatching { fetchResults(cacheDirectory, folder, code) }
                .getOrDefault(emptyList())
                .map { match ->
                    match.copy(matchId = "${code}_${match.matchId}".hashCode())
                }
        }.distinctBy { it.matchId }
    }

    private fun isCalendarYearCode(code: String): Boolean =
        calendarYearCountries.any { code.startsWith(it) }

    private fun seasonStartYear(code: String): Int {
        if (code.matches(Regex("20\\d{2}"))) return code.toInt()
        require(code.matches(Regex("\\d{4}"))) { "赛季代码无效：$code" }
        return 2000 + code.substring(0, 2).toInt()
    }

    private fun download(address: String): String {
        var lastError: Exception? = null
        for (attempt in 0 until MAX_ATTEMPTS) {
            val connection = (URL(address).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "text/csv")
                setRequestProperty("User-Agent", "SFC14-Android/1.0")
            }
            try {
                val code = connection.responseCode
                if (code in 200..299) {
                    return connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                        it.readText()
                    }
                }
                if (code == 404) {
                    throw IllegalStateException("免费数据源暂无该赛事赛季文件（HTTP 404）")
                }
                if (code !in setOf(429, 500, 502, 503, 504)) {
                    throw IllegalStateException("免费数据源返回 HTTP $code")
                }
                lastError = IOException("免费数据源暂时不可用：HTTP $code")
                if (attempt < MAX_ATTEMPTS - 1) {
                    val retryAfter = connection.getHeaderField("Retry-After")
                        ?.toLongOrNull()?.coerceIn(0, 4) ?: 0L
                    Thread.sleep(maxOf(500L shl attempt, retryAfter * 1000L))
                }
            } catch (error: IOException) {
                lastError = error
                if (attempt == MAX_ATTEMPTS - 1) throw error
                Thread.sleep(500L shl attempt)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("下载被中断", error)
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("免费赛事数据连续请求失败", lastError)
    }
}
