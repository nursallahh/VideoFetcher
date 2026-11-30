package io.github.nursallahh.videofetcher.core

import io.github.nursallahh.videofetcher.core.net.HttpFetcher
import io.github.nursallahh.videofetcher.core.net.HttpResponse
import io.github.nursallahh.videofetcher.core.util.OnlineSubtitles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * "Dexter 1. sezon 3. bölüm" araması: gerçek servislerin yanıt biçimleriyle (IMDb önerileri, OpenSubtitles v3).
 * Hatalar: (1) "Dexter - S01E03" adında sezon/bölüm kayboluyordu, (2) IMDb'nin ilk sonucu "Dexter: Resurrection"
 * seçiliyordu, (3) karma listesi başka dillerde sonuç verince Türkçe liste hiç sorgulanmıyordu.
 */
class OnlineSearchTests {
    private val requested = mutableListOf<String>()

    private val http = object : HttpFetcher {
        override fun open(url: String, headers: Map<String, String>, method: String, range: LongRange?): HttpResponse {
            synchronized(requested) { requested += url }
            val body = when {
                url.contains("media-imdb.com/suggestion/d/dexter.json") -> """{"d":[
                    {"id":"tt33043892","l":"Dexter: Resurrection","q":"TV series","qid":"tvSeries","y":2025},
                    {"id":"tt0773262","l":"Dexter","q":"TV series","qid":"tvSeries","y":2006},
                    {"id":"nm0223315","l":"Larry Poindexter"},
                    {"id":"tt14164730","l":"Dexter: New Blood","q":"TV mini-series","qid":"tvMiniSeries","y":2021}]}"""
                url.contains("strem.io/subtitles/series/tt0773262:1:3/videoHash=") -> """{"subtitles":[
                    {"id":"9","url":"https://subs5.strem.io/x/9","lang":"eng","subtitleFileName":"Dexter.S01E03.720p.srt"}]}"""
                url.contains("strem.io/subtitles/series/tt0773262:1:3.json") -> """{"subtitles":[
                    {"id":"1","url":"https://subs5.strem.io/x/1","lang":"spa","subtitleFileName":"dexter.s01e03.hdtv.srt"},
                    {"id":"2","url":"https://subs5.strem.io/x/2","lang":"tur","subtitleFileName":"dexter.s01e03.hdtv.xvid-notv.srt","releaseFormat":"HDTV"},
                    {"id":"3","url":"https://subs5.strem.io/x/3","lang":"tur","subtitleFileName":"Dexter.S01E03.1080p.NF.WEB-DL.srt","releaseFormat":"WEB-DL"},
                    {"id":"4","url":"https://subs5.strem.io/x/4","lang":"eng","subtitleFileName":"Dexter.S01E03.srt"}]}"""
                else -> null
            }
            return if (body == null) HttpResponse(404, emptyMap(), ByteArrayInputStream(ByteArray(0)), url, {})
            else HttpResponse(200, emptyMap(), ByteArrayInputStream(body.toByteArray()), url, {})
        }
    }

    @Test fun parse_appFileNameKeepsEpisode() {
        listOf("Dexter - S01E03 [1080p]", "Dexter - S01E03 - Popping Cherry", "Dexter 1. Sezon 3. Bölüm izle | dizisitesi", "Dexter.S01E03.1080p.WEB").forEach { n ->
            val q = OnlineSubtitles.parse(n)
            assertEquals(n, "Dexter", q.title); assertEquals(n, 1, q.season); assertEquals(n, 3, q.episode)
        }
    }

    @Test fun dexterS01E03_turkish() {
        val f = java.io.File.createTempFile("vid", ".mp4").apply { writeBytes(ByteArray(300 * 1024) { it.toByte() }); deleteOnExit() }
        val hits = OnlineSubtitles(http).search("Dexter - S01E03 [1080p]", "tr", file = f)
        assertTrue("istekler: $requested", hits.isNotEmpty())
        assertTrue("doğru dizi: $requested", requested.none { it.contains("tt33043892") })
        assertEquals(listOf("https://subs5.strem.io/x/3", "https://subs5.strem.io/x/2"), hits.map { it.url })
        assertTrue(hits.all { it.language == "tr" })
        assertTrue(hits.first().name, hits.first().name.contains("NF.WEB-DL")) // sürüm adı görünür, WEB önde
    }
}
