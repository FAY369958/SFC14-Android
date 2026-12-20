package com.openai.sfc14

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Best-effort secondary odds source (500.com).
 *
 * Official sporttery odds are preferred. When official odds are missing for a
 * match, this source tries to find a matching 500.com fixture (by date + team
 * name overlap) and uses its market-average European odds.
 *
 * Failures are silent per match: the original match is returned unchanged.
 */
object FiveHundredOddsSource {

    private const val SCHEDULE_URL = "https://live.500.com/wanchang.php?e="
    private const val ODDS_URL = "https://odds.500.com/fenxi1/json/ouzhi.php"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    data class EnrichResult(
        val matches: List<SportteryAdapter.RawMatch>,
        val filled: Int,
        val attempted: Int,
        val message: String
    )

    fun enrichMissingOdds(
        matches: List<SportteryAdapter.RawMatch>,
        fetcher: TextFetcher? = null, // 保留签名兼容；实际使用专用HTTP请求（500需要特定headers/GBK）
        timeoutMs: Int = 12000
    ): EnrichResult {
        val missing = matches.filter { !it.hasOdds }
        if (missing.isEmpty()) {
            return EnrichResult(matches, filled = 0, attempted = 0, message = "官方赔率完整，无需补充")
        }

        val byDate = linkedMapOf<String, MutableList<Row>>()
        val dates = missing.mapNotNull { kickoffDate(it.kickoff) }
            .flatMap { d -> listOf(d, addDays(d, -1), addDays(d, 1)) }
            .distinct()
        for (date in dates) {
            val rows = fetchScheduleRows(date, timeoutMs)
            if (rows.isNotEmpty()) byDate[date] = rows.toMutableList()
        }
        if (byDate.isEmpty()) {
            return EnrichResult(matches, filled = 0, attempted = missing.size, message = "500.com赛程不可用，保留官方数据")
        }

        var filled = 0
        val out = matches.map { m ->
            if (m.hasOdds) return@map m
            val d = kickoffDate(m.kickoff)
            val candidates = if (d == null) {
                byDate.values.flatten()
            } else {
                listOfNotNull(byDate[d], byDate[addDays(d, -1)], byDate[addDays(d, 1)]).flatten()
            }
            val fid = matchFid(m.home, m.away, candidates) ?: return@map m
            val odds = fetchOdds(fid, timeoutMs) ?: return@map m
            filled++
            m.copy(oddsHome = odds.first, oddsDraw = odds.second, oddsAway = odds.third)
        }
        val msg = if (filled > 0) "500.com补齐赔率 $filled/${missing.size} 场" else "500.com未能补齐缺失赔率(${missing.size}场)"
        return EnrichResult(out, filled = filled, attempted = missing.size, message = msg)
    }

    private data class Row(val fid: String, val text: String)

    private fun fetchScheduleRows(date: String, timeoutMs: Int): List<Row> {
        val html = httpGet(SCHEDULE_URL + date, timeoutMs, referer = "https://live.500.com/", gbk = true) ?: return emptyList()
        val trRegex = Regex("""<tr\s+id="a(\d+)"[^>]*>(.*?)</tr>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        return trRegex.findAll(html).mapNotNull { m ->
            val fid = m.groupValues[1]
            val plain = m.groupValues[2]
                .replace(Regex("<[^>]+>"), " ")
                .replace("&nbsp;", " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (plain.isBlank()) null else Row(fid, plain)
        }.toList()
    }

    private fun fetchOdds(fid: String, timeoutMs: Int): Triple<Double, Double, Double>? {
        val url = "$ODDS_URL?fid=$fid&cid=0&r=1&type=europe"
        val body = httpGet(url, timeoutMs, referer = "https://odds.500.com/", gbk = false) ?: return null
        return try {
            val arr = MiniJson.parse(body).asArray() ?: return parseOddsLoose(body)
            val first = arr.firstOrNull()?.asArray() ?: return parseOddsLoose(body)
            val h = first.getOrNull(0)?.asDouble()
            val d = first.getOrNull(1)?.asDouble()
            val a = first.getOrNull(2)?.asDouble()
            if (h != null && d != null && a != null && h > 1.0 && d > 1.0 && a > 1.0) Triple(h, d, a) else parseOddsLoose(body)
        } catch (_: Exception) {
            parseOddsLoose(body)
        }
    }

    private fun parseOddsLoose(body: String): Triple<Double, Double, Double>? {
        val m = Regex("""\[\s*([0-9]+(?:\.[0-9]+)?)\s*,\s*([0-9]+(?:\.[0-9]+)?)\s*,\s*([0-9]+(?:\.[0-9]+)?)\s*,""")
            .find(body) ?: return null
        val h = m.groupValues[1].toDoubleOrNull() ?: return null
        val d = m.groupValues[2].toDoubleOrNull() ?: return null
        val a = m.groupValues[3].toDoubleOrNull() ?: return null
        return if (h > 1.0 && d > 1.0 && a > 1.0) Triple(h, d, a) else null
    }

    private fun matchFid(home: String, away: String, rows: List<Row>): String? {
        val nh = norm(home)
        val na = norm(away)
        if (nh.isBlank() || na.isBlank()) return null
        var best: String? = null
        var bestScore = 0.0
        for (r in rows) {
            val txt = norm(r.text)
            if (nh.length >= 2 && na.length >= 2 && txt.contains(nh) && txt.contains(na)) {
                val i = txt.indexOf(nh)
                val j = txt.indexOf(na)
                if (j > i) return r.fid
            }
            val sh = overlap(nh, txt)
            val sa = overlap(na, txt)
            val score = sh + sa
            if (sh >= 0.75 && sa >= 0.75 && score > bestScore) {
                best = r.fid
                bestScore = score
            }
        }
        return best
    }

    private fun norm(s: String): String {
        return s.lowercase(Locale.ROOT)
            .replace(Regex("[\\s\\u3000()（）\\-\\[\\]·.]"), "")
            .replace("足球俱乐部", "")
            .replace("俱乐部", "")
            .replace("fc", "")
            .replace("afc", "")
    }

    private fun overlap(needle: String, hay: String): Double {
        if (needle.isEmpty()) return 0.0
        val a = needle.toSet()
        val b = hay.toSet()
        val inter = a.count { it in b }
        return inter.toDouble() / a.size.toDouble()
    }

    private fun kickoffDate(kickoff: String?): String? {
        val s = kickoff?.trim() ?: return null
        val m = Regex("""(\d{4}-\d{2}-\d{2})""").find(s) ?: return null
        return m.groupValues[1]
    }

    private fun addDays(date: String, days: Int): String {
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            val d = fmt.parse(date) ?: return date
            fmt.format(java.util.Date(d.time + days * 86400000L))
        } catch (_: Exception) {
            date
        }
    }

    private fun httpGet(url: String, timeoutMs: Int, referer: String, gbk: Boolean): String? {
        var conn: HttpURLConnection? = null
        return try {
            val uri = URI(url)
            val proxy = envProxy()
            val opened = if (proxy != null) uri.toURL().openConnection(proxy) else uri.toURL().openConnection()
            conn = opened as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.setRequestProperty("Referer", referer)
            if (url.contains("ouzhi.php")) {
                conn.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { input ->
                val bos = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    bos.write(buf, 0, n)
                    if (bos.size() > 2 * 1024 * 1024) break
                }
                bos.toByteArray()
            }
            if (bytes.isEmpty()) return null
            if (gbk) {
                try {
                    val s = String(bytes, charset("GB18030"))
                    if (s.any { it.code in 0x4E00..0x9FFF } || s.contains("<tr")) s else String(bytes, Charsets.UTF_8)
                } catch (_: Exception) {
                    String(bytes, Charsets.UTF_8)
                }
            } else {
                String(bytes, Charsets.UTF_8)
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun envProxy(): Proxy? {
        val raw = listOf("HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy", "HTTP_PROXY", "http_proxy")
            .firstNotNullOfOrNull { System.getenv(it)?.takeIf { v -> v.isNotBlank() } }
            ?: return null
        return try {
            val cleaned = raw.removePrefix("http://").removePrefix("https://")
            val hostPort = cleaned.substringBefore('/')
            val host = hostPort.substringBefore(':')
            val port = hostPort.substringAfter(':', "8080").toIntOrNull() ?: 8080
            Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
        } catch (_: Exception) {
            null
        }
    }
}
