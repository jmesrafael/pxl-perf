package com.pixelperfect

import com.pixelperfect.update.Updater
import org.junit.Assert.*
import org.junit.Test

class UpdaterTest {
    private val sha = "a".repeat(64)
    private fun json(code: Int = 5, apk: String = "PixelPerfect-debug.apk", s: String = sha) =
        """{"versionCode":$code,"versionName":"1.4","apkUrl":"$apk","sha256":"$s","notes":"Faster"}"""

    @Test fun parsesAndResolvesRelativeApkUrl() {
        val i = Updater.parse(json(), "https://x.vercel.app/version.json")!!
        assertEquals("https://x.vercel.app/PixelPerfect-debug.apk", i.apkUrl)
        assertEquals(5, i.versionCode); assertEquals("1.4", i.versionName)
    }
    @Test fun rejectsNonHttpsBadHashAndGarbage() {
        assertNull(Updater.parse(json(apk = "http://x/a.apk"), "http://x/version.json"))
        assertNull(Updater.parse(json(s = "zz"), "https://x/version.json"))
        assertNull(Updater.parse("not json", "https://x/version.json"))
        assertNull(Updater.parse("""{"versionCode":1}""", "https://x/version.json"))
    }
    @Test fun newerOnlyWhenHigher() {
        val i = Updater.parse(json(code = 5), "https://x/version.json")!!
        assertTrue(Updater.isNewer(i, 4)); assertFalse(Updater.isNewer(i, 5)); assertFalse(Updater.isNewer(i, 9))
    }
}
