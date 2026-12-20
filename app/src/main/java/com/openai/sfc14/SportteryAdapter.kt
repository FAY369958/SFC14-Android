package com.openai.sfc14

import java.time.Instant

/**
 * Adapter for the official 中国体彩网 (sporttery.cn) 胜负彩14场 match API.
 *
 * The official endpoint returns the current selling periods and the 14 matches
 * of a given period. This adapter converts that payload into the normalized
 * feed JSON accepted by [OddsFeedParser], so all existing validation, trust
 * grading and audit logic is reused unchanged.
 *
 * Source domain: webapi.sporttery.cn — an official lottery.gov.cn / sporttery.cn
 * host, therefore TrustGrade.A-eligible. No data is invented: if a match has
 * no published odds yet, the odds fields are omitted so the parser reports it
 * as a missing-odds error rather than fabricating a number.
 */
object SportteryAdapter {

    const val BASE_URL =
        "https://webapi.sporttery.cn/gateway/lottery/getFootBallMatchV1.qry"
    const val SOURCE_NAME = "中国体彩网(sporttery.cn)"
    /** param=90,0 means 胜负彩14场 (91 would be 任选九). */
    private const val PARAM = "90,0"

    /** URL listing all currently selling periods (sfclist). */
    fun periodsUrl(): String =
        "$BASE_URL?param=$PARAM&sellStatus=0&termLimits=10"

    /** URL returning the 14 matches of one specific period. */
    fun matchesUrl(issue: String): String =
        "$BASE_URL?param=$PARAM&lotteryDrawNum=$issue&sellStatus=0&termLimits=10"

    /** Raw match info from the official API (all 14, with or without odds). */
    data class RawMatch(
        val matchNo: Int,
        val league: String,
        val home: String,
        val away: String,
        val kickoff: String?,
        val oddsHome: Double?,
        val oddsDraw: Double?,
        val oddsAway: Double?,
        val score: String?,       // "2:0" for Elo/Poisson/Skellam training
        val result: String?       // "3"/"1"/"0"
    ) {
        val hasOdds: Boolean get() = oddsHome != null && oddsDraw != null && oddsAway != null
    }

    /** One historical period with all its completed matches. Used for model training. */
    data class PeriodRaw(val issue: String, val rawMatches: List<RawMatch>)

    /** URL for fetching historical periods from getHistoryPageListV1. */
    private fun historyUrl(page: Int, pageSize: Int = 100) =
        "https://webapi.sporttery.cn/gateway/lottery/getHistoryPageListV1.qry" +
            "?gameNo=90&provinceId=0&pageSize=$pageSize&isVerify=1&pageNo=$page"

    /**
     * Fetch historical periods (page 1..N) for training. Each period's matchList
     * contains czScore ("2:0") and result ("3"/"1"/"0") when the match is done.
     */
    fun fetchHistoricalPeriods(fetcher: TextFetcher, maxPeriods: Int = 200, timeoutMs: Int = 15000): List<PeriodRaw> {
        val periods = mutableListOf<PeriodRaw>()
        var page = 1
        while (periods.size < maxPeriods && page <= 5) {
            val out = fetcher.get(historyUrl(page, 100), timeoutMs)
            if (out.error != null || out.body == null) break
            try {
                val root = MiniJson.parse(out.body).asObject() ?: break
                val value = root["value"].asObject() ?: break
                val list = value["list"].asArray() ?: break
                for (periodNode in list) {
                    val po = periodNode.asObject() ?: continue
                    val issue = po.stringOrNull("lotteryDrawNum")?.trim() ?: continue
                    val ml = po["matchList"].asArray() ?: continue
                    val rawMatches = ml.mapNotNull { node ->
                        val o = node.asObject() ?: return@mapNotNull null
                        val matchNo = o.intOrNull("matchNum") ?: return@mapNotNull null
                        val home = o.stringOrNull("masterTeamAllName")?.trim().orEmpty()
                        val away = o.stringOrNull("guestTeamAllName")?.trim().orEmpty()
                        if (home.isBlank() || away.isBlank()) return@mapNotNull null
                        RawMatch(
                            matchNo = matchNo,
                            league = o.stringOrNull("matchName")?.trim().orEmpty(),
                            home = home, away = away,
                            kickoff = toUtc(o.stringOrNull("startTime")),
                            oddsHome = null, oddsDraw = null, oddsAway = null,
                            score = o.stringOrNull("czScore")?.trim(),
                            result = o.stringOrNull("result")?.trim()
                        )
                    }
                    if (rawMatches.isNotEmpty()) periods.add(PeriodRaw(issue, rawMatches))
                    if (periods.size >= maxPeriods) break
                }
            } catch (_: Exception) { break }
            page++
        }
        return periods
    }

    data class Result(
        val ok: Boolean,
        val issue: String?,
        val sourceUrl: String,
        /** Normalized feed JSON ready for [OddsFeedParser.parse]. */
        val feedJson: String?,
        /** All 14 matches from the official API, including those without odds. */
        val rawMatches: List<RawMatch>,
        val error: String?,
        val fetchedAtUtc: String
    )

    /**
     * Two-step fetch: list selling periods, pick the first one, then pull its
     * 14 matches and convert to the normalized feed format.
     */
    fun fetchCurrentRound(
        fetcher: TextFetcher,
        timeoutMs: Int = 15000
    ): Result {
        // Step 1 — discover the current selling period.
        val periodsUrl = periodsUrl()
        val periodsOutcome = fetcher.get(periodsUrl, timeoutMs)
        if (periodsOutcome.error != null || periodsOutcome.body == null) {
            return failure(
                "阶段1-期次列表: ${periodsOutcome.error ?: "响应为空 (HTTP ${periodsOutcome.httpStatus})"}",
                periodsUrl, periodsOutcome.fetchedAtUtc
            )
        }
        val issue = parseFirstIssue(periodsOutcome.body)
            ?: return failure(
                "阶段1-期次解析失败 (body长度=${periodsOutcome.body.length})",
                periodsUrl, periodsOutcome.fetchedAtUtc
            )

        // Step 2 — fetch the 14 matches for that period.
        val matchesUrl = matchesUrl(issue)
        val matchesOutcome = fetcher.get(matchesUrl, timeoutMs)
        if (matchesOutcome.error != null || matchesOutcome.body == null) {
            return failure(
                "阶段2-比赛数据: ${matchesOutcome.error ?: "响应为空 (HTTP ${matchesOutcome.httpStatus})"}",
                matchesUrl, matchesOutcome.fetchedAtUtc
            )
        }

        val rawMatches = try {
            parseRawMatches(matchesOutcome.body)
        } catch (e: Exception) {
            System.err.println("parseRawMatches exception: ${e.message}")
            emptyList()
        }

        if (rawMatches.isEmpty()) {
            return failure(
                "阶段3-比赛解析: parseRawMatches 返回空列表 (body长度=${matchesOutcome.body.length})",
                matchesUrl, matchesOutcome.fetchedAtUtc
            )
        }

        val feedJson = try {
            toFeedJson(matchesOutcome.body, issue, matchesUrl, matchesOutcome.fetchedAtUtc)
        } catch (e: Exception) {
            // feedJson 失败不影响 rawMatches，但要报告
            System.err.println("toFeedJson exception: ${e.message}")
            return Result(
                ok = true,
                issue = issue,
                sourceUrl = matchesUrl,
                feedJson = null,
                rawMatches = rawMatches,
                error = "feedJson转换异常 (不影响核心功能): ${e.message}",
                fetchedAtUtc = matchesOutcome.fetchedAtUtc
            )
        }

        return Result(
            ok = true,
            issue = issue,
            sourceUrl = matchesUrl,
            feedJson = feedJson,
            rawMatches = rawMatches,
            error = null,
            fetchedAtUtc = matchesOutcome.fetchedAtUtc
        )
    }

    /**
     * Parse all 14 matches from the official API response, including those
     * without published odds. Returns empty list on failure.
     */
    fun parseRawMatches(officialJson: String): List<RawMatch> {
        return try {
            val rootMap = MiniJson.parse(officialJson).asObject()
            if (rootMap == null) {
                System.err.println("parseRawMatches: root null"); return emptyList()
            }
            val valueMap = rootMap["value"].asObject()
            if (valueMap == null) {
                System.err.println("parseRawMatches: value null, keys=${rootMap.keys}"); return emptyList()
            }
            val sfcMatchMap = valueMap["sfcMatch"].asObject()
            if (sfcMatchMap == null) {
                System.err.println("parseRawMatches: sfcMatch null, keys=${valueMap.keys}"); return emptyList()
            }
            val matchListArr = sfcMatchMap["matchList"].asArray()
            if (matchListArr == null) {
                System.err.println("parseRawMatches: matchList null, keys=${sfcMatchMap.keys}"); return emptyList()
            }
            val seen = mutableSetOf<Int>()
            val out = mutableListOf<RawMatch>()
            for (node in matchListArr) {
                val o = node.asObject() ?: continue
                val matchNo = o.intOrNull("matchNum") ?: continue
                if (matchNo !in 1..14 || !seen.add(matchNo)) continue
                val home = o.stringOrNull("masterTeamAllName")?.trim().orEmpty()
                val away = o.stringOrNull("guestTeamAllName")?.trim().orEmpty()
                if (home.isBlank() || away.isBlank()) continue
                out += RawMatch(
                    matchNo = matchNo,
                    league = o.stringOrNull("matchName")?.trim().orEmpty(),
                    home = home,
                    away = away,
                    kickoff = toUtc(o.stringOrNull("startTime")),
                    oddsHome = o.stringOrNull("h")?.trim()?.toDoubleOrNull()?.takeIf { it > 1.0 },
                    oddsDraw = o.stringOrNull("d")?.trim()?.toDoubleOrNull()?.takeIf { it > 1.0 },
                    oddsAway = o.stringOrNull("a")?.trim()?.toDoubleOrNull()?.takeIf { it > 1.0 },
                    score = o.stringOrNull("czScore")?.trim(),
                    result = o.stringOrNull("result")?.trim()
                )
            }
            out.sortedBy { it.matchNo }
        } catch (e: Exception) {
            System.err.println("parseRawMatches EXCEPTION: ${e.javaClass.simpleName}: ${e.message}")
            e.printStackTrace()
            emptyList()
        }
    }

    /** Extract the first entry of value.sfclist[]. Returns null on any failure. */
    private fun parseFirstIssue(periodsJson: String): String? {
        return try {
            val root = MiniJson.parse(periodsJson).asObject() ?: return null
            val value = root["value"].asObject() ?: return null
            val list = value["sfclist"].asArray() ?: return null
            list.firstNotNullOfOrNull { it.asString()?.takeIf { s -> s.isNotBlank() } }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Convert the official match-list payload into the normalized feed JSON
     * consumed by [OddsFeedParser].
     *
     * Matches without published odds (h/d/a empty) are still emitted so the
     * parser can report them; their odds fields are simply omitted.
     */
    fun toFeedJson(
        officialJson: String,
        issue: String,
        sourceUrl: String,
        capturedAt: String = Instant.now().toString()
    ): String {
        val root = MiniJson.parse(officialJson).asObject()
            ?: error("JSON根节点不是对象")
        val value = root["value"].asObject() ?: error("缺少value节点")
        val sfcMatch = value["sfcMatch"].asObject() ?: error("缺少sfcMatch节点")
        val matchList = sfcMatch["matchList"].asArray() ?: error("缺少matchList数组")

        val seen = mutableSetOf<Int>()
        val matches = mutableListOf<JsonValue>()
        for (node in matchList) {
            val o = node.asObject() ?: continue
            val matchNo = o.intOrNull("matchNum") ?: continue
            if (matchNo !in 1..14 || !seen.add(matchNo)) continue
            val home = o.stringOrNull("masterTeamAllName")?.trim().orEmpty()
            val away = o.stringOrNull("guestTeamAllName")?.trim().orEmpty()
            if (home.isBlank() || away.isBlank()) continue
            val league = o.stringOrNull("matchName")?.trim().orEmpty()
            val kickoff = toUtc(o.stringOrNull("startTime"))
            val h = o.stringOrNull("h")?.trim()?.toDoubleOrNull()
            val d = o.stringOrNull("d")?.trim()?.toDoubleOrNull()
            val a = o.stringOrNull("a")?.trim()?.toDoubleOrNull()

            val fields = linkedMapOf<String, JsonValue>()
            fields["match_no"] = MiniJson.num(matchNo)
            fields["league"] = MiniJson.str(league)
            fields["home_team"] = MiniJson.str(home)
            fields["away_team"] = MiniJson.str(away)
            if (kickoff != null) fields["kickoff_at"] = MiniJson.str(kickoff)
            if (h != null) fields["odds_home"] = MiniJson.num(h)
            if (d != null) fields["odds_draw"] = MiniJson.num(d)
            if (a != null) fields["odds_away"] = MiniJson.num(a)
            matches += JsonValue.Obj(fields)
        }

        val rootObj = MiniJson.obj(
            "issue" to MiniJson.str(issue),
            "source_name" to MiniJson.str(SOURCE_NAME),
            "source_url" to MiniJson.str(sourceUrl),
            "captured_at" to MiniJson.str(capturedAt),
            "matches" to JsonValue.Arr(matches)
        )
        return MiniJson.stringify(rootObj)
    }

    /** Convert an official date string ("2026-11-04") to UTC ISO-8601. */
    private fun toUtc(dateStr: String?): String? {
        val s = dateStr?.trim() ?: return null
        if (s.isBlank()) return null
        // Already ISO-8601 with time — use as-is if it ends with Z.
        if (s.endsWith("Z")) return s
        // "yyyy-MM-dd" -> append T00:00:00Z.
        if (Regex("""^\d{4}-\d{2}-\d{2}$""").matches(s)) return "${s}T00:00:00Z"
        // "yyyy-MM-dd HH:mm:ss" -> replace space with T and append Z.
        val withT = s.replace(' ', 'T')
        return if (withT.endsWith("Z")) withT else "${withT}Z"
    }

    private fun failure(reason: String, url: String, fetchedAt: String) = Result(
        ok = false, issue = null, sourceUrl = url, feedJson = null,
        rawMatches = emptyList(), error = reason, fetchedAtUtc = fetchedAt
    )
}
