package com.sfc14.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Stores the latest available pre-kickoff probability snapshot for each match.
 * A snapshot may refresh before kickoff and is frozen once kickoff passes.
 * Historical results are joined by official issue + match number only after publication.
 * Rows without a trustworthy kickoff instant or captured-before-kickoff time
 * are excluded from calibration.
 */
object ForecastSnapshotStore {
    private val chinaZone = ZoneId.of("Asia/Shanghai")

    /** Attach official outcomes to snapshots; their stored pre-match probabilities are not changed. */
    fun resolveActuals(file: File, results: List<OfficialHistoricalMatch>) {
        val root = read(file)
        val actualByKey = results.mapNotNull { row ->
            val result = row.result ?: return@mapNotNull null
            "${row.issue}_${row.matchNumber}" to result
        }.toMap()
        var changed = false
        for (i in 0 until root.length()) {
            val item = root.optJSONObject(i) ?: continue
            val key = "${item.optString("issue")}_${item.optInt("matchNumber", -1)}"
            val actual = item.optString("actual").takeIf { it in setOf("3", "1", "0") }
                ?: actualByKey[key]
            if (actual != null && item.optString("actual") != actual) {
                item.put("actual", actual)
                changed = true
            }
        }
        if (changed) write(file, root)
    }

    /** Calibrate the current ensemble probabilities using only older frozen snapshots. */
    fun fitDrawCalibration(
        file: File,
        trainingCutoff: Instant?,
        learnedWeights: Map<String, Double>
    ): DrawCalibrationFit {
        if (trainingCutoff == null) return DrawProbabilityCalibrator.fit(emptyList())
        val root = read(file)
        val rows = mutableListOf<DrawCalibrationRow>()
        for (i in 0 until root.length()) {
            val item = root.optJSONObject(i) ?: continue
            if (item.optString("modelVersion") != Sfc14EnsembleEngine.MODEL_VERSION) continue
            val actual = item.optString("actual").takeIf { it in setOf("3", "1", "0") } ?: continue
            val kickoff = parseInstant(item.optString("kickoff")) ?: continue
            val captured = parseInstant(item.optString("capturedAt")) ?: continue
            if (!captured.isBefore(kickoff)) continue
            if (trainingCutoff != null && !kickoff.isBefore(trainingCutoff)) continue
            val home = item.optDouble("homeWin", Double.NaN)
            val draw = item.optDouble("draw", Double.NaN)
            val away = item.optDouble("awayWin", Double.NaN)
            if (!home.isFinite() || !draw.isFinite() || !away.isFinite()) continue
            val components = parseComponents(item.optJSONObject("components"))
            val calibratedBase = if (components.isNotEmpty()) {
                Sfc14EnsembleEngine.combineComponents(
                    Forecast(home, draw, away, 0.0, 0.0), components, learnedWeights
                )
            } else Forecast(home, draw, away, 0.0, 0.0)
            if (kotlin.math.abs(
                    calibratedBase.homeWin + calibratedBase.draw + calibratedBase.awayWin - 1.0
                ) < 0.002
            ) rows += DrawCalibrationRow(
                calibratedBase.homeWin, calibratedBase.draw, calibratedBase.awayWin, actual
            )
        }
        return DrawProbabilityCalibrator.fit(rows)
    }

    /**
     * Scores only complete 14-match rounds whose exact forecasts were frozen
     * before kickoff and whose official outcomes have since been published.
     * Because each forecast used only earlier settled snapshots, this is a
     * rolling out-of-sample evaluation, not a re-fit on the scored round.
     */
    fun evaluateFrozenRounds(file: File): Sfc14BacktestResult? {
        val root = read(file)
        val grouped = (0 until root.length()).mapNotNull { index ->
            root.optJSONObject(index)?.let { it.optString("issue") to it }
        }.filter { it.first.isNotBlank() }.groupBy({ it.first }, { it.second })
        val rounds = mutableListOf<Pair<Sfc14Selection, Map<Int, String>>>()
        for ((_, items) in grouped) {
            val valid = items.mapNotNull { item ->
                if (item.optString("modelVersion") != Sfc14EnsembleEngine.MODEL_VERSION) return@mapNotNull null
                val actual = item.optString("actual").takeIf { it in setOf("3", "1", "0") }
                    ?: return@mapNotNull null
                val kickoff = parseInstant(item.optString("kickoff")) ?: return@mapNotNull null
                val captured = parseInstant(item.optString("capturedAt")) ?: return@mapNotNull null
                if (!captured.isBefore(kickoff)) return@mapNotNull null
                val number = item.optInt("matchNumber", -1)
                if (number !in 1..14) return@mapNotNull null
                val home = item.optString("homeTeam").trim()
                val away = item.optString("awayTeam").trim()
                if (home.isBlank() || away.isBlank()) return@mapNotNull null
                val h = item.optDouble("homeWin", Double.NaN)
                val d = item.optDouble("draw", Double.NaN)
                val a = item.optDouble("awayWin", Double.NaN)
                if (!h.isFinite() || !d.isFinite() || !a.isFinite() ||
                    kotlin.math.abs(h + d + a - 1.0) >= 0.002
                ) return@mapNotNull null
                Triple(
                    PredictedFixture(number, home, away, Forecast(h, d, a, 0.0, 0.0)),
                    actual,
                    kickoff
                )
            }.distinctBy { it.first.matchNumber }
            if (valid.map { it.first.matchNumber }.toSet() != (1..14).toSet()) continue
            val predictions = valid.map { it.first }
            val actual = valid.associate { it.first.matchNumber to it.second }
            val selection = runCatching { Sfc14Selection.create(predictions) }.getOrNull() ?: continue
            rounds.add(selection to actual)
        }
        if (rounds.isEmpty()) return null
        return Sfc14Backtester.evaluate(rounds)
    }

    /** Learns component weights only from already resolved, pre-kickoff snapshots. */
    fun fitWeights(file: File, trainingCutoff: Instant? = null): EnsembleWeightFit {
        if (trainingCutoff == null) return EnsembleWeightFit(emptyMap(), 0, false)
        val root = read(file)
        val rows = mutableListOf<EnsembleTrainingRow>()
        for (i in 0 until root.length()) {
            val item = root.optJSONObject(i) ?: continue
            if (item.optString("modelVersion") != Sfc14EnsembleEngine.MODEL_VERSION) continue
            val actual = item.optString("actual").takeIf { it in setOf("3", "1", "0") } ?: continue
            val kickoff = parseInstant(item.optString("kickoff")) ?: continue
            val captured = parseInstant(item.optString("capturedAt")) ?: continue
            if (!captured.isBefore(kickoff)) continue
            if (trainingCutoff != null && !kickoff.isBefore(trainingCutoff)) continue
            val components = parseComponents(item.optJSONObject("components"))
            if (components.isNotEmpty()) rows += EnsembleTrainingRow(components, actual)
        }
        return EnsembleWeightTrainer.fit(rows)
    }

    private fun parseComponents(objectValue: JSONObject?): Sfc14ModelProbabilities {
        if (objectValue == null) return emptyMap()
        val components = linkedMapOf<String, Triple<Double, Double, Double>>()
        val keys = objectValue.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val component = objectValue.optJSONObject(name) ?: continue
            val h = component.optDouble("home", Double.NaN)
            val d = component.optDouble("draw", Double.NaN)
            val a = component.optDouble("away", Double.NaN)
            if (h.isFinite() && d.isFinite() && a.isFinite() &&
                kotlin.math.abs(h + d + a - 1.0) < 0.002
            ) components[name] = Triple(h, d, a)
        }
        return components
    }

    fun save(
        file: File,
        issue: String,
        fixture: OfficialSfcFixture,
        forecast: Forecast,
        components: Sfc14ModelProbabilities = emptyMap(),
        kickoffOverride: String? = null
    ) {
        val kickoff = parseInstant(kickoffOverride ?: fixture.matchDate) ?: return
        val captured = Instant.now()
        if (!captured.isBefore(kickoff)) return
        val root = read(file)
        val matchNumber = fixture.number
        // Keep the latest available pre-kickoff forecast for this fixture.
        val existingIndex = (0 until root.length()).firstOrNull { index ->
            val item = root.optJSONObject(index) ?: return@firstOrNull false
            item.optString("issue") == issue && item.optInt("matchNumber", -1) == matchNumber
        }
        val record = JSONObject().apply {
            put("issue", issue)
            put("modelVersion", Sfc14EnsembleEngine.MODEL_VERSION)
            put("matchNumber", matchNumber)
            put("homeTeam", fixture.homeTeam)
            put("awayTeam", fixture.awayTeam)
            put("kickoff", kickoff.toString())
            put("capturedAt", captured.toString())
            put("homeWin", forecast.homeWin)
            put("draw", forecast.draw)
            put("awayWin", forecast.awayWin)
            put("components", JSONObject().apply {
                components.forEach { (name, probabilities) ->
                    put(name, JSONObject().apply {
                        put("home", probabilities.first)
                        put("draw", probabilities.second)
                        put("away", probabilities.third)
                    })
                }
            })
            put("actual", JSONObject.NULL)
        }
        if (existingIndex != null) root.put(existingIndex, record) else root.put(record)
        while (root.length() > 20_000) root.remove(0)
        write(file, root)
    }

    private fun parseInstant(raw: String?): Instant? {
        val value = raw?.trim().orEmpty()
        if (value.isBlank() || value == "null") return null
        return runCatching { Instant.parse(value) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
            ?: runCatching {
                val normalized = value.replace(' ', 'T')
                LocalDateTime.parse(normalized, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .atZone(chinaZone).toInstant()
            }.getOrNull()
    }

    private fun read(file: File): JSONArray = runCatching {
        if (file.isFile) JSONArray(file.readText(Charsets.UTF_8)) else JSONArray()
    }.getOrDefault(JSONArray())

    private fun write(file: File, root: JSONArray) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(root.toString(), Charsets.UTF_8)
        if (!temp.renameTo(file)) {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }
}
