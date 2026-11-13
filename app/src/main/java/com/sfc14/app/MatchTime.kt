package com.sfc14.app

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Normalizes provider timestamps before chronological comparisons. */
object MatchTime {
    private val chinaZone = ZoneId.of("Asia/Shanghai")

    /**
     * Conservative temporal gate for mixed-provider football feeds.
     * Explicit offsets are compared as instants. Naive provider times are
     * treated as local-to-source and are only admitted when their calendar
     * date is at least one full day earlier than the fixture date. This
     * conservative margin avoids guessing across time zones.
     */
    fun isStrictlyBefore(value: String?, cutoff: String?): Boolean {
        val raw = value?.trim().orEmpty()
        val target = cutoff?.trim().orEmpty()
        if (raw.isBlank() || target.isBlank()) return false
        val hasExplicitZone = raw.endsWith("Z", true) ||
            Regex("[+-]\\d{2}:?\\d{2}$").containsMatchIn(raw)
        if (hasExplicitZone) {
            val sourceInstant = parseInstant(raw) ?: return false
            val cutoffInstant = parseInstant(target) ?: return false
            return sourceInstant.isBefore(cutoffInstant)
        }
        val sourceDate = runCatching { LocalDate.parse(raw.take(10)) }.getOrNull() ?: return false
        val cutoffDate = runCatching { LocalDate.parse(target.take(10)) }.getOrNull() ?: return false
        // Without a timezone, require a full calendar-day safety margin.
        // This deliberately drops borderline recent rows rather than risking
        // a result from after kickoff being treated as pre-match history.
        return sourceDate.isBefore(cutoffDate.minusDays(1))
    }

    /** Parse only timestamps whose provider explicitly supplied a timezone. */
    fun parseExplicitInstant(value: String?): Instant? {
        val raw = value?.trim().orEmpty()
        val explicit = raw.endsWith("Z", true) ||
            Regex("[+-]\\d{2}:?\\d{2}$").containsMatchIn(raw)
        return if (explicit) parseInstant(raw) else null
    }

    fun parseInstant(value: String?): Instant? {
        val raw = value?.trim().orEmpty()
        if (raw.isBlank() || raw == "null") return null
        return runCatching { Instant.parse(raw) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull()
            ?: runCatching {
                LocalDateTime.parse(raw.replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .atZone(chinaZone).toInstant()
            }.getOrNull()
    }
}
