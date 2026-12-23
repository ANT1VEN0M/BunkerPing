package com.ant1ven0m.bunkerping.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class L10nTest {
    @Suppress("UNCHECKED_CAST")
    private fun stringsMap(): Map<String, Map<String, String>> {
        val field = L10n::class.java.getDeclaredField("strings")
        field.isAccessible = true
        return field.get(L10n) as Map<String, Map<String, String>>
    }

    @Test
    fun `all supported languages have complete non-empty translations`() {
        val maps = stringsMap()
        val en = maps["en"] ?: error("en map missing")
        val expected = setOf("ru", "en", "es", "pt", "de", "fr", "zh", "hi")
        assertTrue(maps.keys.containsAll(expected))
        for ((lang, map) in maps) {
            for (key in en.keys) {
                val value = map[key]
                assertTrue("Missing key '$key' in '$lang'", value != null)
                assertFalse("Blank value for '$key' in '$lang'", value.isNullOrBlank())
            }
            for ((key, value) in map) {
                assertTrue("Empty translation '$key' in '$lang'", value.isNotBlank())
            }
        }
    }

    @Test
    fun `language follows system locale and falls back to english`() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.Builder().setLanguage("ru").build())
            assertEquals("ru", L10n.language)
            assertEquals("Подключить VPN".uppercase(), L10n.t("connect"))

            Locale.setDefault(Locale.Builder().setLanguage("de").build())
            assertEquals("de", L10n.language)
            assertEquals("VPN VERBINDEN", L10n.t("connect"))

            Locale.setDefault(Locale.Builder().setLanguage("ja").build())
            assertEquals("en", L10n.language)
            assertEquals("CONNECT VPN", L10n.t("connect"))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun `format arguments are applied`() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("Excluded from VPN: 3 apps", L10n.t("excluded", 3))
            assertEquals("unknown_key_xyz", L10n.t("unknown_key_xyz"))
        } finally {
            Locale.setDefault(original)
        }
    }
}
