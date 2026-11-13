package com.sfc14.app

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class OfficialHistoricalMatch(
    val issue: String,
    val matchNumber: Int,
    val league: String,
    val homeTeam: String,
    val awayTeam: String,
    val kickoff: String?,
    val homeGoals: Int?,
    val awayGoals: Int?,
    val result: String?
)

/**
 * Public historical SFC14 results endpoint. Pages are cached independently;
 * only completed matches with an explicit full-time score are emitted.
 */
object SportteryOfficialHistorySource {
    private const val BASE =
        "https://webapi.sporttery.cn/gateway/lottery/getHistoryPageListV1.qry"

    fun fetchHistoricalMatches(cacheDirectory: File, maxPeriods: Int = 500): List<OfficialHistoricalMatch> {
        require(maxPeriods in 1..500)
        val pageSize = 100
        val pageCount = ((maxPeriods + pageSize - 1) / pageSize).coerceAtMost(5)
        val output = mutableListOf<OfficialHistoricalMatch>()
        for (page in 1..pageCount) {
            val cache = File(cacheDirectory, "sporttery_history_page_$page.json")
            val freshCache = cache.takeIf {
                it.isFile && it.length() > 0L &&
                    System.currentTimeMillis() - it.lastModified() < 30 * 60 * 1000L
            }
            var body: String
            if (freshCache != null) {
                body = freshCache.readText(Charsets.UTF_8)
            } else {
                try {
                    body = request("$BASE?gameNo=90&provinceId=0&pageSize=$pageSize&isVerify=1&pageNo=$page")
                    save(cache, body)
                } catch (error: Exception) {
                    val stale = cache.takeIf { it.isFile && it.length() > 0L }
                    if (stale != null) {
                        body = stale.readText(Charsets.UTF_8)
                    } else if (output.isNotEmpty()) {
                        break
                    } else {
                        throw IllegalStateException(
                            "中国体彩网历史赛果第${page}页获取失败，且无缓存", error
                        )
                    }
                }
            }
            val pageRows = try {
                parsePage(body)
            } catch (error: Exception) {
                if (output.isNotEmpty()) break else throw error
            }
            if (pageRows.isEmpty()) break
            output += pageRows
            if (output.size >= maxPeriods * 14) break
        }
        return output.distinctBy { "${it.issue}_${it.matchNumber}" }
            .take(maxPeriods * 14)
    }

    fun parsePage(body: String): List<OfficialHistoricalMatch> {
        val root = JSONObject(body)
        require(root.optString("errorCode") == "0" || root.optBoolean("success")) {
            "官方历史接口返回错误：${root.optString("errorMsg", "未知错误")}"
        }
        val value = root.optJSONObject("value") ?: error("历史接口缺少value")
        val rounds = value.optJSONArray("list") ?: error("历史接口缺少list")
        val result = mutableListOf<OfficialHistoricalMatch>()
        for (i in 0 until rounds.length()) {
            val round = rounds.optJSONObject(i) ?: continue
            val issue = round.optString("lotteryDrawNum").trim()
            val matches = round.optJSONArray("matchList") ?: continue
            for (j in 0 until matches.length()) {
                val item = matches.optJSONObject(j) ?: continue
                val no = item.optInt("matchNum", -1)
                val home = item.optString("masterTeamAllName").trim()
                val away = item.optString("guestTeamAllName").trim()
                if (no !in 1..14 || home.isBlank() || away.isBlank()) continue
                val score = item.optString("czScore").trim()
                val parts = Regex("^(\\d+)\\s*[:：-]\\s*(\\d+)$").matchEntire(score)
                val hg = parts?.groupValues?.get(1)?.toIntOrNull()
                val ag = parts?.groupValues?.get(2)?.toIntOrNull()
                val resultCode = item.optString("result").trim().takeIf { it in setOf("3", "1", "0") }
                    ?: if (hg != null && ag != null) when {
                        hg > ag -> "3"
                        hg == ag -> "1"
                        else -> "0"
                    } else null
                result += OfficialHistoricalMatch(
                    issue = issue,
                    matchNumber = no,
                    league = item.optString("matchName").trim(),
                    homeTeam = home,
                    awayTeam = away,
                    kickoff = normalizeDate(item.optString("startTime")),
                    homeGoals = hg,
                    awayGoals = ag,
                    result = resultCode
                )
            }
        }
        return result
    }

    private fun normalizeDate(raw: String): String? {
        val s = raw.trim().replace('/', '-').replace(' ', 'T')
        if (s.isBlank() || s == "null") return null
        if (s.endsWith("Z", true) || Regex("[+-]\\d{2}:?\\d{2}$").containsMatchIn(s)) {
            return runCatching { java.time.OffsetDateTime.parse(s).toString() }.getOrNull()
        }
        val match = Regex("(20\\d{2})-(\\d{1,2})-(\\d{1,2})(?:T(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?").find(s)
            ?: return null
        val date = "${match.groupValues[1]}-${match.groupValues[2].padStart(2, '0')}-${match.groupValues[3].padStart(2, '0')}"
        val hour = match.groupValues[4]
        // Date-only history has no reliable kickoff time. Keep it date-only so
        // MatchTime rejects it from same-day pre-match features instead of
        // pretending it started at midnight.
        return if (hour.isBlank()) date else
            "${date}T${hour.padStart(2, '0')}:${match.groupValues[5]}:${match.groupValues[6].ifBlank { "00" }}"
    }

    private fun request(address: String): String {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            val connection = (URL(address).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12000
                readTimeout = 20000
                instanceFollowRedirects = true
                // Match the original working SFC14 HttpUrlFetcher transport.
                setRequestProperty("User-Agent", "SFC14/0.9.0 (Android)")
                setRequestProperty("Accept", "application/json, text/plain")
            }
            try {
                val status = connection.responseCode
                if (status in 200..299) {
                    return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
                val error = IllegalStateException("中国体彩网历史接口HTTP $status")
                if (status !in setOf(429, 500, 502, 503, 504) || attempt == 2) throw error
                lastError = error
                val retryAfter = connection.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(0, 4) ?: 0L
                Thread.sleep(maxOf(500L shl attempt, retryAfter * 1000L))
            } catch (error: java.io.IOException) {
                lastError = error
                if (attempt == 2) throw error
                Thread.sleep(500L shl attempt)
            } finally {
                connection.disconnect()
            }
        }
        throw java.io.IOException("中国体彩网历史接口连续请求失败", lastError)
    }

    private fun save(file: File, body: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(body, Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        }
    }
}
