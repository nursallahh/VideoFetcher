namespace VideoFetcher.Core.Services;

/// <summary>
/// Kayık altyazıyı sese göre otomatik eşitleme (ffsubsync / alass yaklaşımı; Android SubtitleSync'in birebir portu).
/// 1. Videonun birkaç bölümünden ses çözülür ve 100 ms'lik dilimlerde "konuşma var mı" çıkarılır.
/// 2. Altyazının "ekranda yazı var" çizelgesi ±30 sn kaydırılarak konuşmayla örtüştürülür (z-puanı).
/// 3. Başka kare hızındaki sürümün altyazısı için bilinen oranlar (25 ↔ 23,976 …) denenir.
/// </summary>
public static class SubtitleSync
{
    public const long FrameMs = 100;

    public sealed class Window(long startMs, float[] speech)
    {
        public long StartMs { get; } = startMs;
        public float[] Speech { get; } = speech;
    }

    /// <summary>Yeni zaman = eski × Scale + OffsetMs.</summary>
    public sealed record Result(long OffsetMs, double Scale, double Confidence, IReadOnlyList<(long MidMs, long ShiftMs)> PerWindow)
    {
        public bool Changes => Math.Abs(OffsetMs) >= 200 || Math.Abs(Scale - 1.0) > 0.0005;

        public string Describe()
        {
            var parts = new List<string>();
            if (Math.Abs(Scale - 1.0) > 0.0005) parts.Add($"hız ×{Scale:0.0000}");
            if (Math.Abs(OffsetMs) >= 100) parts.Add((OffsetMs > 0 ? "+" : "−") + $"{Math.Abs(OffsetMs) / 1000.0:0.0} sn");
            return parts.Count == 0 ? "değişiklik yok" : string.Join(", ", parts);
        }
    }

    public static List<SubtitleCue> Apply(IEnumerable<SubtitleCue> cues, Result r) => cues
        .Select(c => new SubtitleCue((long)(c.StartMs * r.Scale) + r.OffsetMs, (long)(c.EndMs * r.Scale) + r.OffsetMs, c.Text))
        .Where(c => c.EndMs > 0)
        .Select(c => c with { StartMs = Math.Max(0, c.StartMs) })
        .ToList();

    /// <summary>16 bit PCM'den dilim başına fark sinyali enerjisi (konuşma bandını öne çıkarır).</summary>
    public sealed class SpeechMeter(int sampleRate, int channels)
    {
        private readonly Dictionary<long, double> _energy = new();
        private readonly Dictionary<long, int> _counts = new();
        private double _prev;

        public void Feed(short[] pcm, int count, long ptsUs)
        {
            int ch = Math.Max(1, channels);
            int frames = count / ch;
            for (int i = 0; i < frames; i++)
            {
                double m = 0;
                for (int k = 0; k < ch; k++) m += pcm[i * ch + k];
                m /= ch;
                double d = m - _prev; _prev = m;
                long tMs = ptsUs / 1000 + i * 1000L / sampleRate;
                long slot = tMs / FrameMs;
                _energy[slot] = _energy.GetValueOrDefault(slot) + d * d;
                _counts[slot] = _counts.GetValueOrDefault(slot) + 1;
            }
        }

        public Window? GetWindow(long startMs, long endMs)
        {
            long first = startMs / FrameMs, last = endMs / FrameMs;
            int n = (int)(last - first);
            if (n < 300) return null;
            var logE = new double[n];
            for (int i = 0; i < n; i++)
            {
                long s = first + i;
                int c = _counts.GetValueOrDefault(s);
                logE[i] = c == 0 ? double.NaN : Math.Log(1e-6 + _energy.GetValueOrDefault(s) / c);
            }
            var known = logE.Where(x => !double.IsNaN(x)).OrderBy(x => x).ToList();
            if (known.Count < n / 2) return null;
            double lo = known[(int)(known.Count * 0.15)];
            double hi = known[Math.Min((int)(known.Count * 0.97), known.Count - 1)];
            if (hi - lo < 1.0) return null;
            double th = lo + 0.40 * (hi - lo);
            var raw = new float[n];
            for (int i = 0; i < n; i++) raw[i] = !double.IsNaN(logE[i]) && logE[i] > th ? 1f : 0f;
            var outp = (float[])raw.Clone();
            int j0 = 0;
            while (j0 < n)
            {
                if (raw[j0] == 0f)
                {
                    int j = j0; while (j < n && raw[j] == 0f) j++;
                    if (j0 > 0 && j < n && j - j0 <= 3) for (int k = j0; k < j; k++) outp[k] = 1f;
                    j0 = j;
                }
                else j0++;
            }
            return new Window(first * FrameMs, outp);
        }
    }

    private static readonly double[] Scales = [1.0, 25.0 / 23.976, 23.976 / 25.0, 25.0 / 24.0, 24.0 / 25.0, 24.0 / 23.976, 23.976 / 24.0, 30.0 / 29.97, 29.97 / 30.0];

    public static Result? Estimate(IReadOnlyList<SubtitleCue> cues, IReadOnlyList<Window> windows, long maxShiftMs = 30_000)
    {
        if (cues.Count < 10 || windows.Count == 0) return null;
        int shifts = (int)(maxShiftMs / FrameMs);
        Result? best = null;
        double bestScore = 0;
        foreach (double k in Scales)
        {
            var scaled = k == 1.0 ? cues : cues.Select(c => new SubtitleCue((long)(c.StartMs * k), (long)(c.EndMs * k), c.Text)).ToList();
            var good = windows.Select(w => BestShift(scaled, w, shifts)).Where(x => x is not null && x.Value.Z >= 4.0).Select(x => x!.Value).ToList();
            if (good.Count == 0) continue;
            var offsets = good.Select(g => g.Shift).OrderBy(x => x).ToList();
            long median = offsets[offsets.Count / 2];
            var agreeing = good.Where(g => Math.Abs(g.Shift - median) <= 400).ToList();
            if (good.Count >= 2 && agreeing.Count < 2) continue;
            double score = agreeing.Sum(g => g.Z) * (k == 1.0 ? 1.15 : 1.0);
            if (score > bestScore)
            {
                bestScore = score;
                var agreeOffsets = agreeing.Select(g => g.Shift).OrderBy(x => x).ToList();
                best = new Result(agreeOffsets[agreeOffsets.Count / 2], k, agreeing.Max(g => g.Z), good.Select(g => (g.Mid, g.Shift)).ToList());
            }
        }
        return best;
    }

    /// <summary>
    /// Önce 3 yerden 45'er sn; bölümlerden en az ikisi aynı kaydırmayı vermezse 2'şer dk. Altyazıyı videonun sonundan
    /// taşıran sonuç kabul edilmez.
    /// </summary>
    public static async Task<Result?> EstimateAdaptiveAsync(IReadOnlyList<SubtitleCue> cues, long videoDurationMs, Func<long, Task<IReadOnlyList<Window>>> probe)
    {
        if (cues.Count < 10) return null;
        long subEnd = cues.Max(c => c.EndMs);
        bool Plausible(Result r) => videoDurationMs <= 0 || subEnd * r.Scale + r.OffsetMs <= videoDurationMs + 15_000;
        foreach (long span in new long[] { 45_000, 120_000 })
        {
            var w = await probe(span);
            var r = Estimate(cues, w);
            if (r is null || !Plausible(r)) continue;
            var sorted = r.PerWindow.Select(p => p.ShiftMs).OrderBy(x => x).ToList();
            long med = sorted[sorted.Count / 2];
            int agreeing = r.PerWindow.Count(p => Math.Abs(p.ShiftMs - med) <= 400);
            if (agreeing >= 2 || (w.Count == 1 && r.Confidence >= 6)) return r;
        }
        return null;
    }

    private static (long Mid, long Shift, double Z)? BestShift(IReadOnlyList<SubtitleCue> cues, Window w, int shifts)
    {
        int n = w.Speech.Length;
        long b0 = w.StartMs / FrameMs - shifts;
        int len = n + 2 * shifts;
        var cov = new float[len];
        foreach (var c in cues)
        {
            int a = (int)(c.StartMs / FrameMs - b0), b = (int)(c.EndMs / FrameMs - b0);
            if (b < 0 || a >= len) continue;
            for (int k = Math.Max(0, a); k < Math.Min(b, len); k++) cov[k] = 1f;
        }
        if (cov.Count(x => x > 0) < 20) return null;
        float ms = w.Speech.Average();
        var s = new float[n];
        for (int i = 0; i < n; i++) s[i] = w.Speech[i] - ms;
        var scores = new double[2 * shifts + 1];
        for (int d = -shifts; d <= shifts; d++)
        {
            double acc = 0;
            int off = shifts - d;
            for (int f = 0; f < n; f++) acc += s[f] * cov[f + off];
            scores[d + shifts] = acc;
        }
        int best = 0;
        for (int i = 1; i < scores.Length; i++) if (scores[i] > scores[best]) best = i;
        double mean = scores.Average();
        double sd = Math.Sqrt(scores.Sum(x => (x - mean) * (x - mean)) / scores.Length);
        if (sd <= 0) return null;
        double z = (scores[best] - mean) / sd;
        return (w.StartMs + n * FrameMs / 2, (best - shifts) * FrameMs, z);
    }
}
