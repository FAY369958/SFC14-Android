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
    private lateinit var refreshButton: Button
    private lateinit var modeSpinner: Spinner
    private var currentIssue: OfficialSfcIssue? = null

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
            text = "免费官方公告读取｜14场单选 / 任选9单选｜不需要手动填写概率"
            textSize = 13f
            setPadding(0, 6, 0, 12)
        })

        modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("胜负彩14场单选（2元）", "任选9单选（2元）")
            )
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
        fixturesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(fixturesBox)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val predictionStatus = TextView(this).apply {
            textSize = 13f
            setPadding(0, 10, 0, 0)
            text = "预测引擎状态：等待免费球队历史数据接入。当前不会编造概率或输出假预测。"
        }
        root.addView(predictionStatus)
        setContentView(root)
        OpenLigaDbSource.configurePersistentCache(File(cacheDir, "openligadb"))

        // Fetch automatically on every fresh launch; user may retry manually.
        loadLatestIssue()
    }

    private fun loadLatestIssue() {
        refreshButton.isEnabled = false
        refreshButton.text = "正在读取官方公告…"
        status.text = "正在连接中国竞彩网，自动查找最新传统足彩期次。"
        Thread {
            try {
                val issue = SportteryAnnouncementSource.fetchLatestIssue()
                runOnUiThread {
                    currentIssue = issue
                    renderIssue(issue)
                    status.text = "官方赛程获取成功：14场完整，来源为中国竞彩网公告。"
                    refreshButton.text = "重新获取最新一期"
                    refreshButton.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    currentIssue = null
                    issueText.text = ""
                    fixturesBox.removeAllViews()
                    status.text = "自动获取失败：${e.message ?: "网络或公告格式异常"}\n请稍后重试；不会用其他竞彩比赛冒充传统足彩。"
                    refreshButton.text = "重新获取官方赛程"
                    refreshButton.isEnabled = true
                }
            }
        }.start()
    }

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
