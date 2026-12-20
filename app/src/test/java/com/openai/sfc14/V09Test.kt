package com.openai.sfc14

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * v0.9 tests: strict HTTPS feed parsing, odds movement tracking,
 * offline cache policy/prediction and checksum-verified backups.
 */
class V09RemoteFeedTest {

    internal companion object {
        const val ISSUE = "2026001"
        const val CAPTURED = "2026-10-01T00:00:00Z"
        const val KICKOFF = "2026-10-03T12:00:00Z"
        const val OFFICIAL = "https://m.lottery.gov.cn/mkjzc/feed.json"
        const val NON_OFFICIAL = "https://example.com/feed.json"

        fun feedJson(
            issue: String = ISSUE,
            sourceUrl: String = OFFICIAL,
            captured: String = CAPTURED,
            kickoff: String = KICKOFF,
            count: Int = 14,
            checksum: String? = null,
            odds: (Int) -> Triple<Double, Double, Double> = { Triple(1.80, 3.40, 4.20) }
        ): String {
            val matches = (1..count).map { no ->
                val o = odds(no)
                MiniJson.obj(
                    "match_no" to MiniJson.num(no),
                    "league" to MiniJson.str("联赛$no"),
                    "home_team" to MiniJson.str("主队$no"),
                    "away_team" to MiniJson.str("客队$no"),
                    "kickoff_at" to MiniJson.str(kickoff),
                    "odds_home" to MiniJson.num(o.first),
                    "odds_draw" to MiniJson.num(o.second),
                    "odds_away" to MiniJson.num(o.third)
                )
            }
            val fields = linkedMapOf<String, JsonValue>(
                "issue" to MiniJson.str(issue),
                "source_name" to MiniJson.str("测试源"),
                "source_url" to MiniJson.str(sourceUrl),
                "captured_at" to MiniJson.str(captured),
                "matches" to MiniJson.arr(matches)
            )
            checksum?.let { fields["checksum"] = MiniJson.str(it) }
            return MiniJson.stringify(JsonValue.Obj(fields))
        }
    }

    @Test
    fun parsesCompleteOfficialFeedAsGradeA() {
        val result = OddsFeedParser.parse(feedJson())
        assertTrue(result.errors.joinToString(), result.ok)
        assertEquals(14, result.rows.size)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14), result.rows.map { it.matchNo })
        assertEquals(TrustGrade.A, result.grade)
        assertTrue(result.meta!!.officialSource)
        assertEquals(64, result.rawSha256.length)
    }

    @Test
    fun nonOfficialHttpsIsDowngradedToB() {
        val result = OddsFeedParser.parse(feedJson(sourceUrl = NON_OFFICIAL))
        assertTrue(result.ok)
        assertEquals(TrustGrade.B, result.grade)
        assertTrue(result.warnings.any { it.contains("非官方") })
    }

    @Test
    fun rejectsNonHttpsSource() {
        val result = OddsFeedParser.parse(feedJson(sourceUrl = "http://example.com/feed.json"))
        assertFalse(result.ok)
        assertEquals(TrustGrade.D, result.grade)
        assertTrue(result.errors.any { it.contains("HTTPS") })
    }

    @Test
    fun rejectsIncompleteRound() {
        val result = OddsFeedParser.parse(feedJson(count = 13))
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("14场") })
        assertTrue(result.errors.any { it.contains("缺少场次") })
    }

    @Test
    fun rejectsCaptureAfterKickoff() {
        val result = OddsFeedParser.parse(feedJson(captured = "2026-10-04T00:00:00Z"))
        assertFalse(result.ok)
        assertEquals(TrustGrade.D, result.grade)
        assertTrue(result.errors.any { it.contains("不早于开赛") })
    }

    @Test
    fun rejectsInvalidOdds() {
        val result = OddsFeedParser.parse(feedJson(odds = { Triple(1.0, 3.4, 4.2) }))
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("大于1") })
    }

    @Test
    fun rejectsChecksumMismatch() {
        val result = OddsFeedParser.parse(feedJson(checksum = "deadbeef"))
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("SHA-256") })
    }

    @Test
    fun rejectsMalformedJson() {
        val result = OddsFeedParser.parse("{not json")
        assertFalse(result.ok)
        assertEquals(TrustGrade.D, result.grade)
        assertTrue(result.errors.any { it.contains("JSON解析失败") })
    }

    @Test
    fun rejectsDuplicateMatchNumbers() {
        val body = feedJson().replace("\"match_no\":14.0", "\"match_no\":1.0")
        val result = OddsFeedParser.parse(body)
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("重复") })
    }

    @Test
    fun duplicateKeysAreRejectedByParser() {
        val thrown = runCatching { MiniJson.parse("""{"a":1,"a":2}""") }.exceptionOrNull()
        assertNotNull(thrown)
        assertTrue(thrown!!.message!!.contains("重复"))
    }

    @Test
    fun miniJsonRoundTripsEscapesAndNumbers() {
        val text = """{"s":"a\"b\\c\n","n":-1.5e2,"ok":true,"x":null,"a":[1,2]}"""
        val value = MiniJson.parse(text)
        val again = MiniJson.parse(MiniJson.stringify(value))
        assertEquals(MiniJson.stringify(value), MiniJson.stringify(again))
        assertEquals("a\"b\\c\n", value.asObject()!!.stringOrNull("s"))
    }
}

class V09RemoteTransportTest {

    private class FakeFetcher(private val outcome: FetchOutcome) : TextFetcher {
        var calls = 0
        override fun get(url: String, timeoutMs: Int): FetchOutcome {
            calls++
            return outcome
        }
    }

    private fun okOutcome(body: String) = FetchOutcome(
        200, body, null, "2026-10-01T00:00:05Z", body.toByteArray().size
    )

    @Test
    fun successfulPullReturnsParsedData() {
        val body = V09RemoteFeedTest.feedJson()
        val result = RemoteFeedService.pull(FakeFetcher(okOutcome(body)), V09RemoteFeedTest.OFFICIAL)
        assertTrue(result.ok)
        assertEquals(200, result.httpStatus)
        assertNotNull(result.parse)
        assertEquals(V09RemoteFeedTest.ISSUE, result.parse!!.meta!!.issue)
        assertEquals(Hashing.sha256Hex(body), result.bodySha256)
    }

    @Test
    fun networkFailureIsReportedWithoutInventedData() {
        val fetcher = FakeFetcher(
            FetchOutcome(0, null, "网络错误：timeout", "2026-10-01T00:00:05Z", 0)
        )
        val result = RemoteFeedService.pull(fetcher, V09RemoteFeedTest.OFFICIAL)
        assertFalse(result.ok)
        assertTrue(result.error!!.contains("timeout"))
        assertTrue(result.parse == null)
    }

    @Test
    fun httpErrorIsReported() {
        val fetcher = FakeFetcher(
            FetchOutcome(500, "server error", null, "2026-10-01T00:00:05Z", 12)
        )
        val result = RemoteFeedService.pull(fetcher, V09RemoteFeedTest.OFFICIAL)
        assertFalse(result.ok)
        assertTrue(result.error!!.contains("HTTP 500"))
    }

    @Test
    fun nonHttpsUrlIsRejectedBeforeAnyRequest() {
        val fetcher = FakeFetcher(okOutcome(V09RemoteFeedTest.feedJson()))
        val result = RemoteFeedService.pull(fetcher, "http://example.com/feed.json")
        assertFalse(result.ok)
        assertEquals(0, fetcher.calls)
        assertTrue(result.error!!.contains("HTTPS"))
    }
}

class V09OddsMovementTest {

    private fun movement(vararg points: OddsPoint, kickoff: String = V09RemoteFeedTest.KICKOFF) =
        OddsMovementAnalyzer.analyse(1, kickoff, points.toList())

    @Test
    fun detectsHomeSteamMove() {
        val m = movement(
            OddsPoint("2026-10-01T00:00:00Z", 2.40, 3.30, 3.10),
            OddsPoint("2026-10-02T00:00:00Z", 1.90, 3.50, 4.20)
        )
        assertEquals("3", m.direction)
        assertTrue(m.steamMove)
        assertTrue("home implied probability must rise", m.impliedShift > 0.05)
        assertTrue("home odds must shorten", m.driftPct < 0.0)
        assertEquals(2, m.preKickoffPoints)
        assertEquals(0, m.postKickoffPoints)
    }

    @Test
    fun postKickoffSnapshotIsExcluded() {
        val m = movement(
            OddsPoint("2026-10-01T00:00:00Z", 2.40, 3.30, 3.10),
            OddsPoint("2026-10-02T00:00:00Z", 1.90, 3.50, 4.20),
            OddsPoint("2026-10-03T15:00:00Z", 1.10, 7.00, 15.00)
        )
        assertEquals(2, m.preKickoffPoints)
        assertEquals(1, m.postKickoffPoints)
        assertEquals(1.90, m.closeOdds!!.first, 1e-9)
        assertTrue(m.warnings.any { it.contains("开赛后") })
    }

    @Test
    fun insufficientSnapshotsProduceNoDirection() {
        val m = movement(OddsPoint("2026-10-02T00:00:00Z", 2.10, 3.30, 3.40))
        assertEquals("NONE", m.direction)
        assertEquals(0.0, m.impliedShift, 1e-9)
        assertTrue(m.warnings.any { it.contains("不足2条") })
    }

    @Test
    fun invalidTimestampsAreIgnored() {
        val m = movement(
            OddsPoint("not-a-time", 2.0, 3.3, 4.0),
            OddsPoint("2026-10-01T00:00:00Z", 2.10, 3.30, 3.40),
            OddsPoint("2026-10-02T00:00:00Z", 1.95, 3.45, 3.90)
        )
        assertEquals(2, m.preKickoffPoints)
        assertTrue(m.warnings.any { it.contains("已忽略") })
    }

    @Test
    fun formatContainsMatchNumberAndDisclaimer() {
        val m = movement(
            OddsPoint("2026-10-01T00:00:00Z", 2.40, 3.30, 3.10),
            OddsPoint("2026-10-02T00:00:00Z", 1.90, 3.50, 4.20)
        )
        val text = OddsMovementAnalyzer.format(listOf(m), V09RemoteFeedTest.ISSUE)
        assertTrue(text.contains("01场"))
        assertTrue(text.contains("不等于该赛果会发生"))
    }
}

class V09OfflineCacheTest {

    private fun entry(
        savedAt: String = "2026-10-01T01:00:00Z",
        grade: TrustGrade = TrustGrade.A,
        payload: String = V09RemoteFeedTest.feedJson()
    ): OfflineCacheEntry = OfflineCache.build(
        V09RemoteFeedTest.ISSUE, savedAt, "测试源", V09RemoteFeedTest.OFFICIAL, grade, payload
    )

    @Test
    fun checksumDetectsTampering() {
        val e = entry()
        assertTrue(OfflineCache.verify(e))
        assertFalse(OfflineCache.verify(e.copy(payloadJson = "{}")))
        assertFalse(OfflineCache.verify(e.copy(sha256 = "deadbeef")))
    }

    @Test
    fun freshCacheIsUsableBeforeKickoff() {
        val d = OfflineCache.decide(
            entry(), "2026-10-01T02:00:00Z", V09RemoteFeedTest.KICKOFF, maxAgeMinutes = 1440
        )
        assertTrue(d.usable)
        assertEquals(60, d.ageMinutes)
    }

    @Test
    fun staleCacheIsRejected() {
        val d = OfflineCache.decide(
            entry(), "2026-10-02T10:00:00Z", V09RemoteFeedTest.KICKOFF, maxAgeMinutes = 1440
        )
        assertFalse(d.usable)
        assertTrue(d.reason.contains("超过上限"))
    }

    @Test
    fun cacheCannotBeUsedAfterKickoff() {
        val d = OfflineCache.decide(
            entry(), "2026-10-03T12:30:00Z", V09RemoteFeedTest.KICKOFF, maxAgeMinutes = 1440
        )
        assertFalse(d.usable)
        assertTrue(d.reason.contains("开赛"))
    }

    @Test
    fun gradeCIsUsableWithWarningAndDIsNot() {
        val c = OfflineCache.decide(
            entry(grade = TrustGrade.C), "2026-10-01T02:00:00Z", V09RemoteFeedTest.KICKOFF
        )
        assertTrue(c.usable)
        assertTrue(c.warnings.any { it.contains("C级") })
        val d = OfflineCache.decide(
            entry(grade = TrustGrade.D), "2026-10-01T02:00:00Z", V09RemoteFeedTest.KICKOFF
        )
        assertFalse(d.usable)
    }

    @Test
    fun encodeDecodeRoundTrips() {
        val e = entry()
        val restored = OfflineCache.decode(OfflineCache.encode(e))
        assertEquals(e.issue, restored.issue)
        assertEquals(e.savedAtUtc, restored.savedAtUtc)
        assertEquals(e.sha256, restored.sha256)
        assertEquals(e.payloadJson, restored.payloadJson)
    }

    @Test
    fun decodeRejectsTamperedPayload() {
        val text = OfflineCache.encode(entry())
            .replace("\"sha256\":\"", "\"sha256\":\"x")
        assertFalse(runCatching { OfflineCache.decode(text) }.isSuccess)
    }

    @Test
    fun offlinePredictorBuildsExactlyThreeLegalSchemes() {
        val result = OfflinePredictor.predict(entry(), "2026-10-01T02:00:00Z")
        assertTrue(result.error ?: "", result.usable)
        assertEquals(14, result.matches.size)
        assertEquals(3, result.schemes.size)
        assertEquals(listOf(2, 4, 8), result.schemes.map { it.costYuan })
        assertTrue(result.warnings.any { it.contains("离线") })
    }

    @Test
    fun offlinePredictorRefusesExpiredCache() {
        val result = OfflinePredictor.predict(entry(), "2026-10-03T13:00:00Z")
        assertFalse(result.usable)
        assertTrue(result.error!!.contains("开赛"))
        assertTrue(result.schemes.isEmpty())
    }
}

class V09BackupTest {

    private fun rounds(): List<HistoricalRound> = listOf(
        HistoricalRound(
            issue = "2026001",
            freezeUtc = "2026-09-28T00:00:00Z",
            matches = (1..14).map { no ->
                RoundMatch(
                    matchNo = no,
                    league = "联赛$no",
                    homeTeam = "主队$no",
                    awayTeam = "客队$no",
                    kickoffUtc = "2026-09-30T12:00:00Z",
                    actual = if (no % 3 == 0) "1" else if (no % 3 == 1) "3" else "0",
                    homeGoals = if (no % 2 == 0) 2 else null,
                    awayGoals = if (no % 2 == 0) 1 else null,
                    marketHome = if (no == 1) 1.9 else null,
                    marketDraw = if (no == 1) 3.4 else null,
                    marketAway = if (no == 1) 4.1 else null
                )
            },
            grade = TrustGrade.A
        )
    )

    private fun forecasts(): Map<String, List<HistoricalForecast>> = mapOf(
        "market_shin" to listOf(
            HistoricalForecast(
                "2026001", 1, "2026-09-30T12:00:00Z", "2026-09-28T00:00:00Z",
                0.5, 0.3, 0.2, "3"
            )
        ),
        "elo" to listOf(
            HistoricalForecast(
                "2026001", 2, "2026-09-30T12:00:00Z", "2026-09-28T00:00:00Z",
                0.4, 0.3, 0.3, "1", "NORMAL"
            )
        )
    )

    private fun bundle() = DataBackup.bundle("0.9.0", "2026-10-01T02:00:00Z", rounds(), forecasts())

    @Test
    fun backupRoundTripsRoundsAndForecasts() {
        val original = bundle()
        val result = DataBackup.decode(DataBackup.encode(original))
        assertTrue(result.error ?: "", result.ok)
        val restored = result.bundle!!
        assertEquals(original.rounds, restored.rounds)
        assertEquals(original.forecastsByModel, restored.forecastsByModel)
        assertEquals(original.forecastCount, restored.forecastCount)
        assertNotNull(result.sha256)
    }

    @Test
    fun tamperedBackupIsRejected() {
        val text = DataBackup.encode(bundle()).replace("\"p_home\":0.5", "\"p_home\":0.6")
        val result = DataBackup.decode(text)
        assertFalse(result.ok)
        assertTrue(result.error!!.contains("SHA-256"))
    }

    @Test
    fun unsupportedSchemaIsRejected() {
        val text = DataBackup.encode(bundle()).replace("\"schema\":1.0", "\"schema\":2.0")
        val result = DataBackup.decode(text)
        assertFalse(result.ok)
        assertTrue(result.error!!.contains("不支持的备份版本"))
    }

    @Test
    fun wrongMagicIsRejected() {
        val text = DataBackup.encode(bundle()).replace(DataBackup.MAGIC, "OTHER")
        assertFalse(DataBackup.decode(text).ok)
    }

    @Test
    fun emptyBackupIsValidAndSummarised() {
        val empty = DataBackup.bundle("0.9.0", "2026-10-01T02:00:00Z", emptyList(), emptyMap())
        val result = DataBackup.decode(DataBackup.encode(empty))
        assertTrue(result.ok)
        assertEquals(0, result.bundle!!.rounds.size)
        assertTrue(DataBackup.summary(result.bundle!!).contains("0期"))
    }
}
