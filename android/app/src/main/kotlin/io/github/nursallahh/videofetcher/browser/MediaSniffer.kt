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
) {
    @Volatile private var pageUrl: String = ""
    @Volatile private var pageTitle: String = ""
    @Volatile private var userAgent: String = ""

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    fun attach(webView: WebView) {
        userAgent = webView.settings.userAgentString
        webView.addJavascriptInterface(Bridge(), "VFBridge")
        val documentStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (documentStart) WebViewCompat.addDocumentStartJavaScript(webView, SnifferScript.JS, setOf("*"))
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                pageUrl = url
                onPageChanged(url)
                if (!documentStart) view.evaluateJavascript(SnifferScript.JS, null)
            }

            override fun onPageFinished(view: WebView, url: String) {
                view.title?.let { pageTitle = it; onTitle(it) }
                collectLinks(view)
                view.postDelayed({ collectLinks(view) }, 2_500) // sonradan yüklenen bölüm listeleri
                if (autoplay) view.evaluateJavascript(AUTOPLAY_JS, null)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme ?: return true
                // Uygulama dışı şemalar (intent:, market: vb.) reklam yönlendirmelerinde sık; açılmaz.
                return scheme != "http" && scheme != "https"
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (adBlockEnabled() && MediaClassifier.isBlockedAdHost(request.url.host)) {
                    return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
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
        val headers = buildSafeHeaders(url, requestHeaders)
        onCandidate(
            MediaCandidate(
                id = Ids.short(), url = url, title = pageTitle.ifBlank { Urls.hostOf(pageUrl) ?: "Video" }, protocol = protocol,
                resolution = when (protocol) { StreamProtocol.Hls -> "HLS"; StreamProtocol.Dash -> "DASH"; else -> "MP4" },
                headers = headers, prefetchedManifest = prefetched,
            ),
        )
    }

    private fun emitSubtitle(url: String, lang: String?, label: String?) {
        val path = Urls.pathOnly(url).lowercase()
        val format = when { path.endsWith(".srt") -> "srt"; path.endsWith(".m3u8") -> "hls"; else -> "vtt" }
        val guess = lang ?: Regex("""(?:^|[/_.-])(tr|en|de|fr|es|ar|ru)(?:[/_.-]|$)""").find(path)?.groupValues?.get(1) ?: "und"
        onSubtitle(SubtitleTrack(guess, label ?: "Altyazı ($guess)", url, format))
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
        @JavascriptInterface
        fun post(json: String?) {
            if (json == null || json.length > MAX_MESSAGE) return
            runCatching {
                val o = JSONObject(json)
                when (o.optString("type")) {
                    "drm_detected" -> onDrm(o.optString("keySystem").take(80).ifBlank { "EME" })
                    "media_manifest" -> {
                        val url = o.optString("url"); val content = o.optString("content")
                        val proto = if (o.optString("protocol") == "dash") StreamProtocol.Dash else StreamProtocol.Hls
                        if (url.startsWith("http") && content.isNotBlank()) emit(url, proto, null, content)
                    }
                    "subtitle_track" -> {
                        val url = o.optString("url")
                        if (url.startsWith("http")) emitSubtitle(url, o.optString("lang").take(16).ifBlank { null }, o.optString("label").take(80).ifBlank { null })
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
        private const val MAX_MESSAGE = 3 * 1024 * 1024
        private const val LINKS_JS = "JSON.stringify(Array.from(document.querySelectorAll('a[href]')).slice(0,1500).map(function(a){return [a.href,(a.textContent||'').trim().slice(0,100)]}))"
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
  const inspectText = (url, text) => {
    if (!url || !text || typeof text !== 'string' || text.length > 2097152) return;
    const t = text.trimStart();
    if (t.startsWith('WEBVTT')) { post({ type: 'subtitle_track', url: String(url) }); return; }
    if (t.startsWith('#EXTM3U')) post({ type: 'media_manifest', protocol: 'hls', url: String(url), content: text });
    else if (t.slice(0, 2048).includes('<MPD')) post({ type: 'media_manifest', protocol: 'dash', url: String(url), content: text });
  };
  const origFetch = window.fetch;
  if (origFetch) {
    window.fetch = async function(...args) {
      const res = await origFetch.apply(this, args);
      try {
        const cl = parseInt((res.headers && res.headers.get('content-length')) || '0', 10);
        if (cl === 0 || cl < 2097152) {
          const reqUrl = (typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url)) || res.url;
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
      try { if (this.responseType === '' || this.responseType === 'text') inspectText(this.responseURL || this.__vfUrl, this.responseText); } catch (e) {}
    });
    return origSend.apply(this, arguments);
  };
  const seen = new Set();
  const scan = () => {
    try {
      document.querySelectorAll('track[src]').forEach(el => {
        const s = el.src;
        if (s && s.startsWith('http') && !seen.has(s)) { seen.add(s); post({ type: 'subtitle_track', url: s, lang: el.srclang || '', label: el.label || '' }); }
      });
      document.querySelectorAll('video, video source').forEach(el => {
        const s = el.currentSrc || el.src;
        if (s && s.startsWith('http') && !seen.has(s)) { seen.add(s); post({ type: 'video_element_src', url: s }); }
      });
    } catch (e) {}
  };
  const start = () => {
    scan();
    new MutationObserver(scan).observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
    document.addEventListener('play', scan, true);
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start); else start();
})();
"""
}
