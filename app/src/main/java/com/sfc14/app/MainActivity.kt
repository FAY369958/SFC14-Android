package com.sfc14.app

import android.app.Activity
import android.os.Bundle
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.io.File

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var issueText: TextView
    private lateinit var fixturesBox: LinearLayout
    private lateinit var forecastBox: LinearLayout
    private lateinit var predictionStatus: TextView
    private lateinit var refreshButton: Button
    private lateinit var modeSpinner: Spinner
    private var currentIssue: OfficialSfcIssue? = null
    private var currentForecast: AutomaticSfc14Result? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 18, 20, 20)
        }
        root.addView(TextView(this).apply {
            text = "SFC14 自动赛程研究台"
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "免费官方赛程/赔率/历史数据｜14场单选 / 任选9单选｜不需要手动填写概率"
            textSize = 13f
            setPadding(0, 6, 0, 12)
        })

        modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("胜负彩14场单选（2元）", "任选9单选（2元）")
            )
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: View?, position: Int, id: Long
                ) {
                    if (::forecastBox.isInitialized) renderForecast()
                }
            }
        }
        root.addView(modeSpinner)

        refreshButton = Button(this).apply {
            text = "自动获取最新一期14场"
            setOnClickListener { loadLatestIssue() }
        }
        root.addView(refreshButton)

        status = TextView(this).apply {
            textSize = 14f
            setPadding(0, 10, 0, 4)
            text = "正在自动检查最新官方期次……"
        }
        root.addView(status)

        issueText = TextView(this).apply {
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 8, 0, 8)
        }
        root.addView(issueText)

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fixturesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        forecastBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(fixturesBox)
        content.addView(forecastBox)
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        predictionStatus = TextView(this).apply {
            textSize = 13f
            setPadding(0, 10, 0, 0)
            text = "预测状态：等待自动获取赛程和免费历史数据。"
        }
        root.addView(predictionStatus)
        setContentView(root)
        OpenLigaDbSource.configurePersistentCache(File(cacheDir, "openligadb"))

        // Fetch automatically on every fresh launch; user may retry manually.
        loadLatestIssue()
    }

    private fun loadLatestIssue() {
        refreshButton.isEnabled = false
        refreshButton.text = "正在读取官方接口…"
        status.text = "正在连接中国竞彩网官方接口，自动查找最新传统足彩期次。"
        predictionStatus.text = "正在自动下载免费赛事数据并计算赛前概率。"
        currentForecast = null
        Thread {
            try {
                val issue = SportteryOfficialApiSource.fetchLatestIssue(
                    File(cacheDir, "sfc14-data")
                ) { message ->
                    runOnUiThread {
                        status.text = message
                        refreshButton.text = when {
                            message.contains("公告备用源") -> "正在读取备用公告…"
                            message.contains("读取在售期次") -> "正在读取官方期次…"
                            message.contains("读取该期14场") -> "正在读取14场赛程…"
                            message.contains("核对场次") -> "正在核对14场…"
                            else -> "正在获取赛程…"
                        }
                    }
                }
                val dataDirectory = File(cacheDir, "sfc14-data").apply { mkdirs() }
                runCatching {
                    assets.open("sfc14_matches.jsonl").use { input ->
                        File(dataDirectory, "bundled_matches.jsonl").outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
                (1..2).forEach { page ->
                    runCatching {
                        assets.open("sporttery_history_page_${page}.json").use { input ->
                            File(dataDirectory, "sporttery_history_page_${page}.json").outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                    }
                }
                val analysis = runCatching {
                    Sfc14PredictionApi.forecast(issue, dataDirectory) { message ->
                        runOnUiThread { predictionStatus.text = message }
                    }
                }
                val forecast = analysis.getOrNull()
                val analysisError = analysis.exceptionOrNull()?.message
                runOnUiThread {
                    currentIssue = issue
                    currentForecast = forecast
                    renderIssue(issue)
                    status.text = if (issue.cached) "当前离线显示本地缓存的第" + issue.issue + "期赛程。" else "官方赛程获取成功：第" + issue.issue + "期，14场完整。"
                    if (forecast == null) {
                        predictionStatus.text = "自动数据分析失败：" + (analysisError ?: "未知原因") + "；请检查网络后重试。"
                    } else if (forecast.ready) {
                        predictionStatus.text = "自动预测完成：14场概率已计算，任选9已生成。"
                    } else {
                        predictionStatus.text = "历史数据暂未覆盖全部14场，未生成不完整投注单。"
                    }
                    renderForecast()
                    refreshButton.text = "重新自动获取并预测"
                    refreshButton.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    currentIssue = null
                    currentForecast = null
                    issueText.text = ""
                    fixturesBox.removeAllViews()
                    forecastBox.removeAllViews()
                    predictionStatus.text = "没有生成预测。"
                    status.text = "自动获取失败：" + (e.message ?: "网络或公告格式异常") + "\n请稍后重试；不会用其他竞彩比赛冒充传统足彩。"
                    refreshButton.text = "重新获取官方赛程"
                    refreshButton.isEnabled = true
                }
            }
        }.start()
    }


    private fun renderForecast() {
        forecastBox.removeAllViews()
        val result = currentForecast ?: return
        val selection = result.selection
        if (selection == null) {
            forecastBox.addView(TextView(this).apply {
                text = "数据核对结果"
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                setPadding(8, 16, 8, 8)
            })
            result.fixtures.forEach { item ->
                val probabilities = item.forecast
                val probabilityText = if (probabilities == null) "" else
                    "\n主胜 " + percent(probabilities.homeWin) +
                        "   平局 " + percent(probabilities.draw) +
                        "   客胜 " + percent(probabilities.awayWin) +
                        "\n单选：" + when (probabilities.bestPick) {
                            "3" -> "主胜"
                            "1" -> "平局"
                            else -> "客胜"
                        }
                forecastBox.addView(TextView(this).apply {
                    text = item.fixture.number.toString() + ". " +
                        item.fixture.homeTeam + " - " + item.fixture.awayTeam +
                        "\n" + item.detail + probabilityText
                    textSize = 13f
                    setPadding(8, 8, 8, 8)
                })
            }
            renderBacktestSummary(result.backtest)
            return
        }
        val isNine = modeSpinner.selectedItemPosition == 1
        val picks = if (isNine) selection.best9 else selection.all14
        forecastBox.addView(TextView(this).apply {
            text = if (isNine) "任选9单选方案（固定2元）" else "胜负彩14场单选方案（固定2元）"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setPadding(8, 16, 8, 8)
        })
        picks.forEach { pick ->
            val forecast = pick.forecast
            val best = when (forecast.bestPick) {
                "3" -> "主胜"
                "1" -> "平局"
                else -> "客胜"
            }
            val sourceDetail = result.fixtures.firstOrNull {
                it.fixture.number == pick.matchNumber
            }?.detail.orEmpty()
            forecastBox.addView(TextView(this).apply {
                text = pick.matchNumber.toString() + ". " + pick.homeTeam + " - " + pick.awayTeam +
                    "\n主胜 " + percent(forecast.homeWin) +
                    "   平局 " + percent(forecast.draw) +
                    "   客胜 " + percent(forecast.awayWin) +
                    "\n单选：" + best +
                    "\n数据/模型：" + sourceDetail
                textSize = 14f
                setPadding(8, 10, 8, 10)
            })
        }
        forecastBox.addView(TextView(this).apply {
            text = "数据来源：" + result.dataSource +
                "\n模型为统计估计，不保证中奖；所有场次均为单选。"
            textSize = 12f
            setPadding(8, 12, 8, 16)
        })
        renderBacktestSummary(result.backtest)
    }

    private fun renderBacktestSummary(backtest: Sfc14BacktestResult?) {
        val summary = if (backtest == null) {
            "滚动盲测：暂无完整的赛前冻结预测与已公布赛果，暂不显示准确率。"
        } else {
            "滚动盲测（仅统计本机保存的赛前冻结预测）" +
                "\n完整期数：${backtest.rounds}" +
                "\n14场平均命中：${String.format(java.util.Locale.US, "%.2f", backtest.averageHitsPer14Round)} / 14" +
                "\n14场全中：${backtest.exact14Rounds}期" +
                "\n任九全中：${backtest.exact9Rounds}期" +
                "\n总命中：${backtest.total14MatchHits} / ${backtest.totalMatches}"
        }
        forecastBox.addView(TextView(this).apply {
            text = summary
            textSize = 12f
            setPadding(8, 12, 8, 16)
        })
    }

    private fun percent(value: Double): String =
        String.format(java.util.Locale.US, "%.1f%%", value * 100.0)

    private fun renderIssue(issue: OfficialSfcIssue) {
        issueText.text = "传统足彩第${issue.issue}期"
        fixturesBox.removeAllViews()
        issue.fixtures.forEach { fixture ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(8, 10, 8, 10)
            }
            row.addView(TextView(this).apply {
                text = "${fixture.number}. ${fixture.homeTeam}  VS  ${fixture.awayTeam}"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
            })
            row.addView(TextView(this).apply {
                text = "${fixture.competition}  ·  ${fixture.matchDate}"
                textSize = 12f
            })
            fixturesBox.addView(row)
            fixturesBox.addView(View(this@MainActivity).apply {
                setBackgroundColor(0xFFE0E0E0.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 1
                )
            })
        }
    }
}
