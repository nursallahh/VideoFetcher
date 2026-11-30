package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.util.MediaNamer
import org.junit.Assert.assertEquals
import org.junit.Test

/** Sayfa başlığı önceki bölümden kalmışsa numara adresten alınır ("bir önceki bölümün adı yazılıyor" hatası). */
class NamingStaleTitleTests {
    @Test fun staleTitle_urlWins() {
        val n = MediaNamer.guess("Dexter 1. Sezon 4. Bölüm izle | Site", null, null, "https://site.com/dizi/dexter-1-sezon-5-bolum")
        assertEquals("Dexter - S01E05", n.display())
        val m = MediaNamer.guess("Dexter S02E07 izle", null, null, "https://site.com/dexter/sezon-2-bolum-8")
        assertEquals("Dexter - S02E08", m.display())
    }

    @Test fun matchingTitle_unchanged() {
        val n = MediaNamer.guess("Dexter 1. Sezon 5. Bölüm izle | Site", null, null, "https://site.com/dizi/dexter-1-sezon-5-bolum")
        assertEquals("Dexter - S01E05", n.display())
        // Adreste numara yoksa başlık kullanılır
        val m = MediaNamer.guess("Dexter 1. Sezon 5. Bölüm izle", null, null, "https://site.com/watch?id=8812")
        assertEquals("Dexter - S01E05", m.display())
    }

    @Test fun urlOnly() {
        assertEquals("Dexter - S01E05", MediaNamer.guess(null, null, null, "https://site.com/dizi/dexter-1-sezon-5-bolum").display())
    }
}
