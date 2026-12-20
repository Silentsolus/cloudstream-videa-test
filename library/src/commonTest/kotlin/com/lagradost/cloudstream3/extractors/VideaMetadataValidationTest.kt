package com.lagradost.cloudstream3.extractors

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideaMetadataValidationTest {
    @Test
    fun hungarianAccentNormalization() {
        assertEquals("arvizturo tukorfurogep", VideaMetadataValidation.normalizeTitle("Árvíztűrő tükörfúrógép!"))
        assertEquals("dune", VideaMetadataValidation.normalizeTitle("Du\u030Bne"))
        assertTrue(VideaMetadataValidation.isTitleMatch("Dűne", "Dune teljes film 2021", "2021"))
    }

    @Test
    fun junkTermsAreWholeNormalizedWords() {
        assertFalse(VideaMetadataValidation.isJunkTitle("Most vagy soha!"))
        assertFalse(VideaMetadataValidation.isJunkTitle("Ghost"))
        listOf("Dűne – előzetes", "elozetes", "Végigjátszás", "GamePlay", "Formula-1", "OST")
            .forEach { assertTrue(VideaMetadataValidation.isJunkTitle(it), it) }
        assertTrue(VideaMetadataValidation.isTitleMatch("Most vagy soha!", "Most vagy soha! teljes film"))
        assertFalse(VideaMetadataValidation.isTitleMatch("Dűne", "Dűne előzetes"))
    }

    @Test
    fun matchingRejectsFalsePrefixesAndBlankTitles() {
        assertFalse(VideaMetadataValidation.isTitleMatch("Alien", "Aliens teljes film"))
        assertFalse(VideaMetadataValidation.isTitleMatch("!!!", "Bármilyen film"))
        assertFalse(VideaMetadataValidation.isTitleMatch(null, "Dűne"))
        assertTrue(VideaMetadataValidation.isTitleMatch("Up", "Up magyarul"))
        assertFalse(VideaMetadataValidation.isTitleMatch("Up", "Upload magyarul"))
    }

    @Test
    fun yearAndSequelChecks() {
        assertFalse(VideaMetadataValidation.isTitleMatch("Dűne", "Dűne teljes film 2024", "2021"))
        assertTrue(VideaMetadataValidation.isTitleMatch("Dűne", "Dűne teljes film 2022", "2021"))
        assertFalse(VideaMetadataValidation.isTitleMatch("Dűne", "Dűne 2 teljes film"))
        assertFalse(VideaMetadataValidation.isTitleMatch("Dűne 2", "Dűne teljes film"))
        assertTrue(VideaMetadataValidation.isTitleMatch("Dűne 2", "Dűne II teljes film"))
        assertTrue(VideaMetadataValidation.isTitleMatch("Dűne II", "Dűne 2 teljes film"))
    }

    @Test
    fun runtimeAcceptsShortEpisodesAndPalSpeedup() {
        assertTrue(VideaMetadataValidation.isValidRuntime(22 * 60L, 22))
        assertTrue(VideaMetadataValidation.isValidRuntime(25 * 60L, 25))
        assertTrue(VideaMetadataValidation.isValidRuntime(5184, 90))
        assertFalse(VideaMetadataValidation.isValidRuntime(60, 5))
        assertFalse(VideaMetadataValidation.isValidRuntime(70 * 60L, 90))
        assertFalse(VideaMetadataValidation.isValidRuntime(110 * 60L, 90))
        assertTrue(VideaMetadataValidation.isValidRuntime(0, 90))
        assertTrue(VideaMetadataValidation.isValidRuntime(1320, null))
    }
}
