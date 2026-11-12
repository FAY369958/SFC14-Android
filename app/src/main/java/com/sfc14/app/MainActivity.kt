package com.sfc14.app

import android.app.Activity
import android.os.Bundle
import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.*

class MainActivity : Activity() {
    private val fields = mutableListOf<Triple<EditText, EditText, EditText>>()
    private lateinit var output: TextView
    private var mode = "14场单选"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 18, 20, 24)
        }
        val title = TextView(this).apply {
            text = "SFC14 胜负彩研究台"
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
        }
        root.addView(title)
        root.addView(TextView(this).apply {
            text = "离线概率录入与单选方案｜研究工具，不保证中奖"
            textSize = 13f
        })
        val switcher = Spinner(this)
        switcher.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("14场单选", "任选9单选"))
        switcher.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                mode = if (position == 0) "14场单选" else "任选9单选"
            }
        }
        root.addView(switcher)
        root.addView(TextView(this).apply {
            text = "每场输入主胜、平局、客胜概率（百分数；程序会自动归一化）"
            textSize = 13f
        })
        val header = LinearLayout(this)
        listOf("场次", "主胜", "平局", "客胜").forEach { s ->
            header.addView(TextView(this).apply { text = s; textSize = 12f }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(header)
        val scroll = ScrollView(this)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (i in 1..14) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply { text = "$i"; gravity = android.view.Gravity.CENTER; textSize = 14f },
                LinearLayout.LayoutParams(0, 48, 0.55f))
            val a = makeInput(if (i % 3 == 1) "50" else "42")
            val d = makeInput("27")
            val h = makeInput(if (i % 3 == 1) "23" else "31")
            listOf(a, d, h).forEach { row.addView(it, LinearLayout.LayoutParams(0, 48, 1f)) }
            rows.addView(row)
            fields.add(Triple(a, d, h))
        }
        scroll.addView(rows)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val calc = Button(this).apply {
            text = "生成 $mode 方案（2元单注）"
            setOnClickListener { calculate() }
        }
        switcher.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                mode = if (position == 0) "14场单选" else "任选9单选"
                calc.text = "生成 $mode 方案（2元单注）"
            }
        }
        root.addView(calc)
        output = TextView(this).apply { textSize = 15f; setPadding(0, 14, 0, 0) }
        root.addView(output)
        setContentView(root)
    }

    private fun makeInput(value: String): EditText = EditText(this).apply {
        setText(value)
        textSize = 14f
        inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        setPadding(4, 0, 4, 0)
        gravity = android.view.Gravity.CENTER
    }

    private fun calculate() {
        val probabilities = fields.mapIndexed { index, row ->
            val raw = listOf(row.first, row.second, row.third).map { it.text.toString().toDoubleOrNull() ?: 0.0 }
            val sum = raw.sum()
            if (raw.any { it < 0 } || sum <= 0.0) {
                Toast.makeText(this, "第${index + 1}场概率输入无效", Toast.LENGTH_SHORT).show()
                return
            }
            raw.map { it / sum }
        }
        val names = listOf("主胜", "平局", "客胜")
        val picks = probabilities.mapIndexed { i, p ->
            val best = p.indices.maxBy { p[it] }
            Triple(i + 1, best, p[best])
        }
        val chosen = if (mode == "14场单选") picks else picks.sortedByDescending { it.third }.take(9).sortedBy { it.first }
        val line = chosen.joinToString("") { listOf("3", "1", "0")[it.second] }
        val details = chosen.joinToString("\n") { "${it.first}场：${names[it.second]}  ${"%.1f".format(it.third * 100)}%" }
        output.text = "${mode}｜单注2元\n赛果代码：$line\n入选场次：${chosen.joinToString(",") { it.first.toString() }}\n\n$details\n\n注意：这是按输入概率取最大项，不代表已接入真实赛事数据或经过历史盲测。"
    }
}
