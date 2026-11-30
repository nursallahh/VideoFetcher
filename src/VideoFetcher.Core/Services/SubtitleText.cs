using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace VideoFetcher.Core.Services;

/// <summary>Bir altyazı satırı (ms).</summary>
public sealed record SubtitleCue(long StartMs, long EndMs, string Text);

/// <summary>
/// SRT / WebVTT okuma-yazma, dil tespiti ve kodlama çözme (Android sürümündeki Subtitles + SubtitleLang karşılığı).
/// </summary>
public static partial class SubtitleText
{
    [GeneratedRegex(@"((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})")]
    private static partial Regex TimeRegex();

    [GeneratedRegex(@"^﻿?\s*\d+\s*\r?\n\s*\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}\s*-->")]
    private static partial Regex SrtStartRegex();

    [GeneratedRegex(@"[^\p{L}']+")]
    private static partial Regex WordSplitRegex();

    [GeneratedRegex(@"<[^>]+>")]
    private static partial Regex TagRegex();

    public static long ParseTime(string s)
    {
        var parts = s.Replace(',', '.').Split(':');
        string h = "0", m, sec;
        if (parts.Length == 3) { h = parts[0]; m = parts[1]; sec = parts[2]; }
        else { m = parts[0]; sec = parts[1]; }
        var sp = sec.Split('.');
        long ms = sp.Length > 1 ? long.Parse(sp[1].PadRight(3, '0')[..3], CultureInfo.InvariantCulture) : 0;
        return long.Parse(h, CultureInfo.InvariantCulture) * 3_600_000 + long.Parse(m, CultureInfo.InvariantCulture) * 60_000
               + long.Parse(sp[0], CultureInfo.InvariantCulture) * 1000 + ms;
    }

    /// <summary>SRT ya da VTT metnini satırlara ayırır (sıralı, tekrarsız).</summary>
    public static List<SubtitleCue> Parse(string text)
    {
        var result = new List<SubtitleCue>();
        var seen = new HashSet<(long, long, string)>();
        var blocks = Regex.Split(text.Replace("\r\n", "\n").Replace('\r', '\n'), @"\n\s*\n");
        foreach (var block in blocks)
        {
            var lines = block.Split('\n').Select(l => l.TrimEnd()).Where(l => l.Length > 0).ToList();
            int idx = lines.FindIndex(l => TimeRegex().IsMatch(l));
            if (idx < 0) continue;
            var m = TimeRegex().Match(lines[idx]);
            long start, end;
            try { start = ParseTime(m.Groups[1].Value); end = ParseTime(m.Groups[2].Value); }
            catch { continue; }
            string body = string.Join("\n", lines.Skip(idx + 1));
            if (body.Length == 0 || end <= start) continue;
            if (seen.Add((start, end, body))) result.Add(new SubtitleCue(start, end, body));
        }
        result.Sort((a, b) => a.StartMs.CompareTo(b.StartMs));
        return result;
    }

    public static string ToSrt(IReadOnlyList<SubtitleCue> cues)
    {
        var sb = new StringBuilder();
        for (int i = 0; i < cues.Count; i++)
        {
            sb.Append(i + 1).Append('\n');
            sb.Append(Fmt(cues[i].StartMs)).Append(" --> ").Append(Fmt(cues[i].EndMs)).Append('\n');
            sb.Append(cues[i].Text).Append("\n\n");
        }
        return sb.ToString();
    }

    private static string Fmt(long ms) => string.Format(CultureInfo.InvariantCulture, "{0:00}:{1:00}:{2:00},{3:000}",
        ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000);

    /// <summary>Zamanlamayı kaydırır (+ geç, − erken); sıfırın altına düşen satırlar atılır.</summary>
    public static List<SubtitleCue> Offset(IEnumerable<SubtitleCue> cues, long deltaMs) => cues
        .Select(c => new SubtitleCue(Math.Max(0, c.StartMs + deltaMs), c.EndMs + deltaMs, c.Text))
        .Where(c => c.EndMs > 0).ToList();

    /// <summary>[ms] anında görünen satır(lar), etiketler temizlenmiş.</summary>
    public static string? At(IReadOnlyList<SubtitleCue> cues, long ms)
    {
        var hits = cues.Where(c => ms >= c.StartMs && ms < c.EndMs).Select(c => TagRegex().Replace(c.Text, "")).ToList();
        return hits.Count == 0 ? null : string.Join("\n", hits);
    }

    public static bool LooksLikeSubtitle(string text)
    {
        string t = text.TrimStart('﻿', ' ', '\r', '\n');
        return t.StartsWith("WEBVTT", StringComparison.Ordinal) || SrtStartRegex().IsMatch(t.Length > 300 ? t[..300] : t);
    }

    /// <summary>Önizleme küçük resim listesi (storyboard VTT) altyazı değildir.</summary>
    public static bool LooksLikeThumbnails(string text)
    {
        string head = (text.Length > 4000 ? text[..4000] : text).ToLowerInvariant();
        return head.Contains("#xywh=") || Regex.Matches(head, @"\.(jpe?g|png|webp)(\?|#|\s|$)").Count >= 3;
    }

    private static readonly HashSet<string> TrWords = ["ve", "bir", "bu", "ne", "için", "değil", "ben", "sen", "çok", "mi", "mı", "da", "de", "ama", "şey", "var", "yok", "evet", "hayır", "neden", "nasıl", "gibi", "olarak", "bana", "seni", "beni", "onu", "şimdi", "tamam"];
    private static readonly HashSet<string> EnWords = ["the", "you", "and", "is", "to", "what", "that", "it", "of", "i'm", "don't", "are", "this", "have", "not", "we", "your", "for", "with", "was", "just", "know", "yeah", "okay", "right", "me"];

    /// <summary>Metnin dili: "tr", "en" ya da emin değilse null.</summary>
    public static string? Detect(string text)
    {
        var words = WordSplitRegex().Split(text.ToLowerInvariant()).Where(w => w.Length > 0).ToList();
        if (words.Count < 8) return null;
        int tr = words.Count(TrWords.Contains) + text.Count(ch => "ğşıĞŞİ".Contains(ch)) / 2;
        int en = words.Count(EnWords.Contains);
        if (tr >= 4 && tr > en * 1.5) return "tr";
        if (en >= 4 && en > tr * 1.5) return "en";
        return null;
    }

    public static string? DetectCues(IReadOnlyList<SubtitleCue> cues) => Detect(string.Join(" ", cues.Take(200).Select(c => c.Text)));

    /// <summary>UTF-8 değilse dile göre eski Windows kod sayfası (Türkçe: 1254).</summary>
    public static string Decode(byte[] raw, string lang)
    {
        int skip = raw.Length >= 3 && raw[0] == 0xEF && raw[1] == 0xBB && raw[2] == 0xBF ? 3 : 0;
        try
        {
            return new UTF8Encoding(false, true).GetString(raw, skip, raw.Length - skip);
        }
        catch (DecoderFallbackException)
        {
            try { Encoding.RegisterProvider(CodePagesEncodingProvider.Instance); } catch { }
            int cp = lang.ToLowerInvariant() switch { "tr" => 1254, "ru" => 1251, "ar" => 1256, _ => 1252 };
            try { return Encoding.GetEncoding(cp).GetString(raw, skip, raw.Length - skip); }
            catch { return Encoding.Latin1.GetString(raw, skip, raw.Length - skip); }
        }
    }

    public static string LangName(string lang) => lang switch { "tr" => "Türkçe", "en" => "İngilizce", "de" => "Almanca", "fr" => "Fransızca", "es" => "İspanyolca", _ => lang.ToUpperInvariant() };

    public static string Iso3(string lang) => lang.ToLowerInvariant() switch
    {
        "tr" => "tur", "en" => "eng", "de" => "ger", "fr" => "fre", "es" => "spa", "ar" => "ara", "ru" => "rus", "it" => "ita", "pt" => "por", _ => "und"
    };

    /// <summary>
    /// Altyazı süresi videoyla uyumlu mu: video bitiminden 90 sn'den fazla sonra ya da videonun %55'inden önce
    /// biten altyazı başka bölümün / yapımındır. Süre bilinmiyorsa kabul edilir.
    /// </summary>
    public static bool FitsDuration(IReadOnlyList<SubtitleCue> cues, double durationSec)
    {
        if (durationSec < 120 || cues.Count == 0) return true;
        double end = cues.Max(c => c.EndMs) / 1000.0;
        return end <= durationSec + 90 && end >= durationSec * 0.55;
    }
}
