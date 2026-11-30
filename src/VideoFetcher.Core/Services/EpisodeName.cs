using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace VideoFetcher.Core.Services;

/// <summary>
/// Sayfa başlığı ya da dosya adından dizi/film adı, sezon, bölüm, yıl (Android MediaNamer karşılığı).
/// "Dexter 1. Sezon 3. Bölüm izle | Site" → Dexter, 1, 3. "Dexter - S01E03 [1080p]" → aynısı.
/// </summary>
public sealed record EpisodeName(string Title, int? Season, int? Episode, int? Year = null)
{
    public bool IsSeries => Episode is not null;

    /// <summary>"Dexter - S01E03" / "Film (2010)".</summary>
    public string Display() => IsSeries
        ? $"{Title} - S{Season ?? 1:00}E{Episode:00}"
        : Title + (Year is { } y ? $" ({y})" : "");

    /// <summary>Diziler için "Dexter\Sezon 01".</summary>
    public string? Folder() => IsSeries ? Path.Combine(SafeFileName(Title), $"Sezon {Season ?? 1:00}") : null;

    public static EpisodeName Parse(string raw)
    {
        string s = Path.GetFileName(raw ?? "");
        s = Regex.Replace(s, @"(?i)\.(mp4|m4v|mkv|webm|ts|mov|avi)$", "");
        s = s.Split('|', '–', '—')[0];
        int? season = null, episode = null;
        var m = EpisodeRegexes.SeRegex().Match(s);
        if (m.Success)
        {
            string g(int i) => m.Groups[i].Success ? m.Groups[i].Value : "";
            season = int.Parse(First(g(1), g(3), g(5), g(7)), CultureInfo.InvariantCulture);
            episode = int.Parse(First(g(2), g(4), g(6), g(8)), CultureInfo.InvariantCulture);
            s = s[..m.Index];
        }
        else
        {
            var e = EpisodeRegexes.EpOnlyRegex().Match(s);
            if (e.Success)
            {
                string v = First(e.Groups[1].Value, e.Groups[2].Value, e.Groups[3].Value);
                episode = int.Parse(v, CultureInfo.InvariantCulture); season = 1;
                s = s[..e.Index];
            }
        }
        // " - " sonrası (site adı, bölüm adı) atılır; sezon/bölüm bundan ÖNCE alındı.
        var dash = s.Split(" - ").FirstOrDefault(p => !string.IsNullOrWhiteSpace(p));
        if (dash is not null) s = dash;
        int? year = null;
        var y = EpisodeRegexes.YearRegex().Match(s);
        if (y.Success) { year = int.Parse(y.Value, CultureInfo.InvariantCulture); s = s.Remove(y.Index, y.Length); }
        s = Regex.Replace(s, @"\[[^\]]*\]|\([^)]*\)", " ");
        s = EpisodeRegexes.NoiseRegex().Replace(s, " ");
        s = Regex.Replace(s, @"[_.]+", " ");
        s = Regex.Replace(s, @"[^\p{L}\p{N}'&:! ]", " ");
        s = Regex.Replace(s, @"\s+", " ").Trim(' ', ':', '-');
        return new EpisodeName(s, season, episode, year);
    }

    private static string First(params string[] v) => v.FirstOrDefault(x => !string.IsNullOrEmpty(x)) ?? "0";

    /// <summary>Karşılaştırma için: küçük harf (Türkçe), aksansız, tek boşluk.</summary>
    public static string Fold(string s)
    {
        string lower = s.ToLower(new CultureInfo("tr-TR"));
        var sb = new StringBuilder();
        foreach (char c in lower.Normalize(NormalizationForm.FormD))
        {
            if (CharUnicodeInfo.GetUnicodeCategory(c) == UnicodeCategory.NonSpacingMark) continue;
            sb.Append(c switch { 'ı' => 'i', _ => char.IsLetterOrDigit(c) ? c : ' ' });
        }
        return Regex.Replace(sb.ToString(), @"\s+", " ").Trim();
    }

    public static string SafeFileName(string name)
    {
        string s = string.Join("_", name.Split(Path.GetInvalidFileNameChars())).Trim().TrimEnd('.');
        return string.IsNullOrWhiteSpace(s) ? "video" : (s.Length > 120 ? s[..120] : s);
    }
}

internal static partial class EpisodeRegexes
{
    [GeneratedRegex(@"(?i)S(\d{1,2})[\s:._-]*E(\d{1,4})|(\d{1,2})\.\s*sezon\s*(\d{1,4})\.\s*b[oö]l[uü]m|(\d{1,2})x(\d{1,4})|season[-_ ]?(\d{1,2})[-_ ]+episode[-_ ]?(\d{1,4})")]
    internal static partial Regex SeRegex();

    [GeneratedRegex(@"(?i)(\d{1,4})\.\s*b[oö]l[uü]m|b[oö]l[uü]m[-_ ]?(\d{1,4})|episode[-_ ]?(\d{1,4})")]
    internal static partial Regex EpOnlyRegex();

    [GeneratedRegex(@"(?<!\d)(19[3-9]\d|20[0-4]\d)(?!\d)")]
    internal static partial Regex YearRegex();

    [GeneratedRegex(@"(?i)(?<![\p{L}\p{N}])([iİ]zle|watch|türkçe|altyazılı|altyazili|altyazi|dublaj|1080p|720p|480p|2160p|4k|full|hd|online|tek parça|ücretsiz|free|dizi|film)(?![\p{L}\p{N}])")]
    internal static partial Regex NoiseRegex();
}
