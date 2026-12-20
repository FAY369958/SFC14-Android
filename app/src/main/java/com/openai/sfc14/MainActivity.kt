package com.openai.sfc14

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import android.widget.LinearLayout.LayoutParams
import kotlin.math.max

class MainActivity : Activity() {

    private lateinit var container: LinearLayout   // holds all result sections
    private lateinit var issueInput: EditText
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        autoFetchAndPredict()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun gradBg(color: Int, r: Int): android.graphics.drawable.GradientDrawable {
        val g = android.graphics.drawable.GradientDrawable()
        g.setColor(color); g.cornerRadius = dp(r).toFloat(); return g
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(20))
        }

        // ===== 顶部标题 =====
        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(10))
            background = gradBg(0xFF1565C0.toInt(), 10)
        }
        titleBar.addView(TextView(this).apply {
            text = "SFC14 - 胜负彩智能预测"
            textSize = 20f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFFFFF.toInt())
        })
        titleBar.addView(TextView(this).apply {
            text = "5模型融合: 市场赔率+Elo+Poisson+Skellam+贝叶斯攻防"
            textSize = 11f; setTextColor(0xFFBBDEFB.toInt())
            setPadding(0, dp(2), 0, 0)
        })
        root.addView(titleBar, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // ===== 期号 + 按钮 =====
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        issueInput = EditText(this).apply {
            hint = "期号"; setSingleLine(true); textSize = 12f
            background = gradBg(0xFFF5F5F5.toInt(), 6)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LayoutParams(0, dp(36), 1.5f).apply { rightMargin = dp(6) }
        }
        topRow.addView(issueInput)
        topRow.addView(Button(this).apply {
            text = "自动获取 + 预测"
            textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFFFFF.toInt())
            background = gradBg(0xFFE53935.toInt(), 8)
            layoutParams = LayoutParams(0, dp(36), 2.5f)
            setOnClickListener { autoFetchAndPredict() }
        })
        root.addView(topRow, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        // ===== 状态 =====
        statusText = TextView(this).apply {
            text = "点上方按钮开始"
            textSize = 11f; setTextColor(0xFF616161.toInt())
        }
        root.addView(statusText)

        // ===== 结果容器（所有结果动态添加到这里）=====
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(8), dp(4), 0)
        }
        root.addView(container)

        scroll.addView(root); setContentView(scroll)
    }

    // ===== 颜色映射 =====
    private fun pickColor(pick: String): Int = when (pick) {
        "3" -> 0xFF2E7D32.toInt()   // 绿 主胜
        "1" -> 0xFFF57F17.toInt()   // 琥珀 平
        "0" -> 0xFFC62828.toInt()   // 红 客胜
        else -> 0xFF999999.toInt()
    }
    private fun pickBg(pick: String): Int = when (pick) {
        "3" -> 0xFFE8F5E9.toInt()
        "1" -> 0xFFFFF8E1.toInt()
        "0" -> 0xFFFFEBEE.toInt()
        else -> 0xFFF5F5F5.toInt()
    }
    private fun pickLabel(pick: String): String = when (pick) {
        "3" -> "3"
        "1" -> "1"
        "0" -> "0"
        else -> "?"
    }
    private fun pickFull(pick: String): String = when (pick) {
        "3" -> "主"
        "1" -> "平"
        "0" -> "客"
        else -> "?"
    }

    // ===== 自动流程 =====
    private fun autoFetchAndPredict() {
        statusText.text = "获取历史数据训练数学模型..."
        container.removeAllViews()
        Thread {
            try {
                val fetcher = HttpUrlFetcher()
                val trained = EnsembleEngine.fitFromHistory(fetcher)
                val currentResult = SportteryAdapter.fetchCurrentRound(fetcher)
                runOnUiThread { handleFetch(fetcher, currentResult, trained) }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text = "异常：${e.javaClass.simpleName}: ${e.message}"
                }
            }
        }.start()
    }

    private fun handleFetch(fetcher: HttpUrlFetcher, result: SportteryAdapter.Result, trainedCount: Int) {
        if (!result.ok || result.rawMatches.isEmpty()) {
            statusText.text = "获取失败: ${result.error}"
            return
        }
        val issue = result.issue ?: ""
        issueInput.setText(issue)

        // 组合数据源：官方赔率优先；官方缺失时尝试500.com补齐（失败不影响主流程）。
        statusText.text = "官方数据已获取，正在补充缺失赔率..."
        Thread {
            val enrich = try {
                FiveHundredOddsSource.enrichMissingOdds(result.rawMatches, fetcher)
            } catch (_: Exception) {
                FiveHundredOddsSource.EnrichResult(result.rawMatches, 0, result.rawMatches.count { !it.hasOdds }, "500.com补齐失败，已保留官方数据")
            }
            val preds = PredictionEngine.predictAll(enrich.matches)
            val oddsCount = preds.count { it.hasOdds }
            val strong = preds.count { it.confidence >= 0.60 }
            val weak = preds.count { it.confidence < 0.45 }
            val notes = mutableListOf<String>()
            notes += "训练 $trainedCount 场"
            notes += "有赔率 $oddsCount/14"
            if (enrich.attempted > 0) notes += enrich.message
            notes += "稳胆>=60%:${strong}场 风险<45%:${weak}场"
            notes += "仅统计研究，勿作中奖承诺"
            runOnUiThread {
                render(preds, oddsCount, issue)
                statusText.text = notes.joinToString(" | ")
            }
        }.start()
    }

    // ===== 渲染（原生 View，不用 HTML！）=====
    private fun render(preds: List<PredictionRow>, oddsCount: Int, issue: String) {
        container.removeAllViews()

        // 按规则：每场只选概率最高的一项；不按“平局数量”强改结果（回测会降命中）。
        val basePicks = preds.associate { it.matchNo to it.pick }
        val renjiuList = PredictionEngine.renjiu(preds, drawAdjusted = false)
        val renjiuSet = renjiuList.map { it.matchNo }.toSet()

        // ========== 标题行 ==========
        container.addView(TextView(this).apply {
            text = "期号 $issue  |  有赔率 $oddsCount/14  |  5模型融合"
            textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF1565C0.toInt())
            setPadding(dp(4), dp(6), dp(4), dp(4))
        })

        val high = preds.count { it.confidence >= 0.60 }
        val mid = preds.count { it.confidence >= 0.45 && it.confidence < 0.60 }
        val low = preds.count { it.confidence < 0.45 }
        container.addView(TextView(this).apply {
            text = "置信度：稳(>=60%)=$high 场  中(45-60%)=$mid 场  险(<45%)=$low 场；低置信场仅供参考"
            textSize = 11f
            setTextColor(0xFF616161.toInt())
            setPadding(dp(4), dp(0), dp(4), dp(4))
        })

        // ========== 14场明细（原生 LinearLayout 表格）==========
        container.addView(buildDetailTable(preds, basePicks, renjiuSet))
        container.addView(divider())

        // ========== 14场格子 ==========
        val picks14 = (1..14).map { no -> basePicks[no] ?: preds.first { it.matchNo == no }.pick }
        val home = picks14.count { it == "3" }
        val draws = picks14.count { it == "1" }
        val away = picks14.count { it == "0" }

        container.addView(TextView(this).apply {
            text = "14场总结  主=$home  平=$draws  客=$away"
            textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF1565C0.toInt())
            setPadding(dp(4), dp(8), dp(4), dp(4))
        })
        container.addView(buildGrid(picks14.mapIndexed { i, p -> (i + 1) to p }, cols = 7))
        container.addView(divider())

        // ========== 任选九格子 ==========
        val renjPicks = renjiuList.map { p -> Pair(p.matchNo, p.pick) }

        container.addView(TextView(this).apply {
            text = "任选九  自动选9场最高置信度（每场单选，2元）"
            textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF1565C0.toInt())
            setPadding(dp(4), dp(8), dp(4), dp(4))
        })
        container.addView(buildGrid(renjPicks, cols = 5))
    }

    private fun divider(): View {
        return View(this).apply {
            layoutParams = LayoutParams(-1, dp(1)).apply { topMargin = dp(6); bottomMargin = dp(6) }
            setBackgroundColor(0xFFE0E0E0.toInt())
        }
    }

    /**
     * 14场明细：表头 + 14行数据，全部用原生 LinearLayout。
     * 列：# | 主队 | 客队 | 选 | 主% | 平% | 客% | 九
     */
    private fun buildDetailTable(
        preds: List<PredictionRow>,
        picks: Map<Int, String>,
        renjiuSet: Set<Int>
    ): LinearLayout {
        val table = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradBg(0xFFFFFFFF.toInt(), 8)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        // --- 表头 ---
        table.addView(tableRow(
            cells = listOf(
                headerCell("#", 0.7f),
                headerCell("主队", 2.2f),
                headerCell("客队", 2.2f),
                headerCell("选", 0.8f),
                headerCell("主", 1.0f),
                headerCell("平", 1.0f),
                headerCell("客", 1.0f),
                headerCell("信", 1.0f),
                headerCell("九", 0.6f)
            ),
            bgColor = 0xFF1565C0.toInt()
        ))

        // --- 数据行 ---
        preds.forEachIndexed { i, p ->
            val bg = if (i % 2 == 0) 0xFFFFFFFF.toInt() else 0xFFF5F5F5.toInt()
            val pick = picks[p.matchNo] ?: p.pick
            val color = pickColor(pick)
            val renjiu = if (renjiuSet.contains(p.matchNo)) "✓" else "-"
            val confText = "${"%.0f".format(p.confidence * 100)}%"
            val confColor = when {
                p.confidence >= 0.60 -> 0xFF2E7D32.toInt()
                p.confidence >= 0.45 -> 0xFFF57F17.toInt()
                else -> 0xFFC62828.toInt()
            }

            table.addView(tableRow(
                cells = listOf(
                    cell("${p.matchNo}", 0.7f, Gravity.CENTER, 0xFF616161.toInt()),
                    cell(p.home.take(6), 2.2f, Gravity.START, 0xFF212121.toInt()),
                    cell(p.away.take(6), 2.2f, Gravity.START, 0xFF212121.toInt()),
                    cell(pickFull(pick), 0.8f, Gravity.CENTER, color, true),
                    cell("${"%.0f".format(p.pH * 100)}%", 1.0f, Gravity.CENTER, 0xFF424242.toInt()),
                    cell("${"%.0f".format(p.pD * 100)}%", 1.0f, Gravity.CENTER, 0xFF424242.toInt()),
                    cell("${"%.0f".format(p.pA * 100)}%", 1.0f, Gravity.CENTER, 0xFF424242.toInt()),
                    cell(confText, 1.0f, Gravity.CENTER, confColor, true),
                    cell(renjiu, 0.6f, Gravity.CENTER, if (renjiu == "✓") 0xFFE53935.toInt() else 0xFF9E9E9E.toInt())
                ),
                bgColor = bg,
                bottomMargin = if (i == preds.size - 1) dp(0) else dp(1)
            ))
        }

        return table
    }

    private fun headerCell(text: String, weight: Float): TextView = TextView(this).apply {
        this.text = text; textSize = 11f; typeface = Typeface.DEFAULT_BOLD
        setTextColor(0xFFFFFFFF.toInt()); gravity = Gravity.CENTER
        setPadding(dp(2), dp(6), dp(2), dp(6))
        layoutParams = LayoutParams(0, -2, weight)
    }

    private fun cell(
        text: String, weight: Float, gravity: Int,
        textColor: Int, bold: Boolean = false
    ): TextView = TextView(this).apply {
        this.text = text; textSize = 11f
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor); this.gravity = gravity
        setPadding(dp(2), dp(4), dp(2), dp(4))
        layoutParams = LayoutParams(0, -2, weight)
    }

    private fun tableRow(cells: List<TextView>, bgColor: Int, bottomMargin: Int = dp(1)): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = gradBg(bgColor, 0)
            setPadding(dp(2), dp(0), dp(2), dp(0))
            layoutParams = LayoutParams(-1, -2).apply { this.bottomMargin = bottomMargin }
            cells.forEach { addView(it) }
        }
    }

    /**
     * 格子：每行 cols 个 cell，每个 cell 是两行文字（场号 + 结果）。
     * 原生 TableLayout + TableRow，100% 可控。
     */
    private fun buildGrid(cells: List<Pair<Int, String>>, cols: Int): TableLayout {
        val table = TableLayout(this).apply {
            layoutParams = LayoutParams(-1, -2)
            setBackgroundResource(android.R.drawable.dialog_holo_dark_frame)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            setColumnStretchable(0, true)   // 让列均匀
            isStretchAllColumns = true
        }

        var i = 0
        while (i < cells.size) {
            val row = TableRow(this).apply {
                layoutParams = TableLayout.LayoutParams(TableLayout.LayoutParams.MATCH_PARENT, -2)
            }
            for (c in 0 until cols) {
                if (i < cells.size) {
                    val (no, pick) = cells[i]
                    row.addView(gridCell(no, pick))
                    i++
                } else {
                    // 占位
                    row.addView(View(this).apply {
                        layoutParams = TableRow.LayoutParams(-1, dp(40))
                    })
                }
            }
            table.addView(row)
        }
        return table
    }

    /**
     * 单个格子：上方场号（灰色小字），下方结果（彩色大字），圆角背景。
     */
    private fun gridCell(no: Int, pick: String): LinearLayout {
        val bg = pickBg(pick)
        val color = pickColor(pick)
        val label = pickLabel(pick)

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = gradBg(bg, 6)
            layoutParams = TableRow.LayoutParams(-1, dp(48)).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }

            addView(TextView(context).apply {
                text = no.toString()
                textSize = 10f
                setTextColor(0xFF757575.toInt())
                gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = label
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(color)
                gravity = Gravity.CENTER
            })
        }
    }
}
