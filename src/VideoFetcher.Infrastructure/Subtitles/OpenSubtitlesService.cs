using System.IO.Compression;
using System.Security;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Xml.Linq;
using Microsoft.Extensions.Logging;
using VideoFetcher.Core.Interfaces;
using VideoFetcher.Core.Services;
using VideoFetcher.Infrastructure.Settings;

namespace VideoFetcher.Infrastructure.Subtitles;

public sealed partial class OpenSubtitlesService : ISubtitleService
{
    private const string XmlRpcUrl = "https://api.opensubtitles.org/xml-rpc";
    // TB-7: Önceden başka bir istemcinin ("VLSub 0.11.1") kimliği taklit ediliyordu. OpenSubtitles XML-RPC,
    // kendi adına kayıtlı bir User-Agent ister; bu değer VIDEOFETCHER_OPENSUBTITLES_UA ortam değişkeninden okunur.
    // Tanımlı değilse OpenSubtitles araması atlanır, diğer sağlayıcılar (Stremio, Podnapisi) çalışmaya devam eder.
    private static readonly string? RegisteredUserAgent =
        Environment.GetEnvironmentVariable("VIDEOFETCHER_OPENSUBTITLES_UA") is { Length: > 0 } ua ? ua : null;
    private const string GenericUserAgent = "VideoFetcher/1.9";

    private readonly IHttpClientFactory _httpFactory;
    private readonly ILogger<OpenSubtitlesService> _logger;

    [GeneratedRegex(@"(?i)(?:S(\d{1,2})[\s:._-]*E(\d{1,2})|(\d+)\.\s*sezon\s*(\d+)\.\s*b[oö]l[uü]m|(\d{1,2})x(\d{1,2}))")]
    private static partial Regex SeasonEpisodeRegex();

    [GeneratedRegex(@"(?i)\b(izle|türkçe|altyazılı|dublaj|1080p|720p|4k|full|hd|cinejoy|dizibox|dizilla|hdfilmcehennemi)\b")]
    private static partial Regex NoiseWordsRegex();

    public OpenSubtitlesService(IHttpClientFactory httpFactory, ILogger<OpenSubtitlesService> logger)
    {
        _httpFactory = httpFactory;
        _logger = logger;
    }

    public Task<IReadOnlyList<SubtitleCandidate>> SearchAsync(string rawPageTitle, string languageCode, CancellationToken ct) =>
        SearchAsync(rawPageTitle, languageCode, null, ct);

    /// <summary>
    /// [videoFilePath] verilirse VLSub gibi dosyanın OpenSubtitles karması da gönderilir (videoyla birebir aynı
    /// sürümün altyazısı "✓ birebir" etiketiyle en üstte). Yanlış bölümün altyazısı elenir, WEB-DL sürümleri önde.
    /// </summary>
    public async Task<IReadOnlyList<SubtitleCandidate>> SearchAsync(string rawPageTitle, string languageCode, string? videoFilePath, CancellationToken ct)
    {
        var q = EpisodeName.Parse(rawPageTitle);
        string cleanTitle = q.Title;
        int? season = q.Season, episode = q.Episode;
        if (string.IsNullOrWhiteSpace(cleanTitle)) return [];

        string subLang3 = ToIso639_2(languageCode);
        var client = _httpFactory.CreateClient("HighSpeedMediaClient");
        (string Hash, long Size)? hash = null;
        if (videoFilePath is not null && File.Exists(videoFilePath) && new FileInfo(videoFilePath).Length > 128 * 1024)
        {
            try { hash = (MovieHash(videoFilePath), new FileInfo(videoFilePath).Length); } catch { }
        }

        // Aynı adlı birden çok yapım (ör. "Dexter" / "Dexter: Resurrection"): puanlı ilk iki kimlik denenir.
        var ids = await ResolveImdbIdsAsync(client, q, ct);
        var combined = new List<SubtitleCandidate>();
        foreach (var imdbId in ids.Take(2))
        {
            var vlSubTask = SearchOpenSubtitlesXmlRpcAsync(client, cleanTitle, imdbId, season, episode, subLang3, languageCode, ct);
            var stremioTask = SearchOpenSubtitlesStremioAsync(client, imdbId, season, episode, subLang3, languageCode, hash, ct);
            var subdlTask = SearchSubDlAsync(client, imdbId, q, languageCode, ct);
            var wyzieTask = SearchWyzieAsync(client, imdbId, q, languageCode, ct);
            await Task.WhenAll(vlSubTask, stremioTask, subdlTask, wyzieTask);
            combined.AddRange(await stremioTask);
            combined.AddRange(await vlSubTask);
            combined.AddRange(await subdlTask);
            combined.AddRange(await wyzieTask);
            if (combined.Count > 0) break;
        }
        if (ids.Count == 0)
            combined.AddRange(await SearchOpenSubtitlesXmlRpcAsync(client, cleanTitle, null, season, episode, subLang3, languageCode, ct));
        combined.AddRange(await SearchPodnapisiAsync(client, cleanTitle, season, episode, languageCode, ct));

        var unique = combined
            .Where(x => !string.IsNullOrWhiteSpace(x.DownloadUrlOrFileId))
            .GroupBy(x => x.DownloadUrlOrFileId!, StringComparer.OrdinalIgnoreCase)
            .Select(g => g.First())
            .ToList();
        return Rank(unique, q).Take(25).ToList();
    }

    /// <summary>Adında başka SxxEyy geçenler elenir; doğru bölüm adı geçenler ve birebir eşleşmeler önde.</summary>
    private static IEnumerable<SubtitleCandidate> Rank(List<SubtitleCandidate> list, EpisodeName q)
    {
        var scored = new List<(int Group, int Index, SubtitleCandidate C)>();
        for (int i = 0; i < list.Count; i++)
        {
            var c = list[i];
            int group = c.ReleaseName.Contains("✓ birebir") ? 0 : 2;
            if (q.Episode is not null)
            {
                var n = EpisodeName.Parse(c.ReleaseName);
                if (n.Episode is not null)
                {
                    if (n.Episode != q.Episode || (n.Season is not null && q.Season is not null && n.Season != q.Season)) continue;
                    if (group > 1) group = 1;
                }
            }
            scored.Add((group, i, c));
        }
        return scored.OrderBy(x => x.Group).ThenBy(x => x.Index).Select(x => x.C);
    }

    private static string ToIso639_2(string languageCode) => languageCode.ToLowerInvariant() switch
    {
        "tr" => "tur", "en" => "eng", "de" => "ger", "fr" => "fre", "es" => "spa", "ar" => "ara", "ru" => "rus", _ => "eng"
    };

    /// <summary>
    /// IMDb öneri listesinden en uygun 1–2 kimlik: adı birebir tutan, türü uyan (bölüm varsa dizi) ve yılı tutan
    /// puan alır (eskiden ilk sonuç alınıyordu: "Dexter" için "Dexter: Resurrection"). Olmazsa Cinemeta, TVmaze.
    /// </summary>
    public async Task<IReadOnlyList<string>> ResolveImdbIdsAsync(HttpClient client, EpisodeName q, CancellationToken ct)
    {
        string norm = EpisodeName.Fold(q.Title);
        var scored = new List<(int Score, string Id)>();
        try
        {
            string slug = Regex.Replace(q.Title.ToLowerInvariant(), @"[^a-z0-9\s]", "").Trim();
            if (!string.IsNullOrWhiteSpace(slug))
            {
                string url = $"https://v3.sg.media-imdb.com/suggestion/{slug[0]}/{Uri.EscapeDataString(slug)}.json";
                using var resp = await client.GetAsync(url, ct);
                if (resp.IsSuccessStatusCode)
                {
                    using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
                    if (doc.RootElement.TryGetProperty("d", out var arr) && arr.ValueKind == JsonValueKind.Array)
                    {
                        int i = 0;
                        foreach (var item in arr.EnumerateArray())
                        {
                            int index = i++;
                            string? id = Str(item, "id");
                            if (id is null || !id.StartsWith("tt", StringComparison.Ordinal)) continue;
                            string l = EpisodeName.Fold(Str(item, "l") ?? "");
                            string qid = Str(item, "qid") ?? "";
                            int? y = item.TryGetProperty("y", out var yp) && yp.ValueKind == JsonValueKind.Number ? yp.GetInt32() : null;
                            int sc = 10 - index;
                            if (l == norm || TrimThe(l) == TrimThe(norm)) sc += 30;
                            else if (l.Contains(norm) || norm.Contains(l)) sc += 10;
                            bool series = qid.StartsWith("tv", StringComparison.Ordinal) && qid != "tvMovie";
                            if (q.Episode is not null) sc += series ? 20 : -40;
                            else if (!series) sc += 10;
                            if (q.Year is { } qy && y is { } yy) sc += yy == qy ? 25 : Math.Abs(yy - qy) <= 1 ? 10 : -15;
                            scored.Add((sc, id));
                        }
                    }
                }
            }
        }
        catch (OperationCanceledException) { throw; }
        catch { }
        var best = scored.OrderByDescending(x => x.Score).Select(x => x.Id).Distinct().Take(2).ToList();
        if (best.Count > 0) return best;

        try
        {
            string type = q.Episode is not null ? "series" : "movie";
            using var resp = await client.GetAsync($"https://v3-cinemeta.strem.io/catalog/{type}/top/search={Uri.EscapeDataString(q.Title)}.json", ct);
            if (resp.IsSuccessStatusCode)
            {
                using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
                if (doc.RootElement.TryGetProperty("metas", out var metas) && metas.ValueKind == JsonValueKind.Array)
                {
                    var list = new List<(int, string)>();
                    foreach (var m in metas.EnumerateArray())
                    {
                        string? id = Str(m, "imdb_id") ?? Str(m, "id");
                        if (id is null || !id.StartsWith("tt", StringComparison.Ordinal)) continue;
                        list.Add((EpisodeName.Fold(Str(m, "name") ?? "") == norm ? 0 : 1, id));
                    }
                    var ids = list.OrderBy(x => x.Item1).Select(x => x.Item2).Distinct().Take(2).ToList();
                    if (ids.Count > 0) return ids;
                }
            }
        }
        catch (OperationCanceledException) { throw; }
        catch { }

        try
        {
            using var resp = await client.GetAsync($"https://api.tvmaze.com/singlesearch/shows?q={Uri.EscapeDataString(q.Title)}", ct);
            if (resp.IsSuccessStatusCode)
            {
                using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
                if (doc.RootElement.TryGetProperty("externals", out var ext) && ext.TryGetProperty("imdb", out var imdb) && imdb.GetString() is { } id && id.StartsWith("tt"))
                    return [id];
            }
        }
        catch (OperationCanceledException) { throw; }
        catch { }
        return [];
    }

    private static string TrimThe(string s) => s.StartsWith("the ", StringComparison.Ordinal) ? s[4..] : s;

    private static string? Str(JsonElement e, string name) =>
        e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.String ? p.GetString() : null;

    [GeneratedRegex(@"(?i)(?<![a-z])(web[ .-]?(dl|rip)?|nf|amzn|dsnp|hmax|atvp|hulu|max)(?![a-z])")]
    private static partial Regex WebReleaseRegex();

    /// <summary>SubDL (Subscene arşivini de içerir; geniş Türkçe kapsamı). Kullanıcının kendi anahtarıyla.</summary>
    private static async Task<IReadOnlyList<SubtitleCandidate>> SearchSubDlAsync(HttpClient client, string imdbId, EpisodeName q, string lang, CancellationToken ct)
    {
        string key = AppSettings.Current.SubdlKey.Trim();
        if (key.Length == 0) return [];
        try
        {
            string url = $"https://api.subdl.com/api/v1/subtitles?api_key={Uri.EscapeDataString(key)}&imdb_id={imdbId}&languages={lang.ToUpperInvariant()}&subs_per_page=30";
            url += q.Episode is not null ? $"&type=tv&season_number={q.Season ?? 1}&episode_number={q.Episode}" : "&type=movie";
            using var resp = await client.GetAsync(url, ct);
            if (!resp.IsSuccessStatusCode) return [];
            using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
            if (!doc.RootElement.TryGetProperty("subtitles", out var subs) || subs.ValueKind != JsonValueKind.Array) return [];
            string tag = q.Episode is not null ? $"#ep=S{q.Season ?? 1:00}E{q.Episode:00}" : "";
            var list = new List<SubtitleCandidate>();
            foreach (var e in subs.EnumerateArray())
            {
                string? path = Str(e, "url");
                if (path is null) continue;
                int? ep = e.TryGetProperty("episode", out var epp) && epp.ValueKind == JsonValueKind.Number ? epp.GetInt32() : null;
                bool full = e.TryGetProperty("full_season", out var fs) && fs.ValueKind == JsonValueKind.True;
                if (q.Episode is not null && ep is not null && ep != 0 && ep != q.Episode && !full) continue;
                string name = Str(e, "release_name") is { Length: > 0 } r ? r : q.Title;
                list.Add(new SubtitleCandidate(path, lang, name, 300, "SubDL", "https://dl.subdl.com" + (path.StartsWith('/') ? path : "/" + path) + tag));
                if (list.Count >= 10) break;
            }
            return list;
        }
        catch (OperationCanceledException) { throw; }
        catch { return []; }
    }

    /// <summary>Wyzie Subs (OpenSubtitles, SubDL, Podnapisi… toplayıcısı). Kullanıcının kendi ücretsiz anahtarıyla.</summary>
    private static async Task<IReadOnlyList<SubtitleCandidate>> SearchWyzieAsync(HttpClient client, string imdbId, EpisodeName q, string lang, CancellationToken ct)
    {
        string key = AppSettings.Current.WyzieKey.Trim();
        if (key.Length == 0) return [];
        try
        {
            string url = $"https://sub.wyzie.io/search?id={imdbId}&language={lang}&format=srt&key={Uri.EscapeDataString(key)}";
            if (q.Episode is not null) url += $"&season={q.Season ?? 1}&episode={q.Episode}";
            using var resp = await client.GetAsync(url, ct);
            if (!resp.IsSuccessStatusCode) return [];
            using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
            if (doc.RootElement.ValueKind != JsonValueKind.Array) return [];
            var list = new List<SubtitleCandidate>();
            foreach (var e in doc.RootElement.EnumerateArray())
            {
                string? u = Str(e, "url");
                if (u is null) continue;
                string rel = Str(e, "release") ?? Str(e, "fileName") ?? q.Title;
                string src = Str(e, "source") ?? "";
                list.Add(new SubtitleCandidate(Str(e, "id") ?? u, lang, rel, 250, src.Length > 0 ? $"Wyzie/{src}" : "Wyzie", u));
                if (list.Count >= 10) break;
            }
            return list;
        }
        catch (OperationCanceledException) { throw; }
        catch { return []; }
    }

    private async Task<IReadOnlyList<SubtitleCandidate>> SearchOpenSubtitlesXmlRpcAsync(
        HttpClient client, string cleanTitle, string? imdbId, int? season, int? episode, string subLang, string languageCode, CancellationToken ct)
    {
        try
        {
            if (RegisteredUserAgent is null)
            {
                _logger.LogInformation("OpenSubtitles XML-RPC atlandı: kayıtlı User-Agent tanımlı değil (VIDEOFETCHER_OPENSUBTITLES_UA).");
                return [];
            }
            string? token = await LoginAnonymousAsync(client, ct);
            if (string.IsNullOrEmpty(token)) return [];

            // Önce IMDb ID varsa onunla, yoksa başlık ile ara
            if (!string.IsNullOrWhiteSpace(imdbId))
            {
                string imdbNum = imdbId.TrimStart('t', 'T');
                var byImdb = await QueryXmlRpcAsync(client, token, null, imdbNum, season, episode, subLang, languageCode, ct);
                if (byImdb.Count > 0) return byImdb;
            }

            var byQuery = await QueryXmlRpcAsync(client, token, cleanTitle, null, season, episode, subLang, languageCode, ct);
            if (byQuery.Count > 0) return byQuery;

            // Sezon/Bölüm filtresi boş dönerse SxxExx birleşik sorgu dene
            if (season.HasValue && episode.HasValue)
                return await QueryXmlRpcAsync(client, token, $"{cleanTitle} S{season.Value:D2}E{episode.Value:D2}", null, null, null, subLang, languageCode, ct);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "OpenSubtitles XML-RPC altyazı arama hatası");
        }
        return [];
    }

    private static async Task<IReadOnlyList<SubtitleCandidate>> QueryXmlRpcAsync(
        HttpClient client, string token, string? query, string? imdbNumeric, int? season, int? episode, string subLang, string languageCode, CancellationToken ct)
    {
        string queryXml = !string.IsNullOrWhiteSpace(query)
            ? $"<member><name>query</name><value><string>{SecurityElement.Escape(query)}</string></value></member>"
            : $"<member><name>imdbid</name><value><string>{SecurityElement.Escape(imdbNumeric)}</string></value></member>";
        string seasonXml = season.HasValue ? $"<member><name>season</name><value><string>{season.Value}</string></value></member>" : "";
        string episodeXml = episode.HasValue ? $"<member><name>episode</name><value><string>{episode.Value}</string></value></member>" : "";

        string searchXml = $"""
            <?xml version="1.0"?>
            <methodCall>
              <methodName>SearchSubtitles</methodName>
              <params>
                <param><value><string>{SecurityElement.Escape(token)}</string></value></param>
                <param><value><array><data><value><struct>
                  <member><name>sublanguageid</name><value><string>{subLang}</string></value></member>
                  {queryXml}
                  {seasonXml}
                  {episodeXml}
                </struct></value></data></array></value></param>
              </params>
            </methodCall>
            """;

        using var req = new HttpRequestMessage(HttpMethod.Post, XmlRpcUrl) { Content = new StringContent(searchXml, Encoding.UTF8, "text/xml") };
        req.Headers.TryAddWithoutValidation("User-Agent", RegisteredUserAgent ?? GenericUserAgent);
        using var resp = await client.SendAsync(req, ct);
        if (!resp.IsSuccessStatusCode) return [];

        var doc = XDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
        var list = new List<SubtitleCandidate>();
        foreach (var structEl in doc.Descendants("struct"))
        {
            var fields = structEl.Elements("member")
                .Where(m => m.Element("name") is not null)
                .ToDictionary(m => m.Element("name")!.Value, m => m.Element("value")?.Value ?? "", StringComparer.OrdinalIgnoreCase);

            if (!fields.TryGetValue("SubDownloadLink", out var dlLink) || string.IsNullOrWhiteSpace(dlLink)) continue;
            string fmt = fields.GetValueOrDefault("SubFormat", "srt");
            if (!fmt.Equals("srt", StringComparison.OrdinalIgnoreCase) && !fmt.Equals("vtt", StringComparison.OrdinalIgnoreCase) && !fmt.Equals("ass", StringComparison.OrdinalIgnoreCase)) continue;

            string id = fields.GetValueOrDefault("IDSubtitleFile", Guid.NewGuid().ToString("N"));
            string fileName = fields.GetValueOrDefault("SubFileName", query ?? "subtitle");
            int.TryParse(fields.GetValueOrDefault("SubDownloadsCnt", "0"), out int dlCount);
            list.Add(new SubtitleCandidate(id, languageCode, fileName, dlCount, "OpenSubtitles", dlLink));
        }
        return list;
    }

    /// <summary>
    /// OpenSubtitles v3 (Stremio). Karma eşleşmeleri önde; karma listesi başka dillerde sonuç verse de normal liste
    /// her zaman sorgulanır (eskiden Türkçe liste bu yüzden atlanabiliyordu). Sürüm adı (dosya adı) gösterilir.
    /// </summary>
    private static async Task<IReadOnlyList<SubtitleCandidate>> SearchOpenSubtitlesStremioAsync(
        HttpClient client, string? imdbId, int? season, int? episode, string subLang3, string languageCode, (string Hash, long Size)? hash, CancellationToken ct)
    {
        if (string.IsNullOrWhiteSpace(imdbId)) return [];
        string path = (season.HasValue && episode.HasValue) ? $"series/{imdbId}:{season.Value}:{episode.Value}" : $"movie/{imdbId}";

        async Task<List<JsonElement>> Fetch(string url)
        {
            try
            {
                using var resp = await client.GetAsync(url, ct);
                if (!resp.IsSuccessStatusCode) return [];
                var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
                if (!doc.RootElement.TryGetProperty("subtitles", out var subs) || subs.ValueKind != JsonValueKind.Array) return [];
                return subs.EnumerateArray().Where(e =>
                {
                    string lang = Str(e, "lang") ?? "";
                    return lang.Equals(subLang3, StringComparison.OrdinalIgnoreCase) || lang.Equals(languageCode, StringComparison.OrdinalIgnoreCase);
                }).Select(e => e.Clone()).ToList();
            }
            catch (OperationCanceledException) { throw; }
            catch { return []; }
        }

        var byHash = hash is { } h ? await Fetch($"https://opensubtitles-v3.strem.io/subtitles/{path}/videoHash={h.Hash}&videoSize={h.Size}.json") : new List<JsonElement>();
        var all = await Fetch($"https://opensubtitles-v3.strem.io/subtitles/{path}.json");
        var hashIds = byHash.Select(e => IdOf(e)).Where(x => x is not null).ToHashSet();
        var rest = all.Where(e => !hashIds.Contains(IdOf(e)))
            .OrderBy(e => WebReleaseRegex().IsMatch(((Str(e, "subtitleFileName") ?? "") + " " + (Str(e, "releaseFormat") ?? "")).ToLowerInvariant()) ? 0 : 1)
            .ToList();

        var list = new List<SubtitleCandidate>();
        int rank = 500;
        foreach (var e in byHash.Concat(rest))
        {
            string? dlUrl = Str(e, "url");
            if (string.IsNullOrWhiteSpace(dlUrl)) continue;
            string file = Str(e, "subtitleFileName") is { Length: > 0 } f ? Path.GetFileNameWithoutExtension(f)
                : Str(e, "movieReleaseName") is { Length: > 0 } r ? r
                : imdbId + (episode.HasValue ? $" S{season ?? 1:00}E{episode:00}" : "");
            bool exact = hashIds.Contains(IdOf(e));
            list.Add(new SubtitleCandidate(IdOf(e) ?? Guid.NewGuid().ToString("N"), languageCode, (exact ? "✓ birebir · " : "") + file, rank--, "OpenSubtitles", dlUrl));
            if (list.Count >= 15) break;
        }
        return list;
    }

    private static string? IdOf(JsonElement e) => e.TryGetProperty("id", out var p) ? (p.ValueKind == JsonValueKind.String ? p.GetString() : p.ToString()) : null;

    /// <summary>OpenSubtitles karması: dosya boyutu + ilk ve son 64 KB'ın 64 bitlik küçük-sonlu toplamı (VLSub ile aynı).</summary>
    public static string MovieHash(string path)
    {
        const int chunk = 65536;
        using var fs = File.OpenRead(path);
        long len = fs.Length;
        ulong h = (ulong)len;
        var buf = new byte[chunk];
        void Sum(long from)
        {
            fs.Seek(from, SeekOrigin.Begin);
            int n = (int)Math.Min(chunk, len - from), read = 0;
            while (read < n) { int r = fs.Read(buf, read, n - read); if (r <= 0) break; read += r; }
            for (int i = 0; i + 8 <= read; i += 8) h = unchecked(h + BitConverter.ToUInt64(buf, i));
        }
        Sum(0);
        Sum(Math.Max(0, len - chunk));
        return h.ToString("x16");
    }

    private static async Task<IReadOnlyList<SubtitleCandidate>> SearchPodnapisiAsync(
        HttpClient client, string cleanTitle, int? season, int? episode, string languageCode, CancellationToken ct)
    {
        try
        {
            string url = $"https://www.podnapisi.net/subtitles/search/old?sXML=1&sK={Uri.EscapeDataString(cleanTitle)}&sL={Uri.EscapeDataString(languageCode)}";
            if (season.HasValue) url += $"&sTS={season.Value}";
            if (episode.HasValue) url += $"&sTE={episode.Value}";

            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.TryAddWithoutValidation("User-Agent", "VideoFetcher/1.1");
            using var resp = await client.SendAsync(req, ct);
            if (!resp.IsSuccessStatusCode) return [];

            var doc = XDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
            var list = new List<SubtitleCandidate>();
            foreach (var sub in doc.Descendants("subtitle").Take(10))
            {
                string pid = sub.Element("pid")?.Value ?? "";
                string release = sub.Element("release")?.Value ?? sub.Element("title")?.Value ?? cleanTitle;
                int.TryParse(sub.Element("downloads")?.Value ?? "0", out int dlCount);
                if (string.IsNullOrWhiteSpace(pid)) continue;
                string dlUrl = $"https://www.podnapisi.net/subtitles/{pid}/download";
                list.Add(new SubtitleCandidate(pid, languageCode, release, dlCount, "Podnapisi", dlUrl));
            }
            return list;
        }
        catch { return []; }
    }

    private static async Task<string?> LoginAnonymousAsync(HttpClient client, CancellationToken ct)
    {
        string agent = SecurityElement.Escape(RegisteredUserAgent ?? GenericUserAgent) ?? "";
        string loginXml = $"""
            <?xml version="1.0"?>
            <methodCall>
              <methodName>LogIn</methodName>
              <params>
                <param><value><string></string></value></param>
                <param><value><string></string></value></param>
                <param><value><string>en</string></value></param>
                <param><value><string>{agent}</string></value></param>
              </params>
            </methodCall>
            """;

        using var req = new HttpRequestMessage(HttpMethod.Post, XmlRpcUrl) { Content = new StringContent(loginXml, Encoding.UTF8, "text/xml") };
        req.Headers.TryAddWithoutValidation("User-Agent", RegisteredUserAgent ?? GenericUserAgent);
        using var resp = await client.SendAsync(req, ct);
        if (!resp.IsSuccessStatusCode) return null;

        var doc = XDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
        var tokenMember = doc.Descendants("member").FirstOrDefault(m => m.Element("name")?.Value == "token");
        return tokenMember?.Element("value")?.Value;
    }

    public async Task<string> DownloadToSrtAsync(SubtitleCandidate candidate, string destinationPath, CancellationToken ct)
    {
        if (!string.IsNullOrWhiteSpace(candidate.InlineContent))
        {
            await File.WriteAllTextAsync(destinationPath, candidate.InlineContent, new UTF8Encoding(false), ct);
            return destinationPath;
        }

        var client = _httpFactory.CreateClient("HighSpeedMediaClient");
        if (string.IsNullOrWhiteSpace(candidate.DownloadUrlOrFileId))
            throw new InvalidOperationException("Altyazı indirme bağlantısı boş.");

        // "#ep=S01E03": sezon paketindeki (zip) doğru bölüm dosyası seçilsin.
        string url = candidate.DownloadUrlOrFileId;
        EpisodeName? want = null;
        int hashAt = url.IndexOf("#ep=", StringComparison.Ordinal);
        if (hashAt >= 0) { want = EpisodeName.Parse("x " + url[(hashAt + 4)..]); url = url[..hashAt]; }

        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        req.Headers.TryAddWithoutValidation("User-Agent", RegisteredUserAgent ?? GenericUserAgent);
        using var resp = await client.SendAsync(req, ct);
        resp.EnsureSuccessStatusCode();

        byte[] bytes = await resp.Content.ReadAsByteArrayAsync(ct);
        byte[] raw;
        if (url.EndsWith(".gz", StringComparison.OrdinalIgnoreCase) || (bytes.Length >= 2 && bytes[0] == 0x1F && bytes[1] == 0x8B))
        {
            using var ms = new MemoryStream(bytes);
            using var gz = new GZipStream(ms, CompressionMode.Decompress);
            using var outMs = new MemoryStream();
            await gz.CopyToAsync(outMs, ct);
            raw = outMs.ToArray();
        }
        else if (bytes.Length >= 2 && bytes[0] == 0x50 && bytes[1] == 0x4B) // ZIP arşivi (Podnapisi, SubDL…)
        {
            using var ms = new MemoryStream(bytes);
            using var zip = new ZipArchive(ms, ZipArchiveMode.Read);
            static bool IsSub(ZipArchiveEntry e) => e.Name.EndsWith(".srt", StringComparison.OrdinalIgnoreCase) || e.Name.EndsWith(".vtt", StringComparison.OrdinalIgnoreCase) || e.Name.EndsWith(".ass", StringComparison.OrdinalIgnoreCase);
            ZipArchiveEntry? entry = null;
            if (want?.Episode is not null)
                entry = zip.Entries.Where(IsSub).FirstOrDefault(e =>
                {
                    var n = EpisodeName.Parse(e.Name);
                    return n.Episode == want.Episode && (n.Season is null || want.Season is null || n.Season == want.Season);
                });
            entry ??= zip.Entries.FirstOrDefault(e => IsSub(e) && (want?.Episode is null || EpisodeName.Parse(e.Name).Episode is null))
                      ?? zip.Entries.FirstOrDefault(IsSub) ?? zip.Entries.FirstOrDefault();
            if (entry is null) throw new InvalidOperationException("Altyazı ZIP arşivi boş.");
            using var es = entry.Open();
            using var outMs = new MemoryStream();
            await es.CopyToAsync(outMs, ct);
            raw = outMs.ToArray();
        }
        else raw = bytes;

        // Türkçe altyazılarda sık görülen Windows-1254 kodlaması UTF-8'e çevrilir (bozuk ğ/ş/ı olmasın).
        string text = SubtitleText.Decode(raw, candidate.Language);
        await File.WriteAllTextAsync(destinationPath, text, new UTF8Encoding(false), ct);
        return destinationPath;
    }

}
