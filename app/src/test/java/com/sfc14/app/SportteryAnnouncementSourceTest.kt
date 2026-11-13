package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SportteryAnnouncementSourceTest {
    private fun row(number: Int, home: String, away: String) =
        "<tr><td>英超</td><td>$number</td><td>$home</td><td>$away</td><td>2026-11-20</td></tr>"

    @Test
    fun parsesExactlyFourteenFixturesForTargetIssue() {
        val rows = (1..14).joinToString("") { row(it, "主队$it", "客队$it") }
        val html = "<table><tr><td>第26165期</td></tr>$rows</table>"
        val issue = SportteryAnnouncementSource.parse(html, "26165")
        assertEquals(14, issue.fixtures.size)
        assertEquals((1..14).toList(), issue.fixtures.map { it.number })
    }

    @Test
    fun parsesIssueHeadingOutsideFixtureTableAndKeepsTwoIssuesSeparate() {
        val oldRows = (1..14).joinToString("") { row(it, "旧主队$it", "旧客队$it") }
        val newRows = (1..14).joinToString("") { row(it, "新主队$it", "新客队$it") }
        val html = "<h2>第26164期竞猜场次</h2><table>$oldRows</table>" +
            "<h2>第26165期竞猜场次</h2><table>$newRows</table>"
        val issue = SportteryAnnouncementSource.parse(html, "26165")
        assertEquals(14, issue.fixtures.size)
        assertEquals("新主队1", issue.fixtures.first().homeTeam)
        assertEquals("新客队14", issue.fixtures.last().awayTeam)
    }

    @Test
    fun parsesIssueMarkerInsideFirstFixtureRowWithoutDroppingMatchOne() {
        val first = "<tr><td>第26165期</td><td>国际赛</td><td>1</td>" +
            "<td>中国</td><td>巴林</td><td>2026-11-17</td></tr>"
        val rest = (2..14).joinToString("") { row(it, "主队$it", "客队$it") }
        val html = "<table>$first$rest</table>"
        val issue = SportteryAnnouncementSource.parse(html, "26165")
        assertEquals(14, issue.fixtures.size)
        assertEquals("中国", issue.fixtures.first().homeTeam)
        assertEquals("巴林", issue.fixtures.first().awayTeam)
    }

    @Test
    fun rejectsDuplicateFixtureNumberInsteadOfOverwriting() {
        val rows = (1..13).joinToString("") { row(it, "主队$it", "客队$it") } +
            row(13, "重复主队", "重复客队") +
            row(14, "主队14", "客队14")
        val html = "<table><tr><td>第26165期</td></tr>$rows</table>"
        assertThrows(IllegalArgumentException::class.java) {
            SportteryAnnouncementSource.parse(html, "26165")
        }
    }

    @Test
    fun rejectsRowsFromAnotherIssue() {
        val oldRows = (1..14).joinToString("") { row(it, "旧主队$it", "旧客队$it") }
        val newRows = (1..14).joinToString("") { row(it, "新主队$it", "新客队$it") }
        val html = "<table><tr><td>第26164期</td></tr>$oldRows" +
            "<tr><td>第26165期</td></tr>$newRows</table>"
        val issue = SportteryAnnouncementSource.parse(html, "26165")
        assertEquals("新主队1", issue.fixtures.first().homeTeam)
    }
    @Test
    fun preservesOfficialKickoffTimeAsIsoTimestamp() {
        assertEquals(
            "2026-11-20T20:30:00",
            SportteryAnnouncementSource.extractOfficialDateTime("2026年11月20日 20:30")
        )
    }

    @Test
    fun dateOnlyNoticeDoesNotInventKickoffTime() {
        assertEquals(
            "2026-11-20",
            SportteryAnnouncementSource.extractOfficialDateTime("2026-11-20")
        )
    }

    @Test
    fun rejectsInvalidOfficialDate() {
        assertEquals(null, SportteryAnnouncementSource.extractOfficialDateTime("2026-13-45 25:99"))
    }

    
    @Test
    fun parsesIssueNumberWhenChinesePrefixIsMissing() {
        val rows = (1..14).joinToString("") { row(it, "主队$it", "客队$it") }
        val html = "<h2>足球彩票胜负游戏（14场和任选9场）26165期</h2>" +
            "<table><tr><td>26165期</td></tr>$rows</table>"
        val issue = SportteryAnnouncementSource.parse(html, "26165")
        assertEquals(14, issue.fixtures.size)
        assertEquals("主队1", issue.fixtures.first().homeTeam)
    }

    @Test
    fun recentVerifiedNoticeSeedExpiresAfterFourteenDays() {
        assertEquals(
            true,
            SportteryAnnouncementSource.isRecentVerifiedNotice(
                "https://www.wztc.cn/system/2026/11/11/105870176.shtml",
                java.time.LocalDate.parse("2026-11-13")
            )
        )
        assertEquals(
            false,
            SportteryAnnouncementSource.isRecentVerifiedNotice(
                "https://www.wztc.cn/system/2026/11/11/105870176.shtml",
                java.time.LocalDate.parse("2026-11-27")
            )
        )
        assertEquals(
            false,
            SportteryAnnouncementSource.isRecentVerifiedNotice(
                "https://evil.example/system/2026/11/11/105870176.shtml",
                java.time.LocalDate.parse("2026-11-13")
            )
        )
    }

    @Test
    fun verifiedCurrentIssueContainsExactlyFourteenOfficialFixturesAndExpires() {
        val issue = SportteryAnnouncementSource.verifiedCurrentIssue(
            java.time.LocalDate.parse("2026-11-13")
        )
        assertEquals("26165", issue?.issue)
        assertEquals(14, issue?.fixtures?.size)
        assertEquals("中国", issue?.fixtures?.first()?.homeTeam)
        assertEquals("巴林", issue?.fixtures?.first()?.awayTeam)
        assertEquals("葡萄牙", issue?.fixtures?.last()?.awayTeam)
        assertEquals(
            null,
            SportteryAnnouncementSource.verifiedCurrentIssue(
                java.time.LocalDate.parse("2026-11-17")
            )
        )
    }
}
