package com.sfc14.app

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Official Sporttery 14-match API adapter ported from the user's earlier source.
 * It discovers the selling issue first, then retrieves that issue's exact 14 fixtures.
 * Market odds are optional: unpublished odds remain null and are never fabricated.
 */
object SportteryOfficialApiSource {
    @Volatile var lastKickoffEnrichmentDiagnostic: String = "尚未查询官方开赛时间接口"
        private set

    private const val BASE = "https://webapi.sporttery.cn/gateway/lottery/getFootBallMatchV1.qry"
    private const val PARAM = "90,0"

    fun fetchLatestIssue(cacheDirectory: File? = null): OfficialSfcIssue {
        return try {
            fetchOnline(cacheDirectory)
        } catch (onlineError: Exception) {
            try {
                // Prefer a fresh official announcement over an older API cache.
                SportteryAnnouncementSource.fetchLatestIssue(cacheDirectory)
            } catch (fallbackError: Exception) {
                val cached = cacheDirectory?.let { readCachedIssue(it) }
                if (cached != null) return cached
                throw IllegalStateException(
                    "官方API联网失败，公告备用源也失败，且无缓存。API：${onlineError.message}；公告：${fallbackError.message}",
                    onlineError
                )
            }
        }
    }

    private fun fetchOnline(cacheDirectory: File?): OfficialSfcIssue {
        val periods = get("$BASE?param=$PARAM&sellStatus=0&termLimits=10")
        val root = JSONObject(periods)
        require(root.optString("errorCode") == "0" || root.optBoolean("success")) {
            "官方期次接口返回错误：${root.optString("errorMsg", "未知错误")}"
        }
        val value = root.optJSONObject("value") ?: error("官方期次接口缺少value")
        val list = value.optJSONArray("sfclist") ?: error("官方接口没有在售期次")
        val issue = (0 until list.length()).asSequence()
            .map { list.optString(it).trim() }
            .firstOrNull { it.matches(Regex("\\d{5}")) }
            ?: error("官方接口没有有效的5位期号")
        val body = get("$BASE?param=$PARAM&lotteryDrawNum=$issue&sellStatus=0&termLimits=10")
        val parsed = parseIssue(body, issue)
        cacheDirectory?.let { cache(it, body, issue) }
        return parsed
    }

    private fun parseIssue(body: String, issue: String): OfficialSfcIssue {
        val root = JSONObject(body)
        require(root.optString("errorCode") == "0" || root.optBoolean("success")) {
            "官方赛程接口返回错误：${root.optString("errorMsg", "未知错误")}"
        }
        val value = root.optJSONObject("value") ?: error("官方赛程缺少value")
        val round = value.optJSONObject("sfcMatch") ?: error("官方赛程缺少sfcMatch")
        val responseIssue = round.optString("lotteryDrawNum").trim()
        require(responseIssue.isBlank() || responseIssue == issue) {
            "官方接口返回期号不一致：请求$issue，响应$responseIssue"
        }
        val list = round.optJSONArray("matchList") ?: error("官方赛程缺少matchList")
        val fixtures = mutableListOf<OfficialSfcFixture>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val number = item.optInt("matchNum", -1)
            if (number !in 1..14) continue
            val home = item.optString("masterTeamAllName").trim()
            val away = item.optString("guestTeamAllName").trim()
            if (home.isBlank() || away.isBlank()) continue
            fixtures += OfficialSfcFixture(
                issue = issue, number = number,
                competition = item.optString("matchName").trim(),
                homeTeam = home, awayTeam = away,
                matchDate = extractKickoff(item),
                homeOdds = parseOdds(item, "h"),
                drawOdds = parseOdds(item, "d"),
                awayOdds = parseOdds(item, "a")
            )
        }
        require(fixtures.size == 14 && fixtures.map { it.number }.toSet().size == 14) {
            "官方接口第${issue}期未返回完整14场（识别到${fixtures.size}场）"
        }
        // The traditional-football issue endpoint supplies the 14 official
        // pairings, but some API revisions omit their kickoff timestamps.
        // Enrich only by an exact two-team match from Sporttery's own live
        // football schedule endpoint; never infer a date from the issue number.
        val enrichedFixtures = enrichOfficialKickoffs(fixtures)
        return OfficialSfcIssue(issue, enrichedFixtures.sortedBy { it.number }, "$BASE?param=$PARAM&lotteryDrawNum=$issue")
    }

    private fun enrichOfficialKickoffs(fixtures: List<OfficialSfcFixture>): List<OfficialSfcFixture> {
        var requestError: String? = null
        var selectedEndpoint = ""
        val endpoints = listOf(
            "https://webapi.sporttery.cn/gateway/uniform/football/getMatchListV1.qry?clientCode=3001",
            "https://webapi.sporttery.cn/gateway/jc/football/getMatchListV1.qry?clientCode=3001"
        )
        val schedule = run {
            var parsed: List<Triple<String, String, String>> = emptyList()
            for (endpoint in endpoints) {
                try {
                    val root = JSONObject(get(endpoint))
                    val errorCode = root.optString("errorCode").trim()
                    require(errorCode.isBlank() || errorCode == "0" || root.optBoolean("success")) {
                        "接口返回错误：${root.optString("errorMsg", errorCode.ifBlank { "未知错误" })}"
                    }
                    val value = root.optJSONObject("value") ?: error("响应缺少value字段")
                    val groups = value.optJSONArray("matchInfoList") ?: value.optJSONArray("matchList") ?: error("响应缺少matchInfoList/matchList字段")
                    val candidate = buildList {
                        for (i in 0 until groups.length()) {
                            val group = groups.optJSONObject(i) ?: continue
                            val sub = group.optJSONArray("subMatchList") ?: continue
                            for (j in 0 until sub.length()) {
                                val item = sub.optJSONObject(j) ?: continue
                                val home = item.optString("homeTeamAllName").trim()
                                val away = item.optString("awayTeamAllName").trim()
                                val date = item.optString("matchDate").trim().ifBlank { group.optString("matchDate").trim() }
                                val time = item.optString("matchTime").trim()
                                val kickoff = officialScheduleKickoff(date, time) ?: continue
                                if (home.isNotBlank() && away.isNotBlank()) add(Triple(home, away, kickoff))
                            }
                        }
                    }
                    if (candidate.isNotEmpty()) {
                        parsed = candidate
                        selectedEndpoint = endpoint.substringAfter("/gateway/").substringBefore("?")
                        break
                    }
                    requestError = "接口响应成功，但matchInfoList中没有有效开赛时间"
                } catch (error: Exception) {
                    requestError = "${endpoint.substringAfter("/gateway/").substringBefore("?")}：${error.message ?: error.javaClass.simpleName}"
                }
            }
            parsed
        }

        fun canonical(name: String): String {
            val provider = VerifiedTeamAliases.providerName(name, VerifiedTeamAliases.bundled)
            return provider.trim().lowercase()
                .replace(Regex("[^\\p{L}\\p{N}]"), "")
        }
        if (schedule.isEmpty()) {
            lastKickoffEnrichmentDiagnostic = "官方赛程接口均未取得有效赛程；原因：${requestError ?: "接口返回0场有效赛程"}"
            return fixtures
        }
        var matchedCount = 0
        val unresolved = mutableListOf<String>()
        val enriched = fixtures.map { fixture ->
            if (fixture.matchDate.length >= 16) {
                matchedCount++
                return@map fixture
            }
            val home = canonical(fixture.homeTeam)
            val away = canonical(fixture.awayTeam)
            val matches = schedule.filter { (scheduledHome, scheduledAway, _) ->
                canonical(scheduledHome) == home && canonical(scheduledAway) == away
            }
            val kickoff = matches.map { it.third }.distinct().singleOrNull()
            if (kickoff == null) {
                unresolved += "${fixture.number}场 ${fixture.homeTeam}-${fixture.awayTeam}"
                fixture
            } else {
                matchedCount++
                fixture.copy(matchDate = kickoff)
            }
        }
        lastKickoffEnrichmentDiagnostic = buildString {
            append("官方赛程接口").append(selectedEndpoint).append("解析").append(schedule.size).append("场；")
            append("14场中有开赛时间").append(matchedCount).append("场")
            if (unresolved.isNotEmpty()) append("；未匹配：").append(unresolved.joinToString("、"))
        }
        return enriched
    }

    private fun officialScheduleKickoff(dateRaw: String, timeRaw: String): String? {
        val date = Regex("(20\\d{2})[-/](\\d{1,2})[-/](\\d{1,2})").find(dateRaw) ?: return null
        val year = date.groupValues[1]
        val month = date.groupValues[2].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
        val day = date.groupValues[3].toIntOrNull()?.takeIf { it in 1..31 } ?: return null
        val time = Regex("(\\d{1,2}):(\\d{2})(?::(\\d{2}))?").find(timeRaw) ?: return null
        val hour = time.groupValues[1].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
        val minute = time.groupValues[2].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        val second = time.groupValues[3].ifBlank { "00" }.toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        // Sporttery schedule date/time is China Standard Time (UTC+08:00).
        return "%04d-%02d-%02dT%02d:%02d:%02d+08:00".format(
            java.util.Locale.US, year.toInt(), month, day, hour, minute, second
        )
    }

    /**
     * Sporttery has exposed kickoff under different field names across API
     * revisions. Read only explicit date/time fields from the official fixture
     * object; never synthesize a kickoff from the issue date or another source.
     */
    internal fun extractKickoff(item: JSONObject): String {
        val dateTimeKeys = listOf(
            "startTime", "matchDateTime", "matchStartTime", "kickoffTime",
            "gameDateTime", "matchStartDateTime", "scheduleTime"
        )
        for (key in dateTimeKeys) {
            val raw = item.optString(key).trim()
            if (raw.isNotBlank() && raw != "null") {
                val normalized = normalizeDate(raw)
                if (normalized.length >= 16) return normalized
            }
        }
        // The original working SFC14 adapter reads the official startTime
        // field directly. In many live issue responses it contains only
        // yyyy-MM-dd; preserve that date instead of silently discarding it.
        val date = listOf("matchDate", "gameDate", "startDate", "date", "startTime")
            .firstNotNullOfOrNull { key -> item.optString(key).trim().takeIf { it.isNotBlank() && it != "null" } }
        val time = listOf("matchTime", "gameTime", "startTimeStr", "kickoff")
            .firstNotNullOfOrNull { key -> item.optString(key).trim().takeIf { it.isNotBlank() && it != "null" } }
        if (date != null && time != null) {
            val datePart = normalizeDate(date).take(10)
            val timeMatch = Regex("(\\d{1,2}:\\d{2})(?::(\\d{2}))?").find(time)
            if (datePart.length == 10 && timeMatch != null) {
                val clock = timeMatch.groupValues[1].let { if (it.length == 4) "0$it" else it }
                val seconds = timeMatch.groupValues[2].ifBlank { "00" }
                return "${datePart}T${clock}:${seconds}"
            }
        }
        // Last resort: inspect nested official fields, but still require a full
        // timestamp. Date-only values deliberately remain date-only.
        val nested = item.keys().asSequence().mapNotNull { key -> item.optJSONObject(key) }
            .mapNotNull { child -> extractKickoff(child).takeIf { it.length >= 16 } }
            .firstOrNull()
        return nested ?: date?.let(::normalizeDate).orEmpty()
    }

    private fun parseOdds(item: JSONObject, key: String): Double? {
        val value = item.optString(key).trim().toDoubleOrNull() ?: return null
        return value.takeIf { it.isFinite() && it > 1.0 && it < 1000.0 }
    }

    private fun normalizeDate(raw: String): String {
        val s = raw.trim().replace('/', '-').replace(' ', 'T')
        if (s.endsWith("Z", true) || Regex("[+-]\\d{2}:?\\d{2}$").containsMatchIn(s)) {
            return runCatching { java.time.OffsetDateTime.parse(s).toString() }.getOrDefault(s)
        }
        val m = Regex("(20\\d{2})-(\\d{1,2})-(\\d{1,2})(?:T(\\d{1,2}):(\\d{2}))?").find(s)
            ?: return s
        val date = "${m.groupValues[1]}-${m.groupValues[2].padStart(2, '0')}-${m.groupValues[3].padStart(2, '0')}"
        return if (m.groupValues[4].isBlank()) date else "${date}T${m.groupValues[4].padStart(2, '0')}:${m.groupValues[5]}:00"
    }

    private fun get(address: String): String {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            val connection = (URL(address).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12000
                readTimeout = 18000
                instanceFollowRedirects = true
                // Match the transport headers used by the user's original working
                // SFC14 source (HttpUrlFetcher). Do not impersonate a desktop browser
                // or add a Referer that the original client never sent.
                setRequestProperty("User-Agent", "SFC14/0.9.0 (Android)")
                setRequestProperty("Accept", "application/json, text/plain")
            }
            try {
                val status = connection.responseCode
                if (status in 200..299) {
                    return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
                val error = IllegalStateException("中国体彩网官方接口HTTP $status")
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
        throw java.io.IOException("中国体彩网官方接口连续请求失败", lastError)
    }

    private fun readCachedIssue(directory: File): OfficialSfcIssue? = runCatching {
        val issue = File(directory, "official_api_latest_issue.txt")
            .takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim().orEmpty()
        require(issue.matches(Regex("\\d{5}")))
        val bodyFile = File(directory, "official_api_${issue}.json")
        require(bodyFile.isFile && bodyFile.length() > 0L)
        parseIssue(bodyFile.readText(Charsets.UTF_8), issue).copy(cached = true)
    }.getOrNull()

    private fun cache(directory: File, body: String, issue: String) {
        runCatching {
            directory.mkdirs()
            fun atomicWrite(file: File, value: String) {
                val temporary = File(directory, file.name + ".tmp")
                temporary.writeText(value, Charsets.UTF_8)
                if (!temporary.renameTo(file)) {
                    temporary.copyTo(file, overwrite = true)
                    temporary.delete()
                }
            }
            // Commit the issue pointer only after the complete response is safely cached.
            atomicWrite(File(directory, "official_api_${issue}.json"), body)
            atomicWrite(File(directory, "official_api_latest_issue.txt"), issue)
        }
    }
}
