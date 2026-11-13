package com.sfc14.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class SportteryOfficialApiSourceTest {
    @Test
    fun preservesDateOnlyOfficialStartTime() {
        val fixture = JSONObject().put("startTime", "2026-11-20")
        assertEquals("2026-11-20", SportteryOfficialApiSource.extractKickoff(fixture))
    }

    @Test
    fun preservesFullOfficialStartTime() {
        val fixture = JSONObject().put("startTime", "2026-11-20 20:30:00")
        assertEquals("2026-11-20T20:30:00", SportteryOfficialApiSource.extractKickoff(fixture))
    }
}
