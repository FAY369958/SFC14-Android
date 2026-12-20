package com.openai.sfc14

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the official sporttery.cn adapter: period discovery, match-list
 * conversion, partial-odds handling and failure reporting.
 */
class SportteryAdapterTest {

    /** Minimal official response whose sfclist has one selling period. */
    private fun periodsJson(vararg issues: String) = """
        {"errorCode":"0","success":true,"value":{"sfcMatch":{"matchList":[]},"sfclist":[${issues.joinToString(",") { "\"$it\"" }}]}}
    """.trim()

    /**
     * Build an official match-list response for 14 matches.
     * [oddsFor] returns the (h,d,a) strings for a given match number; return
     * empty strings to simulate matches whose odds have not been published.
     */
    private fun matchesJson(
        issue: String = "26157",
        oddsFor: (Int) -> Triple<String, String, String> = { Triple("1.82", "3.98", "2.95") }
    ): String {
        val matches = (1..14).joinToString(",") { no ->
            val o = oddsFor(no)
            """{"matchNum":$no,"matchName":"欧冠","masterTeamAllName":"主队$no","guestTeamAllName":"客队$no","h":"${o.first}","d":"${o.second}","a":"${o.third}","startTime":"2026-11-04"}"""
        }
        return """
            {"errorCode":"0","success":true,"value":{"sfcMatch":{"lotteryDrawNum":"$issue","matchList":[$matches]},"sfclist":["$issue"]}}
        """.trim()
    }

    private class RecordingFetcher(
        private val periodsBody: String,
        private val matchesBody: String,
        private val periodsError: String? = null,
        private val matchesError: String? = null
    ) : TextFetcher {
        val urls = mutableListOf<String>()
        override fun get(url: String, timeoutMs: Int): FetchOutcome {
            urls += url
            val body: String?
            val err: String?
            when {
                url.contains("lotteryDrawNum") -> { body = matchesBody; err = matchesError }
                else -> { body = periodsBody; err = periodsError }
            }
            return FetchOutcome(
                if (err != null) 0 else 200,
                body, err, "2026-11-01T10:00:00Z", body?.toByteArray()?.size ?: 0
            )
        }
    }

    @Test
    fun toFeedJsonConvertsAllFieldsForFullOdds() {
        val official = matchesJson()
        val feed = SportteryAdapter.toFeedJson(official, "26157", SportteryAdapter.matchesUrl("26157"), "2026-10-01T10:00:00Z")
        val parsed = OddsFeedParser.parse(feed)
        assertTrue("should parse 14 matches, errors: ${parsed.errors}", parsed.ok)
        assertEquals(14, parsed.rows.size)
        assertEquals("26157", parsed.meta!!.issue)
        assertEquals(SportteryAdapter.SOURCE_NAME, parsed.meta!!.sourceName)
        assertTrue(parsed.meta!!.officialSource)
        assertEquals(1.82, parsed.rows[0].homeOdds, 1e-9)
        assertEquals(3.98, parsed.rows[0].drawOdds, 1e-9)
        assertEquals(2.95, parsed.rows[0].awayOdds, 1e-9)
        assertEquals("主队1", parsed.rows[0].home)
        assertEquals("客队1", parsed.rows[0].away)
        assertEquals("欧冠", parsed.rows[0].league)
    }

    @Test
    fun toFeedJsonKeepsMatchesMissingOddsButParserFlagsThem() {
        // Matches 9-14 have no published odds (empty strings).
        val official = matchesJson { no ->
            if (no <= 8) Triple("1.82", "3.98", "2.95") else Triple("", "", "")
        }
        val feed = SportteryAdapter.toFeedJson(official, "26157", SportteryAdapter.matchesUrl("26157"), "2026-10-01T10:00:00Z")
        val parsed = OddsFeedParser.parse(feed)
        // Only 8 matches have full odds → parser rejects the batch.
        assertFalse(parsed.ok)
        assertEquals(8, parsed.rows.size)
        // Missing-odds matches are still present in the feed JSON.
        val root = MiniJson.parse(feed).asObject()!!
        val arr = root["matches"].asArray()!!
        assertEquals(14, arr.size)
    }

    @Test
    fun fetchCurrentRoundPicksFirstSellingPeriod() {
        val fetcher = RecordingFetcher(periodsJson("26157", "26158"), matchesJson())
        val result = SportteryAdapter.fetchCurrentRound(fetcher)
        assertTrue(result.ok)
        assertEquals("26157", result.issue)
        assertNotNull(result.feedJson)
        // Two HTTP calls: periods then matches.
        assertEquals(2, fetcher.urls.size)
        assertTrue(fetcher.urls[0].contains("sellStatus=0"))
        assertTrue(fetcher.urls[1].contains("lotteryDrawNum=26157"))
    }

    @Test
    fun fetchCurrentRoundFailsWhenPeriodListEmpty() {
        val fetcher = RecordingFetcher(periodsJson(), matchesJson())
        val result = SportteryAdapter.fetchCurrentRound(fetcher)
        assertFalse(result.ok)
        assertNull(result.issue)
        assertNull(result.feedJson)
        assertNotNull(result.error)
        assertEquals(1, fetcher.urls.size)
    }

    @Test
    fun fetchCurrentRoundReportsNetworkErrorHonestly() {
        val fetcher = RecordingFetcher(
            periodsBody = "", periodsError = "网络错误：timeout",
            matchesBody = matchesJson()
        )
        val result = SportteryAdapter.fetchCurrentRound(fetcher)
        assertFalse(result.ok)
        assertTrue(result.error!!.contains("timeout"))
    }

    @Test
    fun matchesUrlUsesOfficialDomain() {
        val url = SportteryAdapter.matchesUrl("26157")
        assertTrue(url.startsWith("https://webapi.sporttery.cn/"))
        assertTrue(url.contains("param=90,0"))
        assertTrue(url.contains("lotteryDrawNum=26157"))
    }

    @Test
    fun parseRawMatchesHandlesRealApiPayload() {
        // Use ACTUAL API response saved to file
        val f = java.io.File("/tmp/sfc_api.json")
        org.junit.Assume.assumeTrue("local fixture /tmp/sfc_api.json not present", f.exists())
        val realJson = f.readText()

        // DEBUG: Walk through parseRawMatches manually
        val root = MiniJson.parse(realJson).asObject()!!
        val value = root["value"].asObject()!!
        val sfcMatch = value["sfcMatch"].asObject()!!
        val matchList = sfcMatch["matchList"].asArray()!!
        val log = StringBuilder()
        log.append("matchList size = ${matchList.size}\n")
        val seen = mutableSetOf<Int>()
        var parsedCount = 0
        var skippedNo = 0; var skippedDup = 0; var skippedBlank = 0
        for (node in matchList) {
            val o = node.asObject()
            if (o == null) { log.append("  node not object\n"); continue }
            val matchNo = o.intOrNull("matchNum")
            if (matchNo == null) { log.append("  matchNo null! keys=${o.keys}\n"); skippedNo++; continue }
            if (matchNo !in 1..14) { log.append("  matchNo=$matchNo not in 1..14\n"); continue }
            if (!seen.add(matchNo)) { skippedDup++; continue }
            val home = o.stringOrNull("masterTeamAllName")?.trim().orEmpty()
            val away = o.stringOrNull("guestTeamAllName")?.trim().orEmpty()
            log.append("  matchNo=$matchNo home='$home' away='$away'\n")
            if (home.isBlank() || away.isBlank()) {
                log.append("    -> BLANK, skipped\n")
                skippedBlank++; continue
            }
            parsedCount++
        }
        log.append("Total parsed=$parsedCount, skippedNo=$skippedNo, skippedDup=$skippedDup, skippedBlank=$skippedBlank\n")
        java.io.File("/tmp/test_debug.log").writeText(log.toString())

        val list = SportteryAdapter.parseRawMatches(realJson)
        assertEquals("should parse all 14 matches, got ${list.size}\nLog:\n${log}", 14, list.size)
        assertEquals(1, list.first().matchNo)
        assertEquals(14, list.last().matchNo)
    }

    @Test
    fun miniJsonParsesRealApiChinese() {
        val f = java.io.File("/tmp/sfc_api.json")
        org.junit.Assume.assumeTrue("local fixture /tmp/sfc_api.json not present", f.exists())
        val realJson = f.readText()
        val root = try {
            MiniJson.parse(realJson).asObject()
        } catch (e: Exception) {
            System.err.println("MiniJson.parse FAILED: ${e.javaClass.simpleName}: ${e.message}")
            e.printStackTrace()
            throw e
        }
        assertNotNull(root)
        val value = root!!["value"].asObject()
        assertNotNull(value)
        val sfclist = value!!["sfclist"].asArray()
        assertNotNull(sfclist)
        assertTrue(sfclist!!.isNotEmpty())
        val issue = sfclist.first().asString()
        assertNotNull(issue)
        assertTrue(issue!!.isNotBlank())

        val sfcMatch = value["sfcMatch"].asObject()
        assertNotNull(sfcMatch)
        val matchList = sfcMatch!!["matchList"].asArray()
        assertNotNull(matchList)
        assertEquals(14, matchList!!.size)
    }
}
