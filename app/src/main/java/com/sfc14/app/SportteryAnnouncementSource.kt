package com.sfc14.app

import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URL
import java.io.File

data class OfficialSfcFixture(
    val issue: String,
    val number: Int,
    val competition: String,
    val homeTeam: String,
    val awayTeam: String,
    val matchDate: String,
    val homeOdds: Double? = null,
    val drawOdds: Double? = null,
    val awayOdds: Double? = null
)

data class OfficialSfcIssue(
    val issue: String,
    val fixtures: List<OfficialSfcFixture>,
    val sourceUrl: String,
    val cached: Boolean = false
) {
    init {
        require(fixtures.size == 14) { "期次必须包含恰好14场，实际${fixtures.size}场" }
        require(fixtures.map { it.number }.sorted() == (1..14).toList()) { "场次序号不完整或重复" }
        require(fixtures.all { it.issue == issue })
    }
}

/** Free official announcement reader. All network calls must run off the UI thread. */
object SportteryAnnouncementSource {
    private const val INDEX_URL = "https://www.sporttery.cn/ctzc/zcgg/"
    private val issuePattern = Regex("第\\s*(\\d{5})\\s*期")
    private val datePattern = Regex("(20\\d{2})[-年/](\\d{1,2})[-月/](\\d{1,2})日?(?:\\s*(\\d{1,2}:\\d{2}))?")

    /** Discovers the newest announcement from the official traditional-football notice index. */
    fun fetchLatestIssue(cacheDirectory: File? = null): OfficialSfcIssue {
        return try {
            fetchLatestIssueOnline(cacheDirectory)
        } catch (error: Exception) {
            val cached = cacheDirectory?.let { readCachedIssue(it) }
            cached ?: throw error
        }
    }

    private fun fetchLatestIssueOnline(cacheDirectory: File?): OfficialSfcIssue {
        val index = getHtml(INDEX_URL)
        val doc = Jsoup.parse(index, INDEX_URL)
        val candidates = doc.select("a[href]").mapNotNull { a ->
            val title = a.text().trim()
            val href = a.absUrl("href")
            if (title.contains("竞猜场次安排") && isOfficialUrl(href)) href else null
        }.distinct().take(12)
        require(candidates.isNotEmpty()) { "官方公告列表暂时无法读取或页面结构已变化" }

        var lastError: Exception? = null
        for (articleUrl in candidates) {
            try {
                val html = getHtml(articleUrl)
                val issues = issuePattern.findAll(Jsoup.parse(html).text())
                    .map { it.groupValues[1] }.distinct().toList()
                for (issue in issues) {
                    try {
                        val parsed = parse(html, issue, articleUrl)
                        cacheIssue(cacheDirectory, issue, articleUrl, html)
                        return parsed
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IllegalStateException(
            "已访问官方公告列表，但没有解析出完整14场：${lastError?.message ?: "未知原因"}"
        )
    }

    private fun cacheIssue(directory: File?, issue: String, url: String, html: String) {
        if (directory == null) return
        runCatching {
            directory.mkdirs()
            File(directory, "latest_sfc_issue.txt").writeText(issue + "\n" + url, Charsets.UTF_8)
            val temporary = File(directory, "latest_sfc_issue.html.tmp")
            temporary.writeText(html, Charsets.UTF_8)
            val target = File(directory, "latest_sfc_issue.html")
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
        }
    }

    private fun readCachedIssue(directory: File): OfficialSfcIssue? = runCatching {
        val metadata = File(directory, "latest_sfc_issue.txt")
            .takeIf { it.isFile }?.readLines(Charsets.UTF_8) ?: return@runCatching null
        val issue = metadata.getOrNull(0)?.trim().orEmpty()
        val url = metadata.getOrNull(1)?.trim().orEmpty()
        val htmlFile = File(directory, "latest_sfc_issue.html")
        if (!issue.matches(Regex("\\d{5}")) || !isOfficialUrl(url) ||
            !htmlFile.isFile || htmlFile.length() == 0L
        ) return@runCatching null
        parse(htmlFile.readText(Charsets.UTF_8), issue, url).copy(cached = true)
    }.getOrNull()

    fun fetch(issue: String, articleUrl: String): OfficialSfcIssue {
        require(issue.matches(Regex("\\d{5}"))) { "期号必须是5位数字" }
        require(isOfficialUrl(articleUrl)) { "只允许访问中国竞彩网官方域名" }
        return parse(getHtml(articleUrl), issue, articleUrl)
    }

    fun parse(html: String, issue: String, sourceUrl: String = ""): OfficialSfcIssue {
        require(issue.matches(Regex("\\d{5}"))) { "期号必须是5位数字" }
        val doc = Jsoup.parse(html)
        // Parse the whole article table: the same issue number may appear in
        // both the attachment heading and the first table row.
        val parsed = parseRows(doc, issue)
        if (parsed.size != 14 || parsed.map { it.number }.toSet().size != 14) {
            throw IllegalArgumentException("第${issue}期未能解析出完整14场，实际识别${parsed.size}场")
        }
        return OfficialSfcIssue(issue, parsed.sortedBy { it.number }, sourceUrl)
    }

    private fun parseRows(doc: org.jsoup.nodes.Document, issue: String): List<OfficialSfcFixture> {
        val rows = doc.select("tr")
        val result = linkedMapOf<Int, OfficialSfcFixture>()
        var currentCompetition = ""
        var inTargetIssue = false
        for (row in rows) {
            val cells = row.select("th,td").map { it.text().trim() }
            if (cells.isEmpty()) continue
            val rowIssue = cells.firstNotNullOfOrNull { cell ->
                issuePattern.find(cell)?.groupValues?.get(1)
            }
            if (rowIssue != null) inTargetIssue = rowIssue == issue
            if (!inTargetIssue) continue

            val numberIndex = cells.indexOfFirst { it.matches(Regex("^(1[0-4]|[1-9])$")) }
            if (numberIndex < 0 || numberIndex + 2 >= cells.size) {
                cells.firstOrNull()?.takeIf { it.isNotBlank() }?.let { currentCompetition = it }
                continue
            }
            val number = cells[numberIndex].toIntOrNull() ?: continue
            val home = cells.getOrNull(numberIndex + 1).orEmpty()
            val away = cells.getOrNull(numberIndex + 2).orEmpty()
            val dateCell = cells.drop(numberIndex + 3).firstOrNull { datePattern.containsMatchIn(it) }
                ?: cells.firstOrNull { datePattern.containsMatchIn(it) }
            val date = dateCell?.let { extractOfficialDateTime(it) } ?: continue
            if (home.isBlank() || away.isBlank() || home == away) continue
            val competition = cells.take(numberIndex).lastOrNull()
                ?.takeIf { it.isNotBlank() && it !in setOf("期号", "赛制", "序号", "主队", "客队") }
                ?: currentCompetition
            currentCompetition = competition
            require(!result.containsKey(number)) {
                "第${issue}期出现重复场次编号：第${number}场，拒绝使用不完整或冲突的公告数据"
            }
            result[number] = OfficialSfcFixture(issue, number, competition, home, away, date)
        }
        return result.values.toList()
    }

    /**
     * Preserves a kickoff time when the official notice publishes one.
     * Date-only rows stay date-only and are never promoted to a fake timestamp.
     */
    internal fun extractOfficialDateTime(cell: String): String? {
        val match = datePattern.find(cell) ?: return null
        val year = match.groupValues[1]
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31) return null
        val date = "$year-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
        val time = match.groupValues.getOrNull(4).orEmpty()
        return if (time.isNotBlank()) "${date}T$time:00" else date
    }

    private fun getHtml(address: String): String {
        require(isOfficialUrl(address)) { "非官方域名" }
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
        }
        try {
            val status = connection.responseCode
            require(isOfficialUrl(connection.url.toString())) { "官方公告跳转到了非官方域名，已阻止读取" }
            require(status in 200..299) { "官方公告请求失败：HTTP $status" }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun isOfficialUrl(address: String): Boolean = try {
        val url = URL(address)
        url.protocol == "https" && (url.host == "sporttery.cn" || url.host.endsWith(".sporttery.cn"))
    } catch (_: Exception) { false }
}
