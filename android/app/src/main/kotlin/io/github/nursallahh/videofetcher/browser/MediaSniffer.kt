package io.github.nursallahh.videofetcher.browser

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.StreamProtocol
import io.github.nursallahh.videofetcher.core.model.SubtitleTrack
import io.github.nursallahh.videofetcher.core.util.Ids
import io.github.nursallahh.videofetcher.core.util.MediaClassifier
import io.github.nursallahh.videofetcher.core.util.Urls
import org.json.JSONObject
import java.io.ByteArrayInputStream

/**
 * `WebView2CdpSniffer.cs` karşılığı.
 * - Aynı JS kancaları (fetch/XHR metin yanıtları, <video>/<source>, EME) belge başında enjekte edilir
 *   (androidx.webkit DOCUMENT_START_SCRIPT; desteklenmiyorsa onPageStarted'da).
 * - WebView yanıt gövdesi vermediği için `WebResourceResponseReceived` yerine `shouldInterceptRequest`
 *   ile URL/başlık sınıflandırması yapılır; gövde gerektiren tespit (gizlenmiş m3u8) JS kancasından gelir.
 * - Köprüye gelen her veri güvenilmez kabul edilir: tür ve boyut sınırlanır, hiçbir şey çalıştırılmaz.
 */
class MediaSniffer(
    private val onCandidate: (MediaCandidate) -> Unit,
    private val onDrm: (String) -> Unit,
    private val onPageChanged: (url: String) -> Unit,
    private val onTitle: (String) -> Unit,
    private val adBlockEnabled: () -> Boolean,
    /** F4: sayfadaki `<track>` ya da ağdan geçen .vtt/.srt altyazıları. */
    private val onSubtitle: (SubtitleTrack) -> Unit = {},
    /** Sayfadaki bağlantılar (adres, metin): dizi bölümlerini bulmak için. */
    private val onLinks: (List<Pair<String, String>>) -> Unit = {},
    /** Toplu bölüm indirmede: sayfa yüklenince videoyu sessizce oynatmayı dener (akış adresi ancak oynatınca görünür). */
    private val autoplay: Boolean = false,
    /** Sayfanın og:title ve ilk başlığı (h1): video adını bulmak için. */
    private val onMeta: (url: String, ogTitle: String?, h1: String?) -> Unit = { _, _, _ -> },
    /** Reklam engelinin durdurduğu yönlendirme (kullanıcıya kısa bilgi için). */
    private val onBlocked: (host: String) -> Unit = {},
    /** Geçmiş değişti (sayfa geçişi, JS ile adres değişimi): geri/ileri tuşlarının durumu için. */
    private val onHistory: (WebView) -> Unit = {},
    /** Kısa bilgi (ör. "video sesi kısıldı"). */
    private val onNotice: (String) -> Unit = {},
) {
    @Volatile private var appContext: android.content.Context? = null
    @Volatile private var pageUrl: String = ""
    /** Aynı akış adresi (oynatırken defalarca istenen MP4 aralıkları, yenilenen listeler) bir kez bildirilir. */
    private val seen: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
    @Volatile private var pageTitle: String = ""
    /**
     * Akış (adres yolu, sorgusuz) → ilk yakalandığı sayfa. Sayfa değişince eski sayfanın oynatıcısı birkaç istek daha
     * yapabiliyor; bunlar yeni sayfada "yakalandı" diye gösterilmesin. Aynı sayfaya geri dönülünce yine gösterilir.
     */
    private val capturedOn = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 600
    }
    private fun pageKey(u: String) = u.substringBefore('#').trimEnd('/')
    private fun mediaKey(u: String) = (android.net.Uri.parse(u).host ?: "") + Urls.pathOnly(u)
    @Volatile private var userAgent: String = ""

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    fun attach(webView: WebView) {
        userAgent = webView.settings.userAgentString
        appContext = webView.context.applicationContext
        webView.addJavascriptInterface(Bridge(), "VFBridge")
        val documentStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (documentStart) WebViewCompat.addDocumentStartJavaScript(webView, SnifferScript.JS, setOf("*"))
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                pageUrl = url
                // Önceki sayfanın başlığı sıfırlanır: yeni sayfanın videosu başlık gelmeden yakalanırsa önceki bölümün
                // adını almasın (adres yolundan geçici ad üretilir).
                pageTitle = ""
                seen.clear()
                onPageChanged(url)
                onHistory(view)
                if (!documentStart) view.evaluateJavascript(SnifferScript.JS, null)
            }

            override fun onPageFinished(view: WebView, url: String) {
                view.title?.let { pageTitle = it; onTitle(it) }
                onHistory(view)
                collectLinks(view)
                view.postDelayed({ collectLinks(view) }, 2_500) // sonradan yüklenen bölüm listeleri
                if (autoplay) view.evaluateJavascript(AUTOPLAY_JS, null)
            }

            // Tek sayfalı siteler (adres JS ile değişir, sayfa yeniden yüklenmez) geçmişi yalnız burada bildirir.
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                // Tek sayfalı sitede başka bir sayfaya geçildiyse (adres yolu değişti) eski yakalananlar temizlenir.
                if (!isReload && url != null && url.startsWith("http") && pageUrl.isNotEmpty() &&
                    (android.net.Uri.parse(url).host != android.net.Uri.parse(pageUrl).host || Urls.pathOnly(url).trimEnd('/') != Urls.pathOnly(pageUrl).trimEnd('/'))) {
                    pageUrl = url
                    seen.clear()
                    onPageChanged(url)
                    // Bu anda view.title çoğu zaman hâlâ eski sayfanınki: yeni başlık onReceivedTitle ile gelir.
                    pageTitle = ""
                }
                onHistory(view)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme ?: return true
                // Uygulama dışı şemalar (intent:, market: vb.) reklam yönlendirmelerinde sık; açılmaz.
                if (scheme != "http" && scheme != "https") return true
                if (!request.isForMainFrame || !adBlockEnabled()) return false
                val host = request.url.host
                // Reklam ağına giden her ana sayfa geçişi durdurulur (sayfa olduğu yerde kalır, hata sayfası açılmaz).
                if (MediaClassifier.isBlockedAdHost(host)) { onBlocked(host ?: "reklam"); return true }
                // Kullanıcı dokunmadan, betikle başka bir siteye atma (otomatik reklam yönlendirmesi) engellenir.
                // Sunucu yönlendirmeleri (giriş, kısa bağlantı vb.) ve kullanıcının dokunduğu bağlantılar serbest.
                val current = MediaClassifier.siteOf(runCatching { android.net.Uri.parse(view.url ?: pageUrl).host }.getOrNull())
                val target = MediaClassifier.siteOf(host)
                if (!request.hasGesture() && !request.isRedirect && current != null && target != null && current != target) {
                    onBlocked(host ?: target); return true
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (adBlockEnabled() && MediaClassifier.isBlockedAdHost(request.url.host)) {
                    // Ana çerçeve burada engellenirse WebView "güvenli açılamadı" hata sayfası gösterir; ana geçişler
                    // shouldOverrideUrlLoading'de durdurulur, burada yalnızca alt kaynaklar (reklam betiği, video, görsel) boşaltılır.
                    if (!request.isForMainFrame) return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
                if (MediaClassifier.isSubtitle(url)) emitSubtitle(url, null, null)
                val protocol = MediaClassifier.classify(url)
                if (protocol != null) emit(url, protocol, request.requestHeaders, null)
                return null
            }
        }
    }

    private fun emit(url: String, protocol: StreamProtocol, requestHeaders: Map<String, String>?, prefetched: String?) {
        if (!url.startsWith("http")) return
        val page = pageKey(pageUrl)
        val owner = synchronized(capturedOn) { capturedOn.getOrPut(mediaKey(url)) { page } }
        if (owner != page) return // önceki sayfanın oynatıcısından kalan istek
        if (!seen.add(url)) return
        val headers = buildSafeHeaders(url, requestHeaders)
        onCandidate(
            MediaCandidate(
                id = Ids.short(), url = url, title = pageTitle.ifBlank { titleFromUrl(pageUrl) }, protocol = protocol,
                resolution = when (protocol) { StreamProtocol.Hls -> "HLS"; StreamProtocol.Dash -> "DASH"; else -> "MP4" },
                headers = headers, prefetchedManifest = prefetched,
            ),
        )
    }

    /** Sayfa başlığı henüz yoksa adres yolundan ad ("…/dexter-1-sezon-5-bolum" → "Dexter - S01E05"). */
    private fun titleFromUrl(u: String): String =
        runCatching { io.github.nursallahh.videofetcher.core.util.MediaNamer.guess(null, null, null, u).display() }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "Video" } ?: (Urls.hostOf(u) ?: "Video")

    /** Tarayıcı yeni başlığı bildirdi (WebChromeClient.onReceivedTitle): tek sayfalı sitelerde de güncel kalır. */
    fun updateTitle(title: String?) {
        val t = title?.trim().orEmpty()
        if (t.isEmpty() || t.startsWith("http") || t == "about:blank") return
        pageTitle = t
        onTitle(t)
    }

    private fun emitSubtitle(url: String, lang: String?, label: String?) {
        // Önizleme küçük resim listeleri (storyboard .vtt) altyazı değildir.
        if (io.github.nursallahh.videofetcher.core.util.SubtitleLang.isThumbnailUrl(url)) return
        if (!seen.add("sub:$url")) return
        val path = Urls.pathOnly(url).lowercase()
        val format = when { path.endsWith(".srt") -> "srt"; path.endsWith(".m3u8") -> "hls"; else -> "vtt" }
        val t = SubtitleTrack(lang ?: "und", label.orEmpty(), url, format)
        onSubtitle(t.copy(language = io.github.nursallahh.videofetcher.core.util.SubtitleLang.fromHints(t)))
    }

    /** Sayfanın kendi oluşturduğu altyazı (blob ya da oynatıcının yüklediği satırlar): içerik data: adresiyle taşınır. */
    private fun emitSubtitleText(text: String, lang: String?, label: String?) {
        val key = "subtxt:" + text.length + ":" + text.hashCode()
        if (!seen.add(key)) return
        val data = "data:text/vtt;base64," + android.util.Base64.encodeToString(text.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val t = SubtitleTrack(lang ?: "und", label.orEmpty(), data, if (text.trimStart().startsWith("WEBVTT")) "vtt" else "srt")
        onSubtitle(t.copy(language = io.github.nursallahh.videofetcher.core.util.SubtitleLang.fromHints(t)))
    }

    /** `BuildSafeHeadersAsync` portu: yalnızca izin verilen başlıklar + çerezler + UA + Referer. */
    private fun buildSafeHeaders(url: String, req: Map<String, String>?): Map<String, String> {
        val out = linkedMapOf<String, String>()
        req?.forEach { (k, v) -> if (ALLOWED.any { it.equals(k, true) }) out[k] = v }
        if (out.keys.none { it.equals("User-Agent", true) } && userAgent.isNotBlank()) out["User-Agent"] = userAgent
        if (out.keys.none { it.equals("Referer", true) } && pageUrl.startsWith("http")) out["Referer"] = pageUrl
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }?.let { out["Cookie"] = it }
        return out
    }

    private fun collectLinks(view: WebView) {
        runCatching {
            val at = view.url ?: pageUrl
            view.evaluateJavascript(META_JS) { json ->
                runCatching {
                    val inner = io.github.nursallahh.videofetcher.core.util.Json.decode(json) as? String ?: return@runCatching
                    val m = io.github.nursallahh.videofetcher.core.util.Json.decode(inner) as? Map<*, *> ?: return@runCatching
                    onMeta(at, (m["og"] as? String)?.take(200)?.ifBlank { null }, (m["h1"] as? String)?.take(200)?.ifBlank { null })
                }
            }
        }
        runCatching {
            view.evaluateJavascript(LINKS_JS) { json ->
                val list = runCatching {
                    // evaluateJavascript sonucu JSON dizesi içinde JSON: önce dış tırnak çözülür.
                    val inner = io.github.nursallahh.videofetcher.core.util.Json.decode(json) as? String ?: return@runCatching emptyList()
                    (io.github.nursallahh.videofetcher.core.util.Json.decode(inner) as? List<*>).orEmpty().mapNotNull { e ->
                        val pair = e as? List<*> ?: return@mapNotNull null
                        val href = pair.getOrNull(0) as? String ?: return@mapNotNull null
                        if (!href.startsWith("http")) null else href.take(2048) to ((pair.getOrNull(1) as? String) ?: "").take(120)
                    }
                }.getOrDefault(emptyList())
                if (list.isNotEmpty()) onLinks(list)
            }
        }
    }

    inner class Bridge {
        /** Sitedeki oynatıcı için hatırlanan ses düzeyi (0..1) ya da boş. Tüm çerçevelerden (iframe oynatıcılar) çağrılır. */
        @JavascriptInterface
        fun volumePref(host: String?): String = appContext?.let { io.github.nursallahh.videofetcher.player.VolumeGuard.siteVolume(it, host)?.toString() }.orEmpty()

        /** Telefon sesi yüksek mi (ses koruması açıksa). */
        @JavascriptInterface
        fun systemLoud(): Boolean = appContext?.let { io.github.nursallahh.videofetcher.player.VolumeGuard.enabled(it) && io.github.nursallahh.videofetcher.player.VolumeGuard.systemLoud(it) } == true

        @JavascriptInterface
        fun post(json: String?) {
            if (json == null || json.length > MAX_MESSAGE) return
            runCatching {
                val o = JSONObject(json)
                when (o.optString("type")) {
                    "drm_detected" -> onDrm(o.optString("keySystem").take(80).ifBlank { "EME" })
                    "volume" -> appContext?.let { io.github.nursallahh.videofetcher.player.VolumeGuard.saveSiteVolume(it, o.optString("host").take(120), o.optDouble("volume", -1.0).toFloat()) }
                    "volume_lowered" -> onNotice("Telefon sesi yüksek: videonun sesi biraz kısıldı")
                    "media_manifest" -> {
                        val url = o.optString("url"); val content = o.optString("content")
                        val proto = if (o.optString("protocol") == "dash") StreamProtocol.Dash else StreamProtocol.Hls
                        if (url.startsWith("http") && content.isNotBlank()) emit(url, proto, null, content)
                    }
                    "subtitle_track" -> {
                        val url = o.optString("url")
                        if (url.startsWith("http")) emitSubtitle(url, o.optString("lang").take(16).ifBlank { null }, o.optString("label").take(80).ifBlank { null })
                    }
                    "subtitle_text" -> {
                        val text = o.optString("text")
                        if (text.length in 50..4_000_000) emitSubtitleText(text, o.optString("lang").take(16).ifBlank { null }, o.optString("label").take(80).ifBlank { null })
                    }
                    "video_element_src" -> {
                        val url = o.optString("url")
                        if (url.startsWith("http")) emit(url, MediaClassifier.classify(url) ?: StreamProtocol.DirectFile, null, null)
                    }
                }
            }
        }
    }

    companion object {
        private val ALLOWED = listOf("Referer", "Origin", "User-Agent", "Cookie", "Authorization", "Accept", "Accept-Language")
        private const val MAX_MESSAGE = 6 * 1024 * 1024
        private const val LINKS_JS = "JSON.stringify(Array.from(document.querySelectorAll('a[href]')).slice(0,1500).map(function(a){return [a.href,(a.textContent||'').trim().slice(0,100)]}))"
        private const val META_JS = "JSON.stringify({og:((document.querySelector('meta[property=\\\"og:title\\\"]')||{}).content||''),h1:((document.querySelector('h1')||{}).textContent||'').trim()})"
        private const val AUTOPLAY_JS = "(function(){try{document.querySelectorAll('video').forEach(function(v){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){})});}catch(e){}})()"
    }
}

object SnifferScript {
    /** `WebView2CdpSniffer.AttachAsync` içindeki betiğin Android köprüsüne uyarlanmış hali (altyazı kısmı v1'de yok). */
    const val JS = """
(() => {
  if (window.__vfHooked) return;
  window.__vfHooked = true;
  const post = (obj) => { try { window.VFBridge && window.VFBridge.post(JSON.stringify(obj)); } catch (e) {} };
  try {
    const origDrm = navigator.requestMediaKeySystemAccess;
    if (origDrm) {
      navigator.requestMediaKeySystemAccess = function(keySystem, configs) {
        post({ type: 'drm_detected', keySystem: String(keySystem) });
        return origDrm.apply(this, arguments);
      };
    }
  } catch (e) {}
  const isSrt = (t) => /^\uFEFF?\s*\d+\s*\r?\n\s*\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}\s*-->/.test(t.slice(0, 300));
  // Oynatıcı ayarlarındaki altyazı adresleri: "tracks":[{"file":".../tr.vtt","label":"Türkçe"}] (JW Player, Plyr, Video.js…)
  const subRe = /["'](?:file|src|url|path|subtitle|sub|caption)["']\s*:\s*["']([^"'\s]+?\.(?:vtt|srt|ass)(?:\?[^"'\s]*)?)["']/gi;
  const findSubs = (text, base) => {
    if (!text || text.length > 4194304) return;
    let m; let n = 0;
    subRe.lastIndex = 0;
    while ((m = subRe.exec(text)) && n++ < 40) {
      try {
        const u = new URL(m[1].replace(/\\\//g, '/'), base).href;
        if (seen.has(u)) continue; seen.add(u);
        // Etiket ve dil aynı nesnenin içinden okunur ({"file":…,"label":…}); komşu izin değerleri karışmasın.
        const a = text.lastIndexOf('{', m.index), b = text.indexOf('}', m.index);
        const around = text.slice(a >= 0 && m.index - a < 400 ? a : Math.max(0, m.index - 150), b >= 0 && b - m.index < 400 ? b : m.index + 150);
        const lab = (/["']label["']\s*:\s*["']([^"']{1,60})["']/i.exec(around) || [])[1] || '';
        const lang = (/["'](?:srclang|lang|language|code)["']\s*:\s*["']([a-zA-Z-]{2,8})["']/i.exec(around) || [])[1] || '';
        post({ type: 'subtitle_track', url: u, label: lab, lang: lang });
      } catch (e) {}
    }
  };
  const inspectText = (url, text) => {
    if (!url || !text || typeof text !== 'string' || text.length > 4194304) return;
    const t = text.trimStart();
    if (t.startsWith('WEBVTT') || isSrt(t)) { post({ type: 'subtitle_track', url: String(url) }); return; }
    if (t.startsWith('{') || t.startsWith('[')) { findSubs(text, String(url)); return; }
    if (t.startsWith('#EXTM3U')) post({ type: 'media_manifest', protocol: 'hls', url: String(url), content: text });
    else if (t.slice(0, 2048).includes('<MPD')) post({ type: 'media_manifest', protocol: 'dash', url: String(url), content: text });
  };
  // Ses: sitedeki oynatıcının ses düzeyi hatırlanır (uygulama yeniden açılınca uygulanır); telefon sesi yüksekse
  // ve hatırlanan bir düzey yoksa ilk oynatmada video sesi %60'a indirilir (aniden yüksek ses olmasın).
  try {
    const host = location.hostname;
    let pref = null;
    try { const p = window.VFBridge && window.VFBridge.volumePref(host); if (p) pref = parseFloat(p); } catch (e) {}
    let setting = false, lowered = false;
    const applied = new WeakSet();
    const applyVol = (v) => {
      if (!(v instanceof HTMLMediaElement) || applied.has(v)) return;
      applied.add(v);
      setting = true;
      try {
        if (pref !== null && !isNaN(pref)) v.volume = Math.min(1, Math.max(0, pref));
        else if (!lowered && v.volume >= 0.9 && window.VFBridge && window.VFBridge.systemLoud()) { v.volume = 0.6; lowered = true; post({ type: 'volume_lowered' }); }
      } catch (e) {}
      setTimeout(() => { setting = false; }, 400);
    };
    document.addEventListener('play', (e) => {
      const v = e.target;
      applyVol(v);
      // Oynatıcı kendi kayıtlı sesini sonradan basarsa bizimki yeniden uygulanır.
      setTimeout(() => { if (v instanceof HTMLMediaElement) { applied.delete(v); applyVol(v); } }, 900);
    }, true);
    document.addEventListener('volumechange', (e) => {
      const v = e.target;
      if (setting || !(v instanceof HTMLMediaElement) || v.muted) return;
      pref = v.volume;
      post({ type: 'volume', host: host, volume: v.volume });
    }, true);
  } catch (e) {}
  const origFetch = window.fetch;
  if (origFetch) {
    window.fetch = async function(...args) {
      const res = await origFetch.apply(this, args);
      try {
        const cl = parseInt((res.headers && res.headers.get('content-length')) || '0', 10);
        const reqUrl = (typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url)) || res.url;
        const ct = ((res.headers && res.headers.get('content-type')) || '').toLowerCase();
        const u = String(res.url || reqUrl || '').toLowerCase();
        // Yalnızca liste/altyazı olabilecek yanıtlar okunur; video/görsel gövdeleri kopyalanmaz (sayfa akıcılığı).
        const hinted = /\.(m3u8|mpd|vtt|srt|ass)(\?|#|$)/.test(u);
        const textish = /mpegurl|dash|vtt|srt|subrip|text\/|xml|json/.test(ct) && !/video\/|audio\/|image\/|font/.test(ct);
        if ((hinted || textish) && cl < 2097152) {
          res.clone().text().then(t => inspectText(res.url || reqUrl, t)).catch(() => {});
        }
      } catch (e) {}
      return res;
    };
  }
  const origOpen = XMLHttpRequest.prototype.open;
  const origSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function(method, url) { this.__vfUrl = url; return origOpen.apply(this, arguments); };
  XMLHttpRequest.prototype.send = function() {
    this.addEventListener('load', function() {
      try {
        if (this.responseType === '' || this.responseType === 'text') inspectText(this.responseURL || this.__vfUrl, this.responseText);
        else if (this.responseType === 'json' && this.response) findSubs(JSON.stringify(this.response), this.responseURL || this.__vfUrl);
      } catch (e) {}
    });
    return origSend.apply(this, arguments);
  };
  const seen = new Set();
  const sentCues = new Map();
  const vttTime = (x) => { const h = Math.floor(x / 3600), m = Math.floor(x / 60) % 60, s = x % 60; return String(h).padStart(2, '0') + ':' + String(m).padStart(2, '0') + ':' + s.toFixed(3).padStart(6, '0'); };
  const scan = () => {
    try {
      document.querySelectorAll('track[src]').forEach(el => {
        const s = el.src;
        if (!s || seen.has(s)) return;
        seen.add(s);
        if (s.startsWith('http')) post({ type: 'subtitle_track', url: s, lang: el.srclang || '', label: el.label || '' });
        else if (s.startsWith('blob:')) {
          // Oynatıcının kendi ürettiği altyazı (blob): içerik okunup gönderilir.
          fetch(s).then(r => r.text()).then(t => { if (t && t.length < 4194304) post({ type: 'subtitle_text', text: t, lang: el.srclang || '', label: el.label || '' }); }).catch(() => {});
        }
      });
      // Oynatıcının yüklediği altyazı satırları (hls.js, Shaka, Video.js metin izleri): kapalı izler görünmeden yüklensin diye "hidden".
      document.querySelectorAll('video').forEach(v => {
        const tts = v.textTracks; if (!tts) return;
        for (let i = 0; i < tts.length; i++) {
          const tr = tts[i];
          if (tr.kind !== 'subtitles' && tr.kind !== 'captions') continue;
          if (tr.mode === 'disabled') { try { tr.mode = 'hidden'; } catch (e) {} }
          const cues = tr.cues; if (!cues || cues.length < 20) continue;
          const last = cues[cues.length - 1].endTime;
          const dur = isFinite(v.duration) ? v.duration : 0;
          // Yalnız (neredeyse) tamamı yüklenmiş altyazı gönderilir; parça parça yüklenenler yarım kalmasın.
          if (dur > 0 && last < dur * 0.7) continue;
          const key = (v.currentSrc || '') + '|' + i + '|' + (tr.label || '') + '|' + (tr.language || '');
          if (sentCues.get(key) === cues.length) continue;
          sentCues.set(key, cues.length);
          let out = 'WEBVTT\n\n';
          for (let k = 0; k < cues.length && k < 20000; k++) { const c = cues[k]; out += vttTime(c.startTime) + ' --> ' + vttTime(c.endTime) + '\n' + (c.text || '') + '\n\n'; }
          post({ type: 'subtitle_text', text: out, lang: tr.language || '', label: (tr.label || '') + ' (oynatıcı)' });
        }
      });
      // Sayfa içi oynatıcı ayarları (jwplayer().setup({tracks:[…]}) vb.)
      document.querySelectorAll('script:not([src])').forEach(sc => {
        if (sc.__vfDone) return; sc.__vfDone = true;
        const t = sc.textContent || '';
        if (/\.(vtt|srt|ass)/i.test(t)) findSubs(t, location.href);
      });
      document.querySelectorAll('video, video source').forEach(el => {
        const s = el.currentSrc || el.src;
        if (s && s.startsWith('http') && !seen.has(s)) { seen.add(s); post({ type: 'video_element_src', url: s }); }
      });
    } catch (e) {}
  };
  const start = () => {
    scan();
    // DOM her değiştiğinde değil, en çok 400 ms'de bir taranır (ağır sayfalarda takılmayı önler).
    let pending = false;
    const scanSoon = () => { if (pending) return; pending = true; setTimeout(() => { pending = false; scan(); }, 400); };
    new MutationObserver(scanSoon).observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
    document.addEventListener('play', scan, true);
    // Altyazı satırları oynatma sırasında yüklenir: ilk dakikalarda birkaç kez daha bakılır.
    let ticks = 0; const iv = setInterval(() => { scan(); if (++ticks > 20) clearInterval(iv); }, 6000);
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start); else start();
})();
"""
}
