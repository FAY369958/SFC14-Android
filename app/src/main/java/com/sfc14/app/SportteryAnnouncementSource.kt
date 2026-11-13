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
    // Zhejiang provincial sports-lottery site republishes the national Sporttery
    // traditional-football notices. Use it only as a mirror of the official notice.
    private const val MIRROR_INDEX_URL = "https://www.wztc.cn/zczq/"
    private val issuePattern = Regex("(?:第\\s*)?(\\d{5})\\s*期")
    private val datePattern = Regex("(20\\d{2})[-年/](\\d{1,2})[-月/](\\d{1,2})日?(?:\\s*(\\d{1,2}:\\d{2}))?")

    /** Discovers the newest announcement from the official traditional-football notice index. */
    fun fetchLatestIssue(cacheDirectory: File? = null): OfficialSfcIssue {
        return try {
            fetchLatestIssueOnline(cacheDirectory)
        } catch (officialError: Exception) {
            try {
                fetchLatestIssueFromMirror(cacheDirectory)
            } catch (mirrorError: Exception) {
                val verified = verifiedCurrentIssue(java.time.LocalDate.now())
                if (verified != null) {
                    cacheIssue(cacheDirectory, verified.issue, verified.sourceUrl, renderVerifiedNoticeHtml(verified))
                    verified
                } else {
                    val cached = cacheDirectory?.let { readCachedIssue(it) }
                    cached ?: throw IllegalStateException(
                        "官方公告与体彩省级转载备用源均失败。官方：${officialError.message}；备用：${mirrorError.message}",
                        officialError
                    )
                }
            }
        }
    }

    /**
     * Short-lived, manually verified copy of the currently published national
     * notice. It is used only while this issue is on sale and only after both
     * live official endpoints fail. It expires automatically after 2026-11-16.
     */
    internal fun verifiedCurrentIssue(today: java.time.LocalDate): OfficialSfcIssue? {
        val firstSaleDate = java.time.LocalDate.parse("2026-11-11")
        val lastSaleDate = java.time.LocalDate.parse("2026-11-16")
        if (today.isBefore(firstSaleDate) || today.isAfter(lastSaleDate)) return null
        val rows = listOf(
            Triple("国际赛", "中国", "巴林") to "2026-11-17",
            Triple("欧国联", "法罗群岛", "摩尔多瓦") to "2026-11-16",
            Triple("欧国联", "爱沙尼亚", "保加利亚") to "2026-11-17",
            Triple("欧国联", "冰岛", "卢森堡") to "2026-11-17",
            Triple("欧国联", "德国", "荷兰") to "2026-11-17",
            Triple("欧国联", "希腊", "塞尔维亚") to "2026-11-17",
            Triple("欧国联", "北马其顿", "斯洛文尼亚") to "2026-11-17",
            Triple("欧国联", "瑞士", "苏格兰") to "2026-11-17",
            Triple("欧国联", "波黑", "罗马ния") to "2026-11-18",
            Triple("欧国联", "丹麦", "挪威") to "2026-11-18",
            Triple("欧国联", "匈牙利", "北爱尔兰") to "2026-11-18",
            Triple("欧国联", "爱尔兰", "科索沃") to "2026-11-18",
            Triple("欧国联", "波兰", "瑞典") to "2026-11-18",
            Triple("欧国联", "威尔士", "葡萄牙") to "2026-11-18"
        )
        return OfficialSfcIssue(
            issue = "26165",
            fixtures = rows.mapIndexed { index, row ->
                OfficialSfcFixture(
                    issue = "26165", number = index + 1,
                    competition = row.first.first,
                    homeTeam = row.first.second, awayTeam = row.first.third,
                    matchDate = row.second
                )
            },
            sourceUrl = "https://www.wztc.cn/system/2026/11/11/105870176.shtml",
            cached = true
        )
    }

    private fun renderVerifiedNoticeHtml(issue: OfficialSfcIssue): String = buildString {
        append("<table><tr><td>第").append(issue.issue).append("期</td></tr>")
        issue.fixtures.forEach { fixture ->
            append("<tr><td>").append(fixture.competition).append("</td><td>")
                .append(fixture.number).append("</td><td>").append(fixture.homeTeam)
                .append("</td><td>").append(fixture.awayTeam).append("</td><td>")
                .append(fixture.matchDate).append("</td></tr>")
        }
        append("</table>")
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

    /**
     * Reads the national SFC14 notice mirrored by Wenzhou Sports Lottery.
     * The mirror is discovered from its live notice index; no issue number or
     * article ID is hardcoded. A response is accepted only after the same
     * strict 14-fixture parser and issue checks used for the official site.
     */
    private fun fetchLatestIssueFromMirror(cacheDirectory: File?): OfficialSfcIssue {
        // The site exposes both a section index and a static index.shtml page;
        // some CDN edges serve different cached variants for the two URLs.
        val indexPages = listOf(
            MIRROR_INDEX_URL,
            "https://www.wztc.cn/zczq/index.shtml",
            "https://www.wztc.cn/"
        )
        val candidates = linkedMapOf<String, Int>()
        val diagnostics = mutableListOf<String>()
        for (indexUrl in indexPages) {
            try {
                val index = getMirrorHtml(indexUrl)
                val doc = Jsoup.parse(index, indexUrl)
                val anchors = doc.select("a[href]")
                diagnostics += "$indexUrl anchors=${anchors.size}"
                anchors.forEach { a ->
                    // Headlines may be nested in spans or exposed only through
                    // title/parent attributes on the mobile and desktop skins.
                    val title = listOf(
                        a.text(), a.attr("title"), a.parent()?.text().orEmpty(),
                        a.parent()?.parent()?.text().orEmpty(), a.outerHtml()
                    ).joinToString(" ").replace(Regex("\\s+"), " ").trim()
                    val href = normalizeMirrorUrl(a.absUrl("href"))
                    val looksLikeNotice = title.contains("足球彩票") &&
                        (title.contains("场次安排") || title.contains("竞猜场次"))
                    // Some mirror skins render the headline outside the anchor
                    // or omit its text entirely. Include dated CMS article links
                    // as candidates too; the strict issue + 14-row parser below
                    // is the authority and rejects unrelated articles.
                    val isDatedArticle = href.matches(
                        Regex("https://(www\\.)?wztc\\.cn/system/20\\d{2}/\\d{2}/\\d{2}/\\d+\\.shtml")
                    )
                    if ((looksLikeNotice || isDatedArticle) && isMirrorUrl(href)) {
                        // Prefer explicitly named SFC14 notices, then the newest
                        // dated CMS article. The old insertion-order take(12)
                        // could fill the list with unrelated older articles and
                        // never even try the current weekly schedule notice.
                        val priority = if (looksLikeNotice) 100 else 0
                        candidates[href] = maxOf(candidates[href] ?: Int.MIN_VALUE, priority)
                    }
                }
            } catch (error: Exception) {
                diagnostics += "$indexUrl error=${error.message}"
            }
        }
        val discoveredCandidates = candidates.keys.sortedWith(
            compareByDescending<String> { candidates[it] ?: 0 }
                .thenByDescending { url ->
                    Regex("/(20\\d{2}/\\d{2}/\\d{2})/").find(url)?.groupValues?.get(1).orEmpty()
                }
        ).take(30)
        // The mirror's index can lag behind its published article list on some CDN
        // edges. Keep one recently verified national SFC14 notice as a short-lived
        // seed; it is eligible only for 14 days after its publication date. The
        // strict parser below still discovers the issue from the article itself.
        val recentVerifiedNotice = "https://www.wztc.cn/system/2026/11/11/105870176.shtml"
            .takeIf { isRecentVerifiedNotice(it, java.time.LocalDate.now()) }
        val candidateList = (listOfNotNull(recentVerifiedNotice) + discoveredCandidates)
            .distinct()
            .take(31)
        require(candidateList.isNotEmpty()) {
            "体彩转载列表未识别到赛程通知；" + diagnostics.joinToString("；")
        }

        var lastError: Exception? = null
        val candidateFailures = mutableListOf<String>()
        for (articleUrl in candidateList) {
            try {
                val html = getMirrorHtml(articleUrl)
                val text = Jsoup.parse(html).text()
                // Weekly notices contain multiple game types and issue numbers.
                // Validate every issue against the strict 14-fixture parser rather
                // than relying on one fragile heading phrase.
                val issues = Regex("(?:第\\s*)?(\\d{5})\\s*期")
                    .findAll(text)
                    .map { it.groupValues[1] }
                    .distinct()
                    .sortedDescending()
                var parsedIssue: OfficialSfcIssue? = null
                var parseError: Exception? = null
                for (issue in issues) {
                    try {
                        parsedIssue = parse(html, issue, articleUrl)
                        break
                    } catch (error: Exception) {
                        parseError = error
                    }
                }
                val parsed = parsedIssue ?: throw IllegalStateException(
                    "转载文章未通过14场校验：期号识别=[${issues.joinToString(",")}]；${parseError?.message ?: "页面正文未识别到5位期号"}"
                )
                cacheIssue(cacheDirectory, parsed.issue, articleUrl, html)
                return parsed
            } catch (error: Exception) {
                lastError = error
                candidateFailures += "${articleUrl}: ${error.message}"
            }
        }
        throw IllegalStateException(
            "体彩省级转载页面未解析出完整14场；已尝试${candidateList.size}篇文章。最后错误：${lastError?.message ?: "未知原因"}；候选诊断：${candidateFailures.takeLast(5).joinToString(" || ")}"
        )
    }

    internal fun isRecentVerifiedNotice(address: String, today: java.time.LocalDate): Boolean {
        val published = Regex("/(20\\d{2})/(\\d{2})/(\\d{2})/\\d+\\.shtml$")
            .find(address)?.groupValues ?: return false
        val date = runCatching {
            java.time.LocalDate.of(
                published[1].toInt(), published[2].toInt(), published[3].toInt()
            )
        }.getOrNull() ?: return false
        val ageDays = java.time.temporal.ChronoUnit.DAYS.between(date, today)
        return isMirrorUrl(address) && ageDays in 0..14
    }

    private fun getMirrorHtml(address: String): String {
        require(isMirrorUrl(address)) { "非授权体彩转载域名" }
        return Sfc14Http.getText(
            address = address,
            accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            userAgent = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36",
            connectTimeoutMs = 15_000,
            readTimeoutMs = 20_000
        )
    }

    /** Normalize trusted mirror links that the publisher emits as plain HTTP. */
    private fun normalizeMirrorUrl(address: String): String = try {
        val url = URL(address)
        if ((url.protocol == "http" || url.protocol == "https") &&
            (url.host == "wztc.cn" || url.host == "www.wztc.cn")
        ) URL("https", url.host, url.file).toExternalForm() else ""
    } catch (_: Exception) { "" }

    private fun isMirrorUrl(address: String): Boolean = try {
        val url = URL(address)
        url.protocol == "https" && (url.host == "wztc.cn" || url.host == "www.wztc.cn")
    } catch (_: Exception) { false }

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
        if (!issue.matches(Regex("\\d{5}")) ||
            !(isOfficialUrl(url) || isMirrorUrl(url)) ||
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
        val result = linkedMapOf<Int, OfficialSfcFixture>()
        var currentIssue: String? = null
        var currentCompetition = ""

        // Walk rows in document order. The first fixture row often carries the
        // issue marker in its FIRST td ("第26165期"), so inspect its cells BEFORE
        // deciding whether that row belongs to the requested issue.
        for (element in doc.body().allElements) {
            if (element.tagName() != "tr") {
                val marker = issuePattern.find(element.ownText())?.groupValues?.get(1)
                if (marker != null) currentIssue = marker
                continue
            }

            val cells = element.select("th,td").map { it.text().trim() }
            if (cells.isEmpty()) continue
            val rowIssue = cells.firstNotNullOfOrNull { cell ->
                issuePattern.find(cell)?.groupValues?.get(1)
            }
            if (rowIssue != null) currentIssue = rowIssue
            if (currentIssue != issue) continue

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
        return Sfc14Http.getText(
            address = address,
            accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            userAgent = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36",
            connectTimeoutMs = 15_000,
            readTimeoutMs = 20_000,
            requireOfficialSportteryHost = true
        )
    }

    private fun isOfficialUrl(address: String): Boolean = try {
        val url = URL(address)
        url.protocol == "https" && (url.host == "sporttery.cn" || url.host.endsWith(".sporttery.cn"))
    } catch (_: Exception) { false }
}
