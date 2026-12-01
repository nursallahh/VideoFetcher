(() => {
  if (window.__vfHooked) return;
  window.__vfHooked = true;
  const post = (obj) => { try { window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.vf && window.webkit.messageHandlers.vf.postMessage(JSON.stringify(obj)); } catch (e) {} };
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
    try { const p = (window.__vfVolumes || {})[host]; if (p !== undefined && p !== null) pref = parseFloat(p); } catch (e) {}
    let setting = false, lowered = false;
    const applied = new WeakSet();
    const applyVol = (v) => {
      if (!(v instanceof HTMLMediaElement) || applied.has(v)) return;
      applied.add(v);
      setting = true;
      try {
        if (pref !== null && !isNaN(pref)) v.volume = Math.min(1, Math.max(0, pref));
        else if (!lowered && v.volume >= 0.9 && window.__vfLoud === true) { v.volume = 0.6; lowered = true; post({ type: 'volume_lowered' }); }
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

// iOS: sayfanın yüklediği kaynak adresleri (PerformanceObserver). Yerel oynatıcı .m3u8 isteklerini JS'e göstermez;
// adres yine de kaynak zamanlamasında görünür.
(() => {
  if (window.__vfPerf) return; window.__vfPerf = true;
  const post = (obj) => { try { window.webkit.messageHandlers.vf.postMessage(JSON.stringify(obj)); } catch (e) {} };
  const sent = new Set();
  const look = (u) => {
    if (!u || sent.has(u)) return;
    const p = u.split('#')[0].split('?')[0].toLowerCase();
    if (/\.(m3u8|mpd|mp4|m4v|webm|mov|vtt|srt)$/.test(p) || p.includes('.m3u8/')) { sent.add(u); post({ type: 'resource', url: u }); }
  };
  try {
    (performance.getEntriesByType('resource') || []).forEach(e => look(e.name));
    new PerformanceObserver(l => l.getEntries().forEach(e => look(e.name))).observe({ type: 'resource', buffered: true });
  } catch (e) {}

  // Ses kaynağı sekmeleri (Türkçe dublaj / altyazılı / orijinal): tıklanan sekmenin adı bildirilir; ana sayfada
  // sekmelerin işaret ettiği oynatıcı adresleri toplanır (uygulama diğer dilleri arka planda yoklar).
  const langRe = /(dubl|altyaz|t[üu]rk[çc]e|ingilizce|english|orijinal|original|\bTR\b|\bEN\b|seslendirme|subtitle|dub\b|sub\b)/i;
  const attrUrl = (el) => {
    for (const a of ['data-src', 'data-url', 'data-link', 'data-frame', 'data-embed', 'data-video', 'data-iframe', 'data-player', 'data-href', 'href', 'value']) {
      const v = el.getAttribute && el.getAttribute(a);
      if (v && !/^(#|javascript:)/i.test(v) && v.length < 2000) {
        try { const u = new URL(v, location.href).href; if (/^https?:/i.test(u)) return u; } catch (e) {}
      }
    }
    return '';
  };
  document.addEventListener('click', (ev) => {
    try {
      let el = ev.target; let n = 0;
      while (el && n++ < 4) {
        const t = (el.innerText || el.textContent || el.getAttribute && (el.getAttribute('title') || el.getAttribute('aria-label')) || '').trim().slice(0, 60);
        if (t && langRe.test(t)) { post({ type: 'source_tab', label: t, url: attrUrl(el) }); return; }
        el = el.parentElement;
      }
    } catch (e) {}
  }, true);
  if (window.top === window) {
    let lastAlts = '';
    const scanAlts = () => {
      try {
        const out = [];
        document.querySelectorAll('a,button,li,span,div,option').forEach(el => {
          if (out.length >= 12) return;
          const t = (el.innerText || el.textContent || '').trim();
          if (!t || t.length > 40 || !langRe.test(t)) return;
          const u = attrUrl(el);
          if (u && u.split('#')[0] !== location.href.split('#')[0]) out.push({ label: t.slice(0, 40), url: u });
        });
        document.querySelectorAll('iframe').forEach(f => {
          const u = f.src || f.getAttribute('data-src') || '';
          if (/^https?:/i.test(u) && out.length < 16) out.push({ label: (f.title || f.name || '').slice(0, 40), url: u, frame: true });
        });
        const key = JSON.stringify(out);
        if (key !== lastAlts && out.length) { lastAlts = key; post({ type: 'source_alts', items: out }); }
      } catch (e) {}
    };
    let tm = null;
    const sched = () => { clearTimeout(tm); tm = setTimeout(scanAlts, 1200); };
    document.addEventListener('DOMContentLoaded', sched);
    window.addEventListener('load', sched);
    try { new MutationObserver(sched).observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['src', 'data-src', 'class'] }); } catch (e) {}
  }
})();
