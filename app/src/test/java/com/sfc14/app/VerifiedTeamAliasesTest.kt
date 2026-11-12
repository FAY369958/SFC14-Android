package com.sfc14.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VerifiedTeamAliasesTest {
    @Test
    fun bundledChineseNamesResolveToProviderNames() {
        assertEquals(
            "Manchester City",
            VerifiedTeamAliases.providerName("曼城", VerifiedTeamAliases.bundled)
        )
        assertEquals(
            "Shanghai Port",
            VerifiedTeamAliases.providerName("上海海港", VerifiedTeamAliases.bundled)
        )
    }

    @Test
    fun usesOnlyAnExplicitVerifiedAlias() {
        assertEquals(
            "Manchester City",
            VerifiedTeamAliases.providerName(
                " 曼彻斯特城 ",
                mapOf("曼彻斯特城" to "Manchester City")
            )
        )
    }

    @Test
    fun doesNotGuessUnlistedChineseNames() {
        assertEquals(
            "未知球队",
            VerifiedTeamAliases.providerName("未知球队", emptyMap())
        )
    }

    @Test
    fun rejectsConflictingAliasEntriesAfterNormalization() {
        assertThrows(IllegalArgumentException::class.java) {
            VerifiedTeamAliases.providerName(
                " 曼彻斯特城 ",
                linkedMapOf(
                    "曼彻斯特城" to "Manchester City",
                    "曼彻斯特城 " to "Manchester United"
                )
            )
        }
    }
}
