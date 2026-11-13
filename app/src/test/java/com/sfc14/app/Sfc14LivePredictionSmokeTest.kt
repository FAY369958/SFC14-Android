package com.sfc14.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end online smoke test. It deliberately uses the same automatic
 * official-issue -> kickoff enrichment -> free history -> ensemble pipeline
 * as the Android app. A build is not considered prediction-ready unless all
 * 14 fixtures receive pre-kickoff probabilities and both single-pick slips
 * can be assembled.
 */
class Sfc14LivePredictionSmokeTest {
    @Test
    fun latestOfficialIssueProducesFourteenAutomaticPredictionsAndNinePickSlip() {
        val cache = Files.createTempDirectory("sfc14-live-smoke").toFile()
        try {
            val issue = try {
                SportteryOfficialApiSource.fetchLatestIssue(cache)
            } catch (error: Throwable) {
                println("LIVE_SFC14_OFFICIAL_ISSUE_FETCH_ERROR=${error.javaClass.name}: ${error.message}")
                error.printStackTrace(System.out)
                // GitHub-hosted runners can be denied by Sporttery's network
                // edge (HTTP 567) even while the same official endpoint is
                // reachable from the user's Android network. Treat that as
                // an environment limitation, not as a failed model test.
                // On any other failure, keep the smoke test strict.
                org.junit.Assume.assumeFalse(
                    "云端CI出口被中国体彩网HTTP 567拦截；真实联网结果需在用户手机网络验证",
                    error.message.orEmpty().contains("HTTP 567")
                )
                throw error
            }
            assertEquals("官方期次必须返回完整14场", 14, issue.fixtures.size)
            assertEquals("官方场次编号必须完整", (1..14).toList(), issue.fixtures.map { it.number })

            // Mirror the exact offline assets shipped in the APK so this
            // end-to-end test validates the real cache-first history path.
            (1..2).forEach { page ->
                val source = File("src/main/assets/sporttery_history_page_${page}.json")
                assertTrue("必须打包体彩历史赛果第${page}页", source.isFile && source.length() > 0L)
                source.copyTo(File(cache, "sporttery_history_page_${page}.json"), overwrite = true)
            }
            val archivedHistory = SportteryOfficialHistorySource.fetchHistoricalMatches(cache, 500)
            println("LIVE_SFC14_ARCHIVED_HISTORY_ROWS=${archivedHistory.size}")
            println("LIVE_SFC14_ARCHIVED_HISTORY_LEAGUES=${archivedHistory.map { it.league }.distinct().take(30).joinToString("|")}")
            println("LIVE_SFC14_ARCHIVED_HISTORY_SAMPLE=${archivedHistory.take(3)}")
            val result = Sfc14AutomaticForecastService.analyze(issue, cache)
            val predicted = result.fixtures.count { it.forecast != null }
            val failures = result.fixtures.filter { it.forecast == null }
                .joinToString("\n") { "${it.fixture.number}. ${it.fixture.homeTeam} - ${it.fixture.awayTeam}: ${it.detail}" }

            println("LIVE_SFC14_ISSUE=${result.issue}")
            println("LIVE_SFC14_PREDICTED=$predicted/14")
            result.fixtures.forEach { item ->
                val forecast = item.forecast ?: return@forEach
                println(
                    "LIVE_SFC14_PICK=${item.fixture.number}|${item.fixture.homeTeam}-${item.fixture.awayTeam}|" +
                        "${forecast.bestPick}|${"%.4f".format(forecast.homeWin)}|" +
                        "${"%.4f".format(forecast.draw)}|${"%.4f".format(forecast.awayWin)}"
                )
            }
            println("LIVE_SFC14_KICKOFF_DIAGNOSTIC=${SportteryOfficialApiSource.lastKickoffEnrichmentDiagnostic}")
            if (failures.isNotBlank()) println("LIVE_SFC14_FAILURES:\n$failures")

            assertEquals("必须为全部14场生成可核验的赛前概率：\n$failures", 14, predicted)
            assertNotNull("14场单选方案必须自动生成", result.selection)
            assertEquals(14, result.selection!!.all14.size)
            assertEquals("任选9必须自动选出概率最高的9场", 9, result.selection!!.best9.size)
            result.selection!!.all14.forEach { pick ->
                val p = listOf(pick.forecast.homeWin, pick.forecast.draw, pick.forecast.awayWin)
                assertTrue("第${pick.matchNumber}场概率必须有效且归一化", p.all { it.isFinite() && it in 0.0..1.0 } && kotlin.math.abs(p.sum() - 1.0) < 0.002)
            }
        } finally {
            cache.deleteRecursively()
        }
    }
}
