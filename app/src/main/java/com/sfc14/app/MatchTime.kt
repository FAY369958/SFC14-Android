package com.sfc14.app

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Normalizes provider timestamps before chronological comparisons. */
object MatchTime {
    private val chinaZone = ZoneId.of("Asia/Shanghai")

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
