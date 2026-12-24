package com.saschah.opennodal

import com.saschah.opennodal.ui.THIRD_PARTY
import com.saschah.opennodal.ui.paragraphs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LicensesTest {
    @Test
    fun everyLicenseHasItsTextAndEveryTextIsShown() {
        for (t in THIRD_PARTY) assertTrue((LICENSE_TEXTS[t.text]?.length ?: 0) > 500, t.name)
        assertEquals(LICENSE_TEXTS.keys, THIRD_PARTY.map { it.text }.toSet())
    }

    @Test
    fun paragraphsLoseTheirHardWrapsAndNoWords() {
        assertEquals(listOf("Title", "one two\n- three four\n(b) five", "Copyright A\nCopyright B"),
            paragraphs("Title\n=====\n\n  one\n  two\n - three\n   four\n (b) five\n\nCopyright A\nCopyright B\n"))
        fun words(s: String) = s.split(Regex("\\s+")).filter { w -> w.any { it != '=' && it != '-' } }
        for (t in LICENSE_TEXTS.values) assertEquals(words(t), words(paragraphs(t).joinToString("\n")))
    }
}
