using System.Numerics;

namespace VideoFetcher.Core.Services;

/// <summary>
/// Ses parmak izi (Haitsma–Kalker / Philips yöntemi; Chromaprint'in de temeli). Her 100 ms için 32 bit:
/// 300–2000 Hz arasında 33 logaritmik bandın enerjisi; bit = komşu bant farkının zamana göre artıp azalması.
/// Android'deki AudioFingerprint'in birebir portu (aynı parmak izleri üretir).
/// </summary>
public sealed class AudioFingerprint
{
    public sealed class Print(long startMs, int[] hashes, bool[] silent)
    {
        public long StartMs { get; } = startMs;
        public int[] Hashes { get; } = hashes;
        public bool[] Silent { get; } = silent;
        public int Count => Hashes.Length;

        public void Write(BinaryWriter w)
        {
            w.Write(StartMs); w.Write(Hashes.Length);
            foreach (int h in Hashes) w.Write(h);
            foreach (bool s in Silent) w.Write(s);
        }

        public static Print Read(BinaryReader r)
        {
            long start = r.ReadInt64(); int n = r.ReadInt32();
            if (n < 0 || n > 200_000) throw new InvalidDataException();
            var h = new int[n]; for (int i = 0; i < n; i++) h[i] = r.ReadInt32();
            var s = new bool[n]; for (int i = 0; i < n; i++) s[i] = r.ReadBoolean();
            return new Print(start, h, s);
        }
    }

    public const int Rate = 11_000;
    public const int Hop = 1_100; // 100 ms
    public const long HopMs = 100;
    private const int N = 2048;
    private const int Bands = 33;
    private static readonly float[] WindowFn = Enumerable.Range(0, N).Select(i => (float)(0.5 - 0.5 * Math.Cos(2 * Math.PI * i / (N - 1)))).ToArray();
    private static readonly int[] Edges = Enumerable.Range(0, Bands + 1).Select(b =>
    {
        double f = Math.Exp(Math.Log(300.0) + (Math.Log(2000.0) - Math.Log(300.0)) * b / Bands);
        return Math.Clamp((int)(f * N / Rate), 1, N / 2 - 1);
    }).ToArray();
    private static readonly float[] CosT = Enumerable.Range(0, N / 2).Select(i => (float)Math.Cos(2 * Math.PI * i / N)).ToArray();
    private static readonly float[] SinT = Enumerable.Range(0, N / 2).Select(i => (float)-Math.Sin(2 * Math.PI * i / N)).ToArray();
    private static readonly int[] Rev = BuildRev();

    private static int[] BuildRev()
    {
        int bits = BitOperations.TrailingZeroCount(N);
        var r = new int[N];
        for (int i = 0; i < N; i++)
        {
            int x = i, y = 0;
            for (int b = 0; b < bits; b++) { y = (y << 1) | (x & 1); x >>= 1; }
            r[i] = y;
        }
        return r;
    }

    private readonly int _inRate, _channels;
    private readonly float[] _ring = new float[N];
    private long _filled;
    private int _sinceHop;
    private double _acc; private int _accN; private long _phase;
    private long _startMs = -1;
    private readonly List<int> _hashes = new(4096);
    private readonly List<bool> _silent = new(4096);
    private float[]? _prev;
    private readonly float[] _re = new float[N], _im = new float[N];

    public AudioFingerprint(int inRate, int channels) { _inRate = inRate; _channels = Math.Max(1, channels); }

    /// <summary>[n] adet örnek (kanallar iç içe), ilk örneğin zamanı [ptsUs].</summary>
    public void Feed(short[] pcm, int n, long ptsUs)
    {
        if (_startMs < 0) _startMs = ptsUs / 1000;
        int i = 0;
        while (i + _channels <= n)
        {
            double m = 0;
            for (int c = 0; c < _channels; c++) m += pcm[i + c];
            _acc += m / _channels / 32768.0; _accN++;
            i += _channels;
            _phase += Rate;
            if (_phase >= _inRate) { _phase -= _inRate; Push((float)(_acc / _accN)); _acc = 0; _accN = 0; }
        }
    }

    private void Push(float x)
    {
        _ring[_filled % N] = x;
        _filled++;
        if (_filled < N) return;
        if (++_sinceHop < Hop && _hashes.Count > 0) return;
        _sinceHop = 0;
        Frame();
    }

    private void Frame()
    {
        double energy = 0;
        for (int k = 0; k < N; k++)
        {
            float v = _ring[(_filled - N + k) % N];
            energy += v * v;
            _re[Rev[k]] = v * WindowFn[k]; _im[Rev[k]] = 0f;
        }
        Fft();
        var e = new float[Bands];
        for (int b = 0; b < Bands; b++)
        {
            float s = 0;
            int to = Math.Max(Edges[b] + 1, Edges[b + 1]);
            for (int k = Edges[b]; k < to; k++) s += _re[k] * _re[k] + _im[k] * _im[k];
            e[b] = s;
        }
        double rms = Math.Sqrt(energy / N);
        int h = 0;
        if (_prev is { } p)
            for (int m = 0; m < 32; m++)
                if ((e[m] - e[m + 1]) - (p[m] - p[m + 1]) > 0) h |= 1 << m;
        _prev = e;
        _hashes.Add(h);
        _silent.Add(rms < 0.003);
    }

    private void Fft()
    {
        for (int len = 2; len <= N; len *= 2)
        {
            int half = len / 2, step = N / len;
            for (int i = 0; i < N; i += len)
                for (int j = 0; j < half; j++)
                {
                    float wr = CosT[j * step], wi = SinT[j * step];
                    int a = i + j, b = a + half;
                    float tr = _re[b] * wr - _im[b] * wi, ti = _re[b] * wi + _im[b] * wr;
                    _re[b] = _re[a] - tr; _im[b] = _im[a] - ti;
                    _re[a] += tr; _im[a] += ti;
                }
        }
    }

    public Print Result() => new(Math.Max(0, _startMs) + N * 1000L / Rate / 2, _hashes.ToArray(), _silent.ToArray());
}

/// <summary>
/// Bölümler arası tekrar eden sesi bulur (Jellyfin Intro Skipper / Plex yöntemi): iki bölümün parmak izi her
/// kaydırmada karşılaştırılır; bit farkı küçük karelerin en uzun kesintisiz bölgesi giriş müziğidir. Aynı yöntem
/// son dakikalara uygulanınca jenerik bulunur.
/// </summary>
public static class IntroDetector
{
    public sealed record Segment(long AStartMs, long AEndMs, long BStartMs, long BEndMs);

    public static Segment? Match(AudioFingerprint.Print a, AudioFingerprint.Print b, long minMs = 15_000, long maxMs = 150_000, int maxBits = 10, long maxGapMs = 3_500)
    {
        int[] ha = a.Hashes, hb = b.Hashes; bool[] sa = a.Silent, sb = b.Silent;
        int na = ha.Length, nb = hb.Length;
        long hop = AudioFingerprint.HopMs;
        int minF = (int)(minMs / hop), maxF = (int)(maxMs / hop), gap = (int)(maxGapMs / hop);
        if (na < minF || nb < minF) return null;
        int bestScore = 0, bestI = -1, bestLen = 0, bestShift = 0;

        void Close(int runStart, int last, int hits, int shift)
        {
            if (runStart < 0) return;
            int len = last - runStart + 1;
            if (len >= minF && len <= maxF && hits * 100 >= len * 35 && hits > bestScore)
            { bestScore = hits; bestI = runStart; bestLen = len; bestShift = shift; }
        }

        for (int shift = -(nb - minF); shift <= na - minF; shift++)
        {
            int iFrom = Math.Max(0, shift), iTo = Math.Min(na, nb + shift);
            if (iTo - iFrom < minF) continue;
            int runStart = -1, last = -1, hits = 0;
            for (int i = iFrom; i < iTo; i++)
            {
                int j = i - shift;
                if (!sa[i] && !sb[j] && BitOperations.PopCount((uint)(ha[i] ^ hb[j])) <= maxBits)
                {
                    if (runStart < 0 || i - last > gap)
                    {
                        Close(runStart, last, hits, shift);
                        runStart = i; hits = 0;
                    }
                    last = i; hits++;
                }
            }
            Close(runStart, last, hits, shift);
        }
        if (bestI < 0) return null;
        long aS = a.StartMs + bestI * hop, aE = aS + bestLen * hop;
        long bS = b.StartMs + (bestI - bestShift) * hop;
        return new Segment(aS, aE, bS, bS + bestLen * hop);
    }

    /// <summary>Giriş: ilk 10 dk (en çok sürenin %35'i). Jenerik: son 6 dk (en az sürenin %60'ından sonra).</summary>
    public static (long From, long To) IntroWindow(long durationMs) => (0, Math.Max(60_000, Math.Min(10 * 60_000L, (long)(durationMs * 0.35))));
    public static (long From, long To) CreditsWindow(long durationMs) => (Math.Max((long)(durationMs * 0.6), durationMs - 6 * 60_000L), durationMs);
}

/// <summary>Bir bölümün atlanacak bölgeleri (ms).</summary>
public sealed record SkipInfo(
    long? IntroStartMs = null, long? IntroEndMs = null,
    long? CreditsStartMs = null, long? CreditsEndMs = null,
    long? RecapStartMs = null, long? RecapEndMs = null,
    string Source = "")
{
    public bool HasIntro => IntroStartMs is not null && IntroEndMs is not null && IntroEndMs > IntroStartMs;
    public bool HasCredits => CreditsStartMs is not null;

    /// <summary>Oynatıcılar için bölüm listesi (VLC "sonraki bölüm" ile girişi atlar).</summary>
    public List<(long StartMs, string Title)> Chapters(long durationMs)
    {
        var list = new List<(long, string)> { (0, "Başlangıç") };
        if (RecapStartMs is { } rs && RecapEndMs is { } re) { list.Add((rs, "Önceki bölümlerde")); list.Add((re, "Bölüm")); }
        if (HasIntro) { list.Add((IntroStartMs!.Value, "Giriş")); list.Add((IntroEndMs!.Value, "Bölüm")); }
        if (CreditsStartMs is { } cs) list.Add((cs, "Jenerik"));
        if (CreditsEndMs is { } ce && ce < durationMs - 5_000) list.Add((ce, "Sahne sonu"));
        var outList = new List<(long StartMs, string Title)>();
        foreach (var c in list.Where(c => c.Item1 < durationMs).OrderBy(c => c.Item1).DistinctBy(c => c.Item1))
            if (outList.Count == 0 || outList[^1].Title != c.Item2) outList.Add((c.Item1, c.Item2));
        return outList;
    }
}
