package com.sfc14.app

import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URL

data class OfficialSfcFixture(
    val issue: String,
    val number: Int,
    val competition: String,
    val homeTeam: String,
    val awayTeam: String,
    val matchDate: String
)

data class OfficialSfcIssue(
    val issue: String,
    val fixtures: List<OfficialSfcFixture>,
    val sourceUrl: String
) {
    init {
        require(fixtures.size == 14) { "期次必须包含恰好14场，实际${fixtures.size}场" }
        require(fixtures.map { it.number }.sorted() == (1..14).toList()) {
            "场次序号不完整或重复"
        }
        require(fixtures.all { it.issue == issue })
    }
}

/** Call fetch() from a worker thread, never from Android's main thread. */
object SportteryAnnouncementSource {
    private val issuePattern = Regex("第\\s*(\\d{5})\\s*期")
    private val datePattern = Regex("20\\d{2}-\\d{2}-\\d{2}")

    fun fetch(issue: String, articleUrl: String): OfficialSfcIssue {
        require(issue.matches(Regex("\\d{5}"))) { "期号必须是5位数字" }
        val url = URL(articleUrl)
        require(url.protocol == "https" && (url.host == "sporttery.cn" || url.host.endsWith(".sporttery.cn"))) {
            "只允许访问中国竞彩网官方域名"
        }
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "SFC14-Android/1.0 (official announcement reader)")
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
        }
        try {
            val status = connection.responseCode
            require(status in 200..299) { "官方公告请求失败：HTTP $status" }
            val html = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return parse(html, issue, articleUrl)
        } finally {
            connection.disconnect()
        }
    }

    fun parse(html: String, issue: String, sourceUrl: String = ""): OfficialSfcIssue {
        require(issue.matches(Regex("\\d{5}"))) { "期号必须是5位数字" }
        val raw = Jsoup.parse(html).html()
        val markers = issuePattern.findAll(raw).filter { it.groupValues[1] == issue }.toList()
        require(markers.isNotEmpty()) { "公告中没有找到第${issue}期" }

        for (marker in markers) {
            val start = marker.range.first
            val nextIssue = issuePattern.find(raw, marker.range.last + 1)
            val end = nextIssue?.range?.first ?: raw.length
            val section = Jsoup.parse(raw.substring(start, end))
            val parsed = parseRows(section, issue)
            if (parsed.size == 14 && parsed.map { it.number }.toSet().size == 14) {
                return OfficialSfcIssue(issue, parsed.sortedBy { it.number }, sourceUrl)
            }
        }
        throw IllegalArgumentException("未能从官方公告中解析出完整14场，请检查公告格式或期号")
    }

    private fun parseRows(section: org.jsoup.nodes.Document, issue: String): List<OfficialSfcFixture> {
        val result = linkedMapOf<Int, OfficialSfcFixture>()
        for (row in section.select("tr")) {
            val cells = row.select("th,td").map { it.text().trim() }.filter { it.isNotEmpty() }
            if (cells.size < 4) continue
            val numberIndex = cells.indexOfFirst { it.matches(Regex("1[0-4]|[1-9]")) }
            if (numberIndex < 0 || numberIndex + 2 >= cells.size) continue
            val number = cells[numberIndex].toIntOrNull() ?: continue
            if (number !in 1..14) continue
            val date = cells.firstNotNullOfOrNull { datePattern.find(it)?.value } ?: continue
            val home = cells[numberIndex + 1]
            val away = cells[numberIndex + 2]
            if (home.isBlank() || away.isBlank() || home == away) continue
            val competition = cells.take(numberIndex).lastOrNull()
                ?.takeUnless { it.matches(Regex("赛制|序号|主队|客队|比赛日期")) } ?: ""
            result[number] = OfficialSfcFixture(issue, number, competition, home, away, date)
        }
        return result.values.toList()
    }
}
