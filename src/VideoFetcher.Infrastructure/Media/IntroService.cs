using System.Text.Json;
using Microsoft.Extensions.Logging;
using VideoFetcher.Core.Services;
using VideoFetcher.Infrastructure.Settings;
using VideoFetcher.Infrastructure.Subtitles;

namespace VideoFetcher.Infrastructure.Media;

/// <summary>
/// Dizi ve animelerde giriş / jenerik bulucu. Sıra:
/// 1. Topluluk veritabanları: AniSkip (anime; MAL kimliği Jikan'dan), SkipDB (diziler; IMDb + sezon + bölüm).
/// 2. Ses parmak izi: aynı dizinin daha önce indirilen bölümleriyle karşılaştırılır (Jellyfin Intro Skipper yöntemi).
///    İlk bölümde eşleşecek bölüm yoktur; ikinci bölüm inince ikisi birden bulunur.
/// Sonuçlar oynatıcıdaki "Giriş atlansın mı?" sorusu için saklanır ve MP4'e bölüm işareti olarak yazılır (VLC).
/// </summary>
public sealed class IntroService
{
    private sealed class Entry
    {
        public string Path { get; set; } = "";
        public string Series { get; set; } = "";
        public int? Season { get; set; }
        public int? Episode { get; set; }
        public long? IntroStartMs { get; set; }
        public long? IntroEndMs { get; set; }
        public long? CreditsStartMs { get; set; }
        public long? CreditsEndMs { get; set; }
        public long? RecapStartMs { get; set; }
        public long? RecapEndMs { get; set; }
        public string Source { get; set; } = "";

        [System.Text.Json.Serialization.JsonIgnore]
        public SkipInfo Info => new(IntroStartMs, IntroEndMs, CreditsStartMs, CreditsEndMs, RecapStartMs, RecapEndMs, Source);

        public void Set(SkipInfo i)
        {
            IntroStartMs = i.IntroStartMs; IntroEndMs = i.IntroEndMs; CreditsStartMs = i.CreditsStartMs; CreditsEndMs = i.CreditsEndMs;
            RecapStartMs = i.RecapStartMs; RecapEndMs = i.RecapEndMs; Source = i.Source;
        }
    }

    private readonly IHttpClientFactory _httpFactory;
    private readonly OpenSubtitlesService _subs;
    private readonly ILogger<IntroService> _logger;
    private readonly SemaphoreSlim _one = new(1, 1); // ses çözme ağır: analizler sırayla
    private readonly object _gate = new();
    private Dictionary<string, Entry>? _entries;
    private readonly System.Collections.Concurrent.ConcurrentDictionary<string, string> _reasons = new();

    /// <summary>Son analizde giriş neden bulunamadı (kullanıcıya gösterilir).</summary>
    public string? ReasonFor(string path) => _reasons.TryGetValue(Key(path), out var r) ? r : null;

    // Oynatıcıda açık dosyalar: bölüm işaretleri (dosyanın kopyalanıp değiştirilmesi) oynatıcı kapanınca yazılır.
    private readonly System.Collections.Concurrent.ConcurrentDictionary<string, bool> _playing = new();
    private readonly System.Collections.Concurrent.ConcurrentDictionary<string, bool> _pendingChapters = new();

    public void SetPlaying(string path, bool playing)
    {
        if (playing) _playing[Key(path)] = true;
        else _playing.TryRemove(Key(path), out _);
    }

    /// <summary>Oynatıcı kapanınca arka planda: oynatma sırasında ertelenen bölüm işaretlerini yazar.</summary>
    public async Task FlushChaptersAsync(string path)
    {
        if (!_pendingChapters.TryRemove(Key(path), out _)) return;
        if (Lookup(path) is not { } info) return;
        await Task.Delay(1_500); // oynatıcının dosyayı bırakması için
        await WriteChaptersSafeAsync(path, info, CancellationToken.None);
    }

    private static string StorePath => Path.Combine(AppSettings.Directory, "skips.json");
    private static string FpDir => Path.Combine(AppSettings.Directory, "fp");

    public IntroService(IHttpClientFactory httpFactory, OpenSubtitlesService subs, ILogger<IntroService> logger)
    {
        _httpFactory = httpFactory; _subs = subs; _logger = logger;
    }

    private Dictionary<string, Entry> Entries
    {
        get
        {
            if (_entries is not null) return _entries;
            try { if (File.Exists(StorePath)) _entries = JsonSerializer.Deserialize<Dictionary<string, Entry>>(File.ReadAllText(StorePath)); } catch { }
            return _entries ??= new Dictionary<string, Entry>();
        }
    }

    private static string Key(string path) => Path.GetFullPath(path).ToLowerInvariant();

    public SkipInfo? Lookup(string path)
    {
        lock (_gate) return Entries.TryGetValue(Key(path), out var e) && (e.Info.HasIntro || e.Info.HasCredits) ? e.Info : null;
    }

    public bool Has(string path) => Lookup(path) is not null;

    private void Save(Entry e)
    {
        lock (_gate)
        {
            Entries[Key(e.Path)] = e;
            try
            {
                Directory.CreateDirectory(AppSettings.Directory);
                File.WriteAllText(StorePath, JsonSerializer.Serialize(Entries));
            }
            catch { }
        }
    }

    /// <summary>İndirme bitince ya da "Girişleri bul" ile çağrılır. Dizi değilse ya da bulunamazsa null.</summary>
    public async Task<SkipInfo?> AnalyzeAsync(string path, CancellationToken ct)
    {
        var name = EpisodeName.Parse(Path.GetFileName(path));
        if (!name.IsSeries || name.Episode is not int ep) { _reasons[Key(path)] = "dosya adında sezon/bölüm (S01E03) yok"; return null; }
        await _one.WaitAsync(ct);
        try
        {
            if (Lookup(path) is { HasIntro: true } known) return known;
            long dur = await FfmpegTools.DurationMsAsync(path, ct);
            if (dur < 60_000) return null;
            string series = EpisodeName.Fold(name.Title);
            var entry = new Entry { Path = path, Series = series, Season = name.Season, Episode = ep };

            // 1) Topluluk veritabanı
            SkipInfo? online = null;
            try { online = await FindOnlineAsync(name.Title, name.Season, ep, dur, ct); }
            catch (OperationCanceledException) { throw; }
            catch (Exception ex) { _logger.LogInformation("Çevrimiçi giriş araması başarısız: {Type}", ex.GetType().Name); }

            // 2) Ses parmak izi (çevrimiçi sonuç olsa da saklanır: sonraki bölümlerle karşılaştırma için)
            var (iFrom, iTo) = IntroDetector.IntroWindow(dur);
            var (cFrom, cTo) = IntroDetector.CreditsWindow(dur);
            var intro = await FfmpegTools.FingerprintAsync(path, iFrom, iTo, ct);
            var credits = await FfmpegTools.FingerprintAsync(path, cFrom, cTo, ct);
            string seriesDir = Path.Combine(FpDir, EpisodeName.SafeFileName(series));
            string myFp = Path.Combine(seriesDir, EpisodeName.SafeFileName(Path.GetFileNameWithoutExtension(path)) + ".fp");
            if (intro is not null || credits is not null) SavePrints(myFp, path, dur, intro, credits);
            else _reasons[Key(path)] = "videonun sesi okunamadı (ffmpeg)";

            var info = online ?? new SkipInfo(Source: "Ses parmak izi");
            if (!info.HasIntro || !info.HasCredits)
            {
                var others = Directory.Exists(seriesDir)
                    ? new DirectoryInfo(seriesDir).GetFiles("*.fp").Where(f => !string.Equals(f.FullName, Path.GetFullPath(myFp), StringComparison.OrdinalIgnoreCase))
                        .OrderByDescending(f => f.LastWriteTimeUtc).Take(4).ToList()
                    : new List<FileInfo>();
                foreach (var of in others)
                {
                    var other = LoadPrints(of.FullName);
                    if (other is null || !File.Exists(other.Value.Path)) continue;
                    Entry otherEntry;
                    lock (_gate) otherEntry = Entries.TryGetValue(Key(other.Value.Path), out var oe) ? oe : new Entry { Path = other.Value.Path, Series = series };
                    bool otherChanged = false;
                    if (!info.HasIntro && intro is not null && other.Value.Intro is not null && IntroDetector.Match(intro, other.Value.Intro) is { } s)
                    {
                        info = info with { IntroStartMs = Snap(s.AStartMs), IntroEndMs = s.AEndMs };
                        if (!otherEntry.Info.HasIntro) { otherEntry.IntroStartMs = Snap(s.BStartMs); otherEntry.IntroEndMs = s.BEndMs; otherChanged = true; }
                    }
                    if (!info.HasCredits && credits is not null && other.Value.Credits is not null
                        && IntroDetector.Match(credits, other.Value.Credits, minMs: 20_000, maxMs: 240_000) is { } c)
                    {
                        info = info with { CreditsStartMs = c.AStartMs, CreditsEndMs = dur - c.AEndMs > 15_000 ? c.AEndMs : null };
                        if (!otherEntry.Info.HasCredits) { otherEntry.CreditsStartMs = c.BStartMs; otherChanged = true; }
                    }
                    if (otherChanged)
                    {
                        if (string.IsNullOrEmpty(otherEntry.Source)) otherEntry.Source = "Ses parmak izi";
                        Save(otherEntry);
                        await WriteChaptersSafeAsync(otherEntry.Path, otherEntry.Info, ct);
                    }
                    if (info.HasIntro && info.HasCredits) break;
                }
            }
            entry.Set(info);
            Save(entry);
            if (!info.HasIntro && !info.HasCredits)
            {
                int scanned = Directory.Exists(seriesDir) ? Directory.GetFiles(seriesDir, "*.fp").Length : 0;
                if (!_reasons.ContainsKey(Key(path)))
                    _reasons[Key(path)] = scanned < 2 ? "aynı diziden taranmış başka bölüm yok" : "bölümlerde ortak giriş müziği bulunamadı (⏭ ile elle işaretleyebilirsiniz)";
                return null;
            }
            _reasons.TryRemove(Key(path), out _);
            await WriteChaptersSafeAsync(path, info, ct);
            return info;
        }
        finally { _one.Release(); }
    }

    /// <summary>
    /// Oynatıcı açılınca: aynı dizinin henüz taranmamış yakın bölümleri (en çok 3) önce, sonra bu bölüm taranır;
    /// böylece "Girişleri bul"a basılmadan da iki bölüm varsa giriş bulunur.
    /// </summary>
    public async Task<SkipInfo?> AnalyzeSeriesAsync(string path, CancellationToken ct)
    {
        if (Lookup(path) is { HasIntro: true } known) return known;
        var me = EpisodeName.Parse(Path.GetFileName(path));
        if (!me.IsSeries) return await AnalyzeAsync(path, ct);
        string series = EpisodeName.Fold(me.Title);
        string fpDir = Path.Combine(FpDir, EpisodeName.SafeFileName(series));
        try
        {
            string dir = Path.GetDirectoryName(path)!;
            string root = Path.GetDirectoryName(dir) ?? dir;
            var siblings = Directory.EnumerateFiles(root, "*.mp4", SearchOption.AllDirectories).Take(3000)
                .Where(f => !string.Equals(Path.GetFullPath(f), Path.GetFullPath(path), StringComparison.OrdinalIgnoreCase))
                .Select(f => (File: f, Name: EpisodeName.Parse(Path.GetFileName(f))))
                .Where(x => x.Name.IsSeries && EpisodeName.Fold(x.Name.Title) == series)
                .Where(x => !File.Exists(Path.Combine(fpDir, EpisodeName.SafeFileName(Path.GetFileNameWithoutExtension(x.File)) + ".fp")))
                .OrderBy(x => Math.Abs(((x.Name.Season ?? 1) * 1000 + (x.Name.Episode ?? 0)) - ((me.Season ?? 1) * 1000 + (me.Episode ?? 0))))
                .Take(3).ToList();
            foreach (var s in siblings) { try { await AnalyzeAsync(s.File, ct); } catch (OperationCanceledException) { throw; } catch { } }
        }
        catch (OperationCanceledException) { throw; }
        catch { }
        return await AnalyzeAsync(path, ct);
    }

    /// <summary>
    /// Girişi elle işaretleme (oynatıcıdan): bu bölüme kaydedilir; aynı dizinin taranmış diğer bölümlerinde bu giriş
    /// müziği ses parmak iziyle aranır, bulunanlara da uygulanır. Kaç bölüme daha uygulandığını döndürür.
    /// </summary>
    public async Task<int> MarkAsync(string path, long startMs, long endMs, CancellationToken ct)
    {
        if (endMs - startMs < 3_000) return 0;
        var name = EpisodeName.Parse(Path.GetFileName(path));
        string series = EpisodeName.Fold(name.Title);
        Entry entry;
        lock (_gate) entry = Entries.TryGetValue(Key(path), out var e) ? e : new Entry { Path = path, Series = series, Season = name.Season, Episode = name.Episode };
        entry.IntroStartMs = startMs; entry.IntroEndMs = endMs; entry.Source = "Elle";
        Save(entry);
        _reasons.TryRemove(Key(path), out _);
        await WriteChaptersSafeAsync(path, entry.Info, ct);
        if (!name.IsSeries) return 0;
        string seriesDir = Path.Combine(FpDir, EpisodeName.SafeFileName(series));
        string myFp = Path.Combine(seriesDir, EpisodeName.SafeFileName(Path.GetFileNameWithoutExtension(path)) + ".fp");
        var mine = File.Exists(myFp) ? LoadPrints(myFp) : null;
        var reference = mine?.Intro is { } mi ? Slice(mi, startMs, endMs) : null;
        reference ??= await FfmpegTools.FingerprintAsync(path, startMs, endMs, ct);
        if (reference is null || !Directory.Exists(seriesDir)) return 0;
        long len = endMs - startMs;
        int applied = 0;
        foreach (var of in Directory.GetFiles(seriesDir, "*.fp"))
        {
            if (string.Equals(Path.GetFullPath(of), Path.GetFullPath(myFp), StringComparison.OrdinalIgnoreCase)) continue;
            var other = LoadPrints(of);
            if (other?.Intro is null || !File.Exists(other.Value.Path)) continue;
            Entry oe;
            lock (_gate) oe = Entries.TryGetValue(Key(other.Value.Path), out var x) ? x : new Entry { Path = other.Value.Path, Series = series };
            if (oe.Info.HasIntro && oe.Source != "Elle (dizi)") continue; // otomatik bulunanı bozma
            var seg = IntroDetector.Match(reference, other.Value.Intro, minMs: Math.Clamp((long)(len * 0.6), 5_000, 60_000), maxMs: len + 10_000);
            if (seg is null) continue;
            long bStart = Math.Max(0, seg.BStartMs - (seg.AStartMs - reference.StartMs));
            oe.IntroStartMs = bStart; oe.IntroEndMs = bStart + len; oe.Source = "Elle (dizi)";
            Save(oe);
            await WriteChaptersSafeAsync(oe.Path, oe.Info, ct);
            applied++;
        }
        return applied;
    }

    private static AudioFingerprint.Print? Slice(AudioFingerprint.Print p, long fromMs, long toMs)
    {
        long hop = AudioFingerprint.HopMs;
        int i = (int)((fromMs - p.StartMs) / hop), j = (int)((toMs - p.StartMs) / hop);
        if (i < 0 || j > p.Count || j - i < 50) return null;
        return new AudioFingerprint.Print(p.StartMs + i * hop, p.Hashes[i..j], p.Silent[i..j]);
    }

    /// <summary>Giriş bölümün ilk 3 saniyesinde başlıyorsa 0'dan başlat.</summary>
    private static long Snap(long ms) => ms < 3_000 ? 0 : ms;

    private async Task WriteChaptersSafeAsync(string path, SkipInfo info, CancellationToken ct)
    {
        try
        {
            if (!path.EndsWith(".mp4", StringComparison.OrdinalIgnoreCase) && !path.EndsWith(".mkv", StringComparison.OrdinalIgnoreCase)) return;
            if (_playing.ContainsKey(Key(path))) { _pendingChapters[Key(path)] = true; return; }
            long dur = await FfmpegTools.DurationMsAsync(path, ct);
            await FfmpegTools.AddChaptersAsync(path, info.Chapters(dur), dur, ct);
        }
        catch (OperationCanceledException) { throw; }
        catch (Exception ex) { _logger.LogInformation("Bölüm işaretleri yazılamadı: {Type}", ex.GetType().Name); }
    }

    private static void SavePrints(string file, string videoPath, long dur, AudioFingerprint.Print? intro, AudioFingerprint.Print? credits)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(file)!);
            using var w = new BinaryWriter(File.Create(file));
            w.Write(1); w.Write(videoPath); w.Write(dur);
            w.Write(intro is not null); intro?.Write(w);
            w.Write(credits is not null); credits?.Write(w);
        }
        catch { }
    }

    private static (string Path, long Duration, AudioFingerprint.Print? Intro, AudioFingerprint.Print? Credits)? LoadPrints(string file)
    {
        try
        {
            using var r = new BinaryReader(File.OpenRead(file));
            if (r.ReadInt32() != 1) return null;
            string p = r.ReadString(); long d = r.ReadInt64();
            var intro = r.ReadBoolean() ? AudioFingerprint.Print.Read(r) : null;
            var credits = r.ReadBoolean() ? AudioFingerprint.Print.Read(r) : null;
            return (p, d, intro, credits);
        }
        catch { return null; }
    }

    // ---- Topluluk veritabanları ----

    private async Task<SkipInfo?> FindOnlineAsync(string title, int? season, int episode, long durationMs, CancellationToken ct)
    {
        var client = _httpFactory.CreateClient("HighSpeedMediaClient");
        return await AniSkipAsync(client, title, season, episode, durationMs, ct) ?? await SkipDbAsync(client, title, season ?? 1, episode, durationMs, ct);
    }

    private static async Task<JsonDocument?> GetJsonAsync(HttpClient client, string url, CancellationToken ct)
    {
        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        req.Headers.TryAddWithoutValidation("User-Agent", "VideoFetcher/1.9");
        req.Headers.TryAddWithoutValidation("Accept", "application/json");
        using var resp = await client.SendAsync(req, ct);
        if (!resp.IsSuccessStatusCode) return null;
        return JsonDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
    }

    private static string? Str(JsonElement e, string n) => e.ValueKind == JsonValueKind.Object && e.TryGetProperty(n, out var p) && p.ValueKind == JsonValueKind.String ? p.GetString() : null;

    /// <summary>Jikan ile MAL kimliği (ad birebir), ardından AniSkip. 2+. sezonlar MAL'da ayrı kayıt: "Ad Season N" de denenir.</summary>
    private static async Task<SkipInfo?> AniSkipAsync(HttpClient client, string title, int? season, int episode, long durationMs, CancellationToken ct)
    {
        var queries = new List<string>();
        if (season is > 1) { queries.Add($"{title} Season {season}"); queries.Add($"{title} {season}"); }
        queries.Add(title);
        foreach (var q in queries)
        {
            int? mal = await MalIdAsync(client, q, ct);
            if (mal is null) continue;
            string url = $"https://api.aniskip.com/v2/skip-times/{mal}/{episode}?types[]=op&types[]=ed&types[]=recap&types[]=mixed-op&types[]=mixed-ed&episodeLength={durationMs / 1000}";
            using var doc = await GetJsonAsync(client, url, ct);
            if (doc is null || !doc.RootElement.TryGetProperty("found", out var f) || f.ValueKind != JsonValueKind.True) continue;
            var info = new SkipInfo(Source: "AniSkip");
            if (doc.RootElement.TryGetProperty("results", out var results) && results.ValueKind == JsonValueKind.Array)
                foreach (var r in results.EnumerateArray())
                {
                    if (!r.TryGetProperty("interval", out var iv)) continue;
                    long s = (long)(iv.GetProperty("startTime").GetDouble() * 1000), e = (long)(iv.GetProperty("endTime").GetDouble() * 1000);
                    switch (Str(r, "skipType"))
                    {
                        case "op" or "mixed-op" when info.IntroStartMs is null: info = info with { IntroStartMs = s, IntroEndMs = e }; break;
                        case "ed" or "mixed-ed" when info.CreditsStartMs is null: info = info with { CreditsStartMs = s, CreditsEndMs = e }; break;
                        case "recap": info = info with { RecapStartMs = s, RecapEndMs = e }; break;
                    }
                }
            if (info.HasIntro || info.HasCredits) return info;
        }
        return null;
    }

    private static async Task<int?> MalIdAsync(HttpClient client, string q, CancellationToken ct)
    {
        string want = EpisodeName.Fold(q);
        using var doc = await GetJsonAsync(client, $"https://api.jikan.moe/v4/anime?q={Uri.EscapeDataString(q)}&limit=8", ct);
        if (doc is null || !doc.RootElement.TryGetProperty("data", out var data) || data.ValueKind != JsonValueKind.Array) return null;
        foreach (var a in data.EnumerateArray())
        {
            var names = new List<string>();
            if (Str(a, "title") is { } t1) names.Add(t1);
            if (Str(a, "title_english") is { } t2) names.Add(t2);
            if (a.TryGetProperty("titles", out var ts) && ts.ValueKind == JsonValueKind.Array)
                foreach (var t in ts.EnumerateArray()) if (Str(t, "title") is { } tt) names.Add(tt);
            if (a.TryGetProperty("title_synonyms", out var syn) && syn.ValueKind == JsonValueKind.Array)
                foreach (var t in syn.EnumerateArray()) if (t.ValueKind == JsonValueKind.String && t.GetString() is { } st) names.Add(st);
            if (names.Any(n => EpisodeName.Fold(n) == want) && a.TryGetProperty("mal_id", out var id) && id.ValueKind == JsonValueKind.Number)
                return id.GetInt32();
        }
        return null;
    }

    /// <summary>SkipDB: herkese açık okuma (yazma anahtar ister; biz yalnızca okuruz).</summary>
    private async Task<SkipInfo?> SkipDbAsync(HttpClient client, string title, int season, int episode, long durationMs, CancellationToken ct)
    {
        var ids = await _subs.ResolveImdbIdsAsync(client, new EpisodeName(title, season, episode), ct);
        if (ids.Count == 0) return null;
        using var doc = await GetJsonAsync(client, $"https://api.skipdb.tv/api/segments?imdb_id={ids[0]}&season={season}&episode={episode}&duration={durationMs / 1000}", ct);
        if (doc is null || !doc.RootElement.TryGetProperty("segments", out var seg) || seg.ValueKind != JsonValueKind.Object) return null;
        (long, long)? Range(string k)
        {
            if (!seg.TryGetProperty(k, out var x) || x.ValueKind != JsonValueKind.Object) return null;
            if (!x.TryGetProperty("start_ms", out var s) || !x.TryGetProperty("end_ms", out var e) || s.ValueKind != JsonValueKind.Number || e.ValueKind != JsonValueKind.Number) return null;
            long a = s.GetInt64(), b = e.GetInt64();
            return b > a ? (a, b) : null;
        }
        var intro = Range("intro"); var recap = Range("recap"); var credits = Range("credits") ?? Range("outro");
        if (intro is null && credits is null) return null;
        return new SkipInfo(intro?.Item1, intro?.Item2, credits?.Item1, credits?.Item2, recap?.Item1, recap?.Item2, "SkipDB");
    }
}
