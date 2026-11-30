using VideoFetcher.Core.Services;
using VideoFetcher.Infrastructure.Subtitles;
using Xunit;

namespace VideoFetcher.UnitTests;

/// <summary>Android'den taşınan özellikler: ad ayrıştırma, altyazı, tahmin yolları, giriş algılama, küçültme planı.</summary>
public class V19FeatureTests
{
    [Theory]
    [InlineData("Dexter - S01E03 [1080p]")]
    [InlineData("Dexter - S01E03 - Popping Cherry")]
    [InlineData("Dexter 1. Sezon 3. Bölüm izle | dizisitesi")]
    [InlineData("Dexter.S01E03.1080p.WEB.mp4")]
    public void EpisodeName_KeepsSeasonAndEpisode(string raw)
    {
        var n = EpisodeName.Parse(raw);
        Assert.Equal("Dexter", n.Title);
        Assert.Equal(1, n.Season);
        Assert.Equal(3, n.Episode);
        Assert.Equal("Dexter - S01E03", n.Display());
    }

    [Fact]
    public void EpisodeName_YearAndMovie()
    {
        var n = EpisodeName.Parse("Final Table (2026) 1. Sezon 3. Bölüm izle | diziyou");
        Assert.Equal("Final Table", n.Title);
        Assert.Equal(2026, n.Year);
        var m = EpisodeName.Parse("Inception 2010 1080p");
        Assert.False(m.IsSeries);
        Assert.Equal(2010, m.Year);
        Assert.Equal("Inception", m.Title);
    }

    [Fact]
    public void Subtitles_ParseAndWrite()
    {
        string srt = "1\n00:00:01,000 --> 00:00:02,500\nMerhaba\n\n2\n00:00:03,000 --> 00:00:04,000\nNasılsın?\n";
        var cues = SubtitleText.Parse(srt);
        Assert.Equal(2, cues.Count);
        Assert.Equal(1000, cues[0].StartMs);
        Assert.Equal(2500, cues[0].EndMs);
        Assert.Equal(cues, SubtitleText.Parse(SubtitleText.ToSrt(cues)));
        Assert.True(SubtitleText.LooksLikeSubtitle(srt));
        Assert.Equal("Merhaba", SubtitleText.At(cues, 1500));
    }

    [Fact]
    public void Subtitles_Cp1254Decoded()
    {
        System.Text.Encoding.RegisterProvider(System.Text.CodePagesEncodingProvider.Instance);
        byte[] raw = System.Text.Encoding.GetEncoding(1254).GetBytes("Şimdi ne yapacağız? Çok güzel.");
        Assert.Equal("Şimdi ne yapacağız? Çok güzel.", SubtitleText.Decode(raw, "tr"));
    }

    [Fact]
    public void Subtitles_DurationCheck()
    {
        List<SubtitleCue> Cues(int endSec) => [new(1000, 2000, "a"), new(endSec * 1000L - 2000, endSec * 1000L, "b")];
        Assert.True(SubtitleText.FitsDuration(Cues(2500), 2600));
        Assert.False(SubtitleText.FitsDuration(Cues(3600), 2600));
        Assert.False(SubtitleText.FitsDuration(Cues(900), 2600));
        Assert.True(SubtitleText.FitsDuration(Cues(900), 0));
    }

    [Fact]
    public void Guesser_DiziyouStyleCandidates()
    {
        var c = SubtitleGuesser.Candidates("https://storage.example.co/episodes/48213/play.m3u8?t=abc", "tr");
        Assert.Equal("https://storage.example.co/subtitles/48213/tr.vtt", c[0]);
        Assert.Contains("https://storage.example.co/episodes/48213/tr.vtt", c);
        Assert.True(c.Count <= SubtitleGuesser.Max);
        var q = SubtitleGuesser.Candidates("https://cdn.x/video/abc/1080p/index.m3u8", "en");
        Assert.Contains("https://cdn.x/subtitles/abc/en.vtt", q);
    }

    // ---- giriş algılama: aynı müzik iki bölümde farklı yerde, farklı ses düzeyinde, farklı içerikle

    private const int Rate = 44_100;

    private static float[] Music(double sec, int seed)
    {
        var r = new Random(seed);
        int n = (int)(sec * Rate), beat = Rate / 4;
        var o = new float[n];
        double note = 220;
        for (int i = 0; i < n; i++)
        {
            if (i % beat == 0) note = 220.0 * Math.Pow(2, r.Next(24) / 12.0);
            double t = (double)i / Rate, env = 1.0 - (double)(i % beat) / beat;
            o[i] = (float)(0.3 * Math.Sin(2 * Math.PI * note * t) * env + 0.15 * Math.Sin(2 * Math.PI * note * 1.5 * t) + 0.08 * Math.Sin(2 * Math.PI * note * 2.01 * t) * env);
        }
        return o;
    }

    private static float[] Speech(double sec, int seed)
    {
        var r = new Random(seed);
        int n = (int)(sec * Rate);
        var o = new float[n];
        int i = 0;
        while (i < n)
        {
            int len = Rate / 5 + r.Next(Rate);
            double f = 120 + r.Next(250), amp = r.Next(4) == 0 ? 0.02 : 0.25;
            for (int k = 0; k < len && i + k < n; k++) o[i + k] = (float)(amp * (Math.Sin(2 * Math.PI * f * k / Rate) * 0.6 + (r.NextDouble() - 0.5) * 0.5));
            i += len;
        }
        return o;
    }

    private static AudioFingerprint.Print Episode(double coldOpen, float[] intro, float gain, int seed, double total = 180)
    {
        var a = Speech(coldOpen, seed);
        var b = Speech(total - coldOpen - intro.Length / (double)Rate, seed + 99);
        var fp = new AudioFingerprint(Rate, 1);
        void Feed(float[] x, float g, ref long pos)
        {
            var s = new short[8192];
            for (int off = 0; off < x.Length; off += s.Length)
            {
                int n = Math.Min(s.Length, x.Length - off);
                for (int k = 0; k < n; k++) s[k] = (short)Math.Clamp(x[off + k] * g * 32767, -32768, 32767);
                fp.Feed(s, n, pos * 1_000_000L / Rate);
                pos += n;
            }
        }
        long p = 0;
        Feed(a, 1, ref p); Feed(intro, gain, ref p); Feed(b, 1, ref p);
        return fp.Result();
    }

    [Fact]
    public void Intro_FoundAcrossEpisodes()
    {
        var intro = Music(52, 7);
        var e1 = Episode(61.37, intro, 1.0f, 1);
        var e2 = Episode(94.81, intro, 0.7f, 2);
        var seg = IntroDetector.Match(e1, e2);
        Assert.NotNull(seg);
        Assert.InRange(seg!.AStartMs, 61_370 - 2_500, 61_370 + 2_500);
        Assert.InRange(seg.AEndMs, 113_370 - 2_500, 113_370 + 2_500);
        Assert.InRange(seg.BStartMs, 94_810 - 2_500, 94_810 + 2_500);
    }

    [Fact]
    public void Intro_NoFalseMatch()
    {
        var e1 = Episode(60, Music(50, 11), 1f, 3);
        var e2 = Episode(80, Music(50, 12), 1f, 4);
        Assert.Null(IntroDetector.Match(e1, e2));
    }

    [Fact]
    public void Chapters_FromSkipInfo()
    {
        var ch = new SkipInfo(5_000, 12_000, 25_000).Chapters(30_000);
        Assert.Equal(new[] { "Başlangıç", "Giriş", "Bölüm", "Jenerik" }, ch.Select(c => c.Title).ToArray());
        Assert.Equal(12_000, ch[2].StartMs);
    }

    [Fact]
    public void Shrink_NeverGrows()
    {
        // 123 MB, 45 dk, 1080p H.264 ≈ 0,36 Mbps: zaten iyi sıkıştırılmış → yapılmaz
        Assert.NotNull(ShrinkPlan.Decide(123L << 20, 45 * 60_000, 1080, false).SkipReason);
        // 4 GB, 2 saat, 1080p: küçültülür, beklenen boyut kaynaktan küçük
        var d = ShrinkPlan.Decide(4L << 30, 120 * 60_000, 1080, false);
        Assert.Null(d.SkipReason);
        Assert.True(d.ExpectedBytes < 4L << 30);
    }
}
