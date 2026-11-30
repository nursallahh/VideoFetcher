using System.Text.RegularExpressions;
using VideoFetcher.Core.Interfaces;
using VideoFetcher.Core.Services;

namespace VideoFetcher.Infrastructure.Subtitles;

/// <summary>
/// Sitenin oynatıcısı altyazıyı yalnızca seçilince yüklüyorsa (ör. diziyou) ağda istek görünmez. Akış adresinin
/// yanındaki yaygın yollar denenir: "/episodes/123/play.m3u8" → "/subtitles/123/tr.vtt", "/episodes/123/tr.vtt"…
/// Yalnızca akışla aynı sunucuya, sayfa başlıklarıyla ve en çok <see cref="Max"/> istekle gider; bulunan dosyanın
/// gerçekten altyazı olduğu ve dili metinden doğrulanır.
/// </summary>
public static partial class SubtitleGuesser
{
    public const int Max = 40;

    private static readonly Dictionary<string, string[]> Names = new()
    {
        ["tr"] = ["tr", "tur", "turkish", "turkce", "Turkish", "TR"],
        ["en"] = ["en", "eng", "english", "English", "EN"],
    };

    private static readonly HashSet<string> GenericStems = new(StringComparer.OrdinalIgnoreCase)
        { "index", "master", "play", "playlist", "manifest", "video", "stream", "chunklist", "prog_index", "main" };

    [GeneratedRegex(@"(?i)/(episodes?|videos?|movies?|films?|hls|streams?|media|vod|play|series|dizi|bolum)/")]
    private static partial Regex VideoSegmentRegex();

    [GeneratedRegex(@"(?i)^(\d{3,4}p?|hd|sd|fhd|uhd|high|low|med|medium|video|v\d)$")]
    private static partial Regex QualityDirRegex();

    public static List<string> Candidates(string streamUrl, string lang)
    {
        if (!Uri.TryCreate(streamUrl, UriKind.Absolute, out var u) || (u.Scheme != "http" && u.Scheme != "https")) return [];
        string origin = u.GetLeftPart(UriPartial.Authority);
        string path = u.AbsolutePath;
        int slash = path.LastIndexOf('/');
        string dir0 = slash > 0 ? path[..slash] : "";
        string file = path[(slash + 1)..];
        string stem = Path.GetFileNameWithoutExtension(file);
        string? usefulStem = stem.Length > 0 && !GenericStems.Contains(stem) ? stem : null;

        var dirs = new List<string>();
        if (dir0.Length > 0) dirs.Add(dir0);
        string last = dir0[(dir0.LastIndexOf('/') + 1)..];
        if (QualityDirRegex().IsMatch(last))
        {
            string up = dir0[..Math.Max(0, dir0.LastIndexOf('/'))];
            if (up.Length > 0) dirs.Add(up);
        }
        var swaps = new List<string>();
        foreach (var d in dirs.ToList())
            foreach (Match m in VideoSegmentRegex().Matches(d + "/"))
                foreach (var rep in new[] { "subtitles", "subs", "subtitle", "altyazi" })
                    swaps.Add(((d + "/").Remove(m.Index, m.Length).Insert(m.Index, "/" + rep + "/")).TrimEnd('/'));

        string[] names = Names.TryGetValue(lang, out var n) ? n : new[] { lang };
        var outList = new List<string>();
        void Add(string p) { string full = origin + p; if (!outList.Contains(full)) outList.Add(full); }

        foreach (var d in swaps) foreach (var nm in names.Take(3)) Add($"{d}/{nm}.vtt");
        foreach (var d in dirs) foreach (var nm in names.Take(3)) { Add($"{d}/{nm}.vtt"); Add($"{d}/{nm}.srt"); }
        if (usefulStem is not null && dirs.Count > 0)
            foreach (var nm in names.Take(3)) { Add($"{dirs[0]}/{usefulStem}_{nm}.vtt"); Add($"{dirs[0]}/{usefulStem}.{nm}.vtt"); Add($"{dirs[0]}/{usefulStem}-{nm}.vtt"); }
        if (dirs.Count > 0)
            foreach (var sub in new[] { "subtitles", "subs" }) foreach (var nm in names.Take(2)) { Add($"{dirs[0]}/{sub}/{nm}.vtt"); Add($"{dirs[0]}/{sub}/{nm}.srt"); }
        foreach (var d in swaps) foreach (var nm in names.Take(2)) Add($"{d}/{nm}.srt");
        return outList.Take(Max).ToList();
    }

    /// <summary>[lang] için doğrulanmış ilk altyazı (metni InlineContent'te); yoksa null.</summary>
    public static async Task<SubtitleCandidate?> FindAsync(HttpClient client, string streamUrl, IReadOnlyDictionary<string, string> headers, string lang, CancellationToken ct)
    {
        var urls = Candidates(streamUrl, lang);
        if (urls.Count == 0) return null;
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(15));
        using var gate = new SemaphoreSlim(8);
        var tasks = urls.Select(async url =>
        {
            await gate.WaitAsync(cts.Token);
            try
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, url);
                foreach (var kv in headers) req.Headers.TryAddWithoutValidation(kv.Key, kv.Value);
                using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token);
                if (!resp.IsSuccessStatusCode) return (string?)null;
                if (resp.Content.Headers.ContentLength is > 4 * 1024 * 1024) return null;
                var bytes = await resp.Content.ReadAsByteArrayAsync(cts.Token);
                string text = SubtitleText.Decode(bytes, lang);
                if (!SubtitleText.LooksLikeSubtitle(text) || SubtitleText.LooksLikeThumbnails(text)) return null;
                var cues = SubtitleText.Parse(text);
                if (cues.Count < 3) return null;
                var detected = SubtitleText.DetectCues(cues);
                if (detected is not null && detected != lang) return null;
                return text;
            }
            catch { return null; }
            finally { gate.Release(); }
        }).ToList();

        // Sıra korunur: en olası aday önde.
        for (int i = 0; i < tasks.Count; i++)
        {
            string? text;
            try { text = await tasks[i]; } catch { text = null; }
            if (text is not null)
            {
                cts.Cancel();
                return new SubtitleCandidate(Guid.NewGuid().ToString("N")[..8], lang, $"Sitenin altyazısı ({SubtitleText.LangName(lang)})", 999998, "Siteİçi", urls[i], text);
            }
        }
        return null;
    }
}
