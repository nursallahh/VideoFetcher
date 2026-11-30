namespace VideoFetcher.Core.Services;

/// <summary>
/// "Küçült" hedef bit hızı (Android ShrinkPlan portu): hedef her zaman kaynağın görüntü bit hızının altında
/// (H.265 kaynak: %50, diğerleri: %65); kalite tabanının altına inmek gerekiyorsa küçültme yapılmaz.
/// </summary>
public static class ShrinkPlan
{
    public sealed record Decision(long VideoBps, long ExpectedBytes, string? SkipReason);

    private const long AudioBps = 128_000;

    public static Decision Decide(long sizeBytes, long durationMs, int height, bool hevc, long? totalBps = null)
    {
        if (durationMs <= 0 || sizeBytes <= 0) return new(0, 0, "Videonun süresi okunamadı.");
        long total = totalBps is > 0 ? totalBps.Value : sizeBytes * 8_000 / durationMs;
        long video = Math.Max(total - AudioBps, (long)(total * 0.7));
        long floor = height >= 2000 ? 4_000_000 : height >= 1000 ? 1_000_000 : height >= 700 ? 600_000 : 350_000;
        long target = (long)(video * (hevc ? 0.50 : 0.65));
        if (target < floor)
        {
            if (video * 0.8 < floor) return new(0, 0, $"Bu video zaten iyi sıkıştırılmış ({video / 1e6:0.0} Mbps); küçültmek yer kazandırmaz, yalnız kaliteyi düşürür.");
            target = floor;
        }
        long expected = (target + AudioBps) * durationMs / 8_000;
        if (expected > sizeBytes * 0.85) return new(0, 0, $"Kazanç çok az olur (≈ {expected / 1048576.0:0} MB / {sizeBytes / 1048576.0:0} MB).");
        return new(target, expected, null);
    }
}
