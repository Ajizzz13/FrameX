package io.framex.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LanguageModeTest {
    @Test
    fun unknownKeysDefaultToEnglish() {
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromKey(null))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromKey(""))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromKey("fr"))
    }

    @Test
    fun knownKeysResolveEnglishAndIndonesian() {
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromKey("en"))
        assertEquals(AppLanguage.INDONESIAN, AppLanguage.fromKey("id"))
        assertEquals(AppLanguage.INDONESIAN, AppLanguage.fromKey("in"))
        assertEquals(AppLanguage.INDONESIAN, AppLanguage.fromKey("ID"))
    }
}
