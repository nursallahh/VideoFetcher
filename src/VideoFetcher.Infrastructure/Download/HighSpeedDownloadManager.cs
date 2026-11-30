using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Http.Headers;
using Microsoft.Extensions.Logging;
using Microsoft.Win32.SafeHandles;
using VideoFetcher.Core.Interfaces;
using VideoFetcher.Core.Models;

namespace VideoFetcher.Infrastructure.Download;

/// <summary>
/// 1000+ Mbps ve yavaş bağlantılara otomatik uyum sağlayan adaptif AIMD paralel indirme motoru (32 -> 64 kanal).
/// </summary>
public sealed class HighSpeedDownloadManager : IHighSpeedDownloadManager
{
    private const int IoBufferBytes = 512 * 1024;
    /// <summary>Bu süre boyunca hiç veri gelmeyen bağlantı takılmış sayılır, kesilip yeniden denenir.</summary>
    private static readonly TimeSpan StallTimeout = TimeSpan.FromSeconds(8);
    private readonly IHttpClientFactory _httpClientFactory;
    private readonly ILogger<HighSpeedDownloadManager> _logger;

    public HighSpeedDownloadManager(
        IHttpClientFactory httpClientFactory,
        ILogger<HighSpeedDownloadManager> logger)
    {
        _httpClientFactory = httpClientFactory;
        _logger = logger;
    }

    public async Task<string> DownloadDirectRangeParallelAsync(
        Uri url,
        IReadOnlyDictionary<string, string> headers,
        string destinationPath,
        HighSpeedDownloadOptions options,
        IProgress<DownloadProgress>? progress,
        string jobId,
        CancellationToken cancellationToken)
    {
        var client = _httpClientFactory.CreateClient("HighSpeedMediaClient");
        var (supportsRange, totalBytes) = await ProbeRangeSupportAsync(client, url, headers, cancellationToken);

        Directory.CreateDirectory(Path.GetDirectoryName(destinationPath)!);

        long adaptiveChunkSize = totalBytes switch
        {
            > 512L * 1024 * 1024 => 8L * 1024 * 1024,
            > 64L * 1024 * 1024  => 4L * 1024 * 1024,
            _                    => Math.Min(options.ChunkSizeBytes, 2L * 1024 * 1024)
        };

        // TB-4: önce .part dosyasına yazılır; boyut doğrulanınca nihai ada taşınır, hata/iptalde silinir.
        string partPath = destinationPath + ".part";
        TryDelete(partPath);
        try
        {
            if (!supportsRange || totalBytes <= adaptiveChunkSize)
            {
                await DownloadSingleStreamAsync(client, url, headers, partPath, totalBytes, progress, jobId, cancellationToken);
            }
            else
            {
                try
                {
                    await DownloadRangesAsync(client, url, headers, partPath, totalBytes, adaptiveChunkSize, progress, jobId, cancellationToken);
                }
                catch (RangeNotHonoredException)
                {
                    // TB-3: sunucu Accept-Ranges dediği halde 200 + tam gövde döndü; parçaları birleştirmek dosyayı bozardı.
                    _logger.LogWarning("Job {JobId}: sunucu Range isteğini yok saydı, tek akışa geçiliyor.", jobId);
                    TryDelete(partPath);
                    await DownloadSingleStreamAsync(client, url, headers, partPath, totalBytes, progress, jobId, cancellationToken);
                }
            }

            long actual = new FileInfo(partPath).Length;
            if (totalBytes > 0 && actual != totalBytes)
                throw new IOException($"İndirme eksik kaldı ({actual}/{totalBytes} bayt).");
            File.Move(partPath, destinationPath, overwrite: true);
            progress?.Report(new DownloadProgress(jobId, JobState.Downloading, (int)(actual / 1024), (int)(Math.Max(actual, totalBytes) / 1024), 100, "İndirildi"));
            return destinationPath;
        }
        catch
        {
            TryDelete(partPath);
            throw;
        }
    }

    private async Task DownloadRangesAsync(
        HttpClient client,
        Uri url,
        IReadOnlyDictionary<string, string> headers,
        string partPath,
        long totalBytes,
        long adaptiveChunkSize,
        IProgress<DownloadProgress>? progress,
        string jobId,
        CancellationToken cancellationToken)
    {

        var ranges = new List<(int Index, long Start, long End)>();
        int idx = 0;
        for (long offset = 0; offset < totalBytes; offset += adaptiveChunkSize)
        {
            long end = Math.Min(offset + adaptiveChunkSize - 1, totalBytes - 1);
            ranges.Add((idx++, offset, end));
        }

        long downloadedBytes = 0;
        var sw = Stopwatch.StartNew();
        int maxCap = 64;
        using var gate = new AdaptiveChannelGate(initialChannels: Math.Min(32, maxCap), minChannels: 8, maxChannels: maxCap);

        using SafeFileHandle handle = File.OpenHandle(partPath, FileMode.Create, FileAccess.Write, FileShare.Write, FileOptions.Asynchronous);
        RandomAccess.SetLength(handle, totalBytes);

        var deferredChunks = new ConcurrentBag<(int Index, long Start, long End)>();
        var workers = ranges.Select(async chunk =>
        {
            await gate.WaitAsync(cancellationToken);
            var itemSw = Stopwatch.StartNew();
            try
            {
                bool throttled;
                try { throttled = await DownloadChunkWithRetryAsync(client, url, headers, handle, chunk.Start, chunk.End, gate, cancellationToken); }
                catch (Exception ex) when (ex is not RangeNotHonoredException && (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested))
                {
                    deferredChunks.Add(chunk);
                    return;
                }
                if (!throttled) gate.ReportSuccess(itemSw.ElapsedMilliseconds);

                long current = Interlocked.Add(ref downloadedBytes, chunk.End - chunk.Start + 1);
                double elapsed = Math.Max(0.2, sw.Elapsed.TotalSeconds);
                double mbps = (current * 8.0) / (elapsed * 1_000_000.0);
                double pct = Math.Min(100.0, Math.Round((double)current / totalBytes * 100, 1));
                progress?.Report(new DownloadProgress(jobId, JobState.Downloading, (int)(current / 1024), (int)(totalBytes / 1024), pct,
                    $"{gate.CurrentLimit} Kanal • {mbps:F0} Mbps • İndiriliyor (%{pct:F1})"));
            }
            finally
            {
                gate.Release();
            }
        });

        await Task.WhenAll(workers);

        // Başarısız parçalar sonraki turlarda (3 / 15 / 45 sn) yeniden denenir; diğer parçalar beklemez.
        var pendingChunks = deferredChunks.OrderBy(c => c.Start).ToList();
        foreach (int waitSec in new[] { 3, 15, 45 })
        {
            if (pendingChunks.Count == 0) break;
            progress?.Report(new DownloadProgress(jobId, JobState.Downloading, (int)(downloadedBytes / 1024), (int)(totalBytes / 1024),
                Math.Min(100.0, Math.Round((double)downloadedBytes / totalBytes * 100, 1)), $"{pendingChunks.Count} parça gelmedi; {waitSec} sn sonra yeniden deneniyor…"));
            await Task.Delay(TimeSpan.FromSeconds(waitSec), cancellationToken);
            var still = new ConcurrentBag<(int Index, long Start, long End)>();
            using var retryGate = new SemaphoreSlim(8);
            await Task.WhenAll(pendingChunks.Select(async chunk =>
            {
                await retryGate.WaitAsync(cancellationToken);
                try
                {
                    await DownloadChunkWithRetryAsync(client, url, headers, handle, chunk.Start, chunk.End, gate, cancellationToken);
                    Interlocked.Add(ref downloadedBytes, chunk.End - chunk.Start + 1);
                }
                catch (RangeNotHonoredException) { throw; }
                catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested) { still.Add(chunk); }
                finally { retryGate.Release(); }
            }));
            pendingChunks = still.OrderBy(c => c.Start).ToList();
        }
        if (pendingChunks.Count > 0)
            throw new IOException($"{pendingChunks.Count} parça birkaç turda da indirilemedi.");
        _logger.LogInformation("Job {JobId}: {Bytes} bayt adaptif {Threads} kanal ile indirildi.", jobId, totalBytes, gate.CurrentLimit);
    }

    private static void TryDelete(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); } catch { /* yok say */ }
    }

    private sealed class RangeNotHonoredException : Exception
    {
        public RangeNotHonoredException() : base("Sunucu Range isteğini yok saydı.") { }
    }

    public async Task<string> DownloadHlsSegmentsAsync(
        IReadOnlyList<HlsSegment> segments,
        IReadOnlyDictionary<string, string> headers,
        string workingDirectory,
        IProgress<DownloadProgress>? progress,
        string jobId,
        CancellationToken cancellationToken)
    {
        if (segments.Count == 0)
            throw new InvalidOperationException("HLS segment listesi boş.");

        Directory.CreateDirectory(workingDirectory);
        var client = _httpClientFactory.CreateClient("HighSpeedMediaClient");
        var segmentPaths = new ConcurrentDictionary<int, string>();
        int completed = 0;
        long totalBytes = 0;
        var sw = Stopwatch.StartNew();

        // 32 kanal ile başla, hatasız akışta 64 kanala kadar çık; 429/503 veya yavaşlıkta otomatik düşür
        int initial = Math.Min(32, Math.Max(8, segments.Count));
        using var gate = new AdaptiveChannelGate(initialChannels: initial, minChannels: 8, maxChannels: 64);

        // Bozuk bir kanal/segment diğerlerini durdurmaz: 4 denemede inmeyen segment sona bırakılır ve
        // indirme bittikten sonra 3 / 15 / 45 sn arayla yeniden denenir (Android sürümündeki gibi).
        var deferred = new ConcurrentBag<HlsSegment>();
        var workers = segments.Select(async seg =>
        {
            await gate.WaitAsync(cancellationToken);
            var segSw = Stopwatch.StartNew();
            try
            {
                string localPath = Path.Combine(workingDirectory, $"seg_{seg.Index:D5}.ts");
                long bytes = 0;
                // TB-5: yalnızca tamamlanmış segment yeniden kullanılır; yarım kalanlar .part olarak kalır ve üzerine yazılır.
                if (!File.Exists(localPath) || new FileInfo(localPath).Length == 0)
                {
                    try { bytes = await DownloadSegmentWithRetryAsync(client, seg, headers, localPath, gate, cancellationToken); }
                    catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
                    {
                        if (ex is NotSupportedException) throw;
                        deferred.Add(seg);
                        return;
                    }
                }
                else
                {
                    bytes = new FileInfo(localPath).Length;
                }
                segmentPaths[seg.Index] = localPath;
                gate.ReportSuccess(segSw.ElapsedMilliseconds);

                long curBytes = Interlocked.Add(ref totalBytes, bytes);
                int done = Interlocked.Increment(ref completed);
                double elapsed = Math.Max(0.2, sw.Elapsed.TotalSeconds);
                double mbps = (curBytes * 8.0) / (elapsed * 1_000_000.0);
                double pct = Math.Round((double)done / segments.Count * 100, 1);

                progress?.Report(new DownloadProgress(
                    jobId,
                    JobState.Downloading,
                    done,
                    segments.Count,
                    pct,
                    $"{gate.CurrentLimit} Kanal • {mbps:F0} Mbps • HLS ({done}/{segments.Count})"));
            }
            finally
            {
                gate.Release();
            }
        });

        await Task.WhenAll(workers);

        var pending = deferred.OrderBy(x => x.Index).ToList();
        foreach (int waitSec in new[] { 3, 15, 45 })
        {
            if (pending.Count == 0) break;
            progress?.Report(new DownloadProgress(jobId, JobState.Downloading, completed, segments.Count, Math.Round((double)completed / segments.Count * 100, 1),
                $"{pending.Count} parça sunucudan gelmedi; {waitSec} sn sonra yeniden deneniyor…"));
            await Task.Delay(TimeSpan.FromSeconds(waitSec), cancellationToken);
            var still = new ConcurrentBag<HlsSegment>();
            using var retryGate = new SemaphoreSlim(8);
            await Task.WhenAll(pending.Select(async seg =>
            {
                await retryGate.WaitAsync(cancellationToken);
                try
                {
                    string localPath = Path.Combine(workingDirectory, $"seg_{seg.Index:D5}.ts");
                    long bytes = await DownloadSegmentWithRetryAsync(client, seg, headers, localPath, gate, cancellationToken);
                    segmentPaths[seg.Index] = localPath;
                    Interlocked.Add(ref totalBytes, bytes);
                    Interlocked.Increment(ref completed);
                }
                catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested) { still.Add(seg); }
                finally { retryGate.Release(); }
            }));
            pending = still.OrderBy(x => x.Index).ToList();
        }
        if (pending.Count > 0)
            throw new HttpRequestException($"{pending.Count} segment birkaç turda da indirilemedi (ilk: #{pending[0].Index}).");

        // Segmentleri ikili (binary) birleştir; sahte PNG/GIF/JPG başlıklarını (0x47 TS sync öncesi) otomatik temizle
        var ordered = segments.OrderBy(s => s.Index).ToList();
        bool isFmp4 = false;
        bool isAdtsAac = false;
        bool isTs = false;
        if (ordered.Count > 0 && segmentPaths.TryGetValue(ordered[0].Index, out var firstFile) && File.Exists(firstFile))
        {
            byte[] probe = new byte[8192];
            await using var pf = File.OpenRead(firstFile);
            int pn = await pf.ReadAsync(probe, cancellationToken);
            if (pn >= 8)
            {
                string box = System.Text.Encoding.ASCII.GetString(probe, 4, 4);
                if (box is "ftyp" or "styp" or "sidx" or "moof" or "moov") isFmp4 = true;
                else if (probe[0] == 0xFF && (probe[1] & 0xF0) == 0xF0) isAdtsAac = true;
                else if (probe[0] == 0x47 || FindMpegTsSyncOffset(probe, pn) > 0) isTs = true;
            }
        }

        string ext = isFmp4 ? ".mp4" : isAdtsAac ? ".aac" : isTs ? ".ts" : ".bin";
        string combinedPath = Path.Combine(workingDirectory, "combined_stream" + ext);
        byte[] streamBuf = new byte[512 * 1024];
        await using (var outStream = new FileStream(combinedPath, FileMode.Create, FileAccess.Write, FileShare.None, 1024 * 1024, useAsync: true))
        {
            foreach (var seg in ordered)
            {
                if (segmentPaths.TryGetValue(seg.Index, out var segFile) && File.Exists(segFile))
                {
                    await using var inStream = new FileStream(segFile, FileMode.Open, FileAccess.Read, FileShare.Read, 512 * 1024, useAsync: true);
                    int firstRead = await inStream.ReadAsync(streamBuf.AsMemory(0, streamBuf.Length), cancellationToken);
                    if (firstRead > 0)
                    {
                        int offset = isTs ? FindMpegTsSyncOffset(streamBuf, firstRead) : 0;
                        await outStream.WriteAsync(streamBuf.AsMemory(offset, firstRead - offset), cancellationToken);
                        int read;
                        while ((read = await inStream.ReadAsync(streamBuf.AsMemory(0, streamBuf.Length), cancellationToken)) > 0)
                        {
                            await outStream.WriteAsync(streamBuf.AsMemory(0, read), cancellationToken);
                        }
                    }
                }
            }
        }

        return combinedPath;
    }

    public static int FindMpegTsSyncOffset(byte[] data, int length)
    {
        if (length == 0 || data[0] == 0x47) return 0;
        int limit = Math.Min(8192, length - 377);
        for (int i = 1; i <= limit; i++)
        {
            if (data[i] == 0x47 && data[i + 188] == 0x47 && data[i + 376] == 0x47)
                return i;
        }
        return 0;
    }

    private static async Task<(bool SupportsRange, long TotalBytes)> ProbeRangeSupportAsync(
        HttpClient client,
        Uri url,
        IReadOnlyDictionary<string, string> headers,
        CancellationToken ct)
    {
        // TB-8: HEAD'i reddeden (405/403) sunucularda durum kodu kontrol edilmeden "range yok" sayılıyordu.
        try
        {
            using var head = new HttpRequestMessage(HttpMethod.Head, url);
            foreach (var kv in headers) head.Headers.TryAddWithoutValidation(kv.Key, kv.Value);
            using var resp = await client.SendAsync(head, HttpCompletionOption.ResponseHeadersRead, ct);
            if (resp.IsSuccessStatusCode)
            {
                bool accepts = resp.Headers.AcceptRanges.Contains("bytes", StringComparer.OrdinalIgnoreCase);
                long len = resp.Content.Headers.ContentLength ?? 0;
                if (accepts && len > 0) return (true, len);
            }
        }
        catch (HttpRequestException) { /* GET ile yokla */ }

        using var get = new HttpRequestMessage(HttpMethod.Get, url);
        foreach (var kv in headers) get.Headers.TryAddWithoutValidation(kv.Key, kv.Value);
        get.Headers.Range = new RangeHeaderValue(0, 0);
        using var gresp = await client.SendAsync(get, HttpCompletionOption.ResponseHeadersRead, ct);
        if (gresp.StatusCode == HttpStatusCode.PartialContent)
        {
            long? total = gresp.Content.Headers.ContentRange?.Length;
            return (total is > 0, total ?? 0);
        }
        gresp.EnsureSuccessStatusCode();
        return (false, gresp.Content.Headers.ContentLength ?? 0);
    }

    private static async Task<bool> DownloadChunkWithRetryAsync(
        HttpClient client,
        Uri url,
        IReadOnlyDictionary<string, string> headers,
        SafeFileHandle handle,
        long start,
        long end,
        AdaptiveChannelGate gate,
        CancellationToken ct)
    {
        bool hadThrottle = false;
        for (int attempt = 1; attempt <= 4; attempt++)
        {
            try
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, url);
                foreach (var kv in headers) req.Headers.TryAddWithoutValidation(kv.Key, kv.Value);
                req.Headers.Range = new RangeHeaderValue(start, end);

                // Takılma bekçisi: 8 sn hiç veri gelmezse bağlantı kesilip yeniden denenir (hız 0'a düşmesin).
                using var stall = CancellationTokenSource.CreateLinkedTokenSource(ct);
                stall.CancelAfter(StallTimeout * 2);
                using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, stall.Token);
                if (resp.StatusCode == HttpStatusCode.TooManyRequests || resp.StatusCode == HttpStatusCode.ServiceUnavailable)
                {
                    hadThrottle = true;
                    gate.ReportThrottle();
                    throw new HttpRequestException($"HTTP {(int)resp.StatusCode}");
                }
                resp.EnsureSuccessStatusCode();
                // TB-3: 200 + tam gövdeyi parçanın ofsetine yazmak dosyayı bozar.
                if (resp.StatusCode != HttpStatusCode.PartialContent) throw new RangeNotHonoredException();
                var cr = resp.Content.Headers.ContentRange;
                if (cr is { From: not null } && (cr.From != start || cr.To != end))
                    throw new IOException("Sunucu farklı bir bayt aralığı döndürdü.");

                await using var stream = await resp.Content.ReadAsStreamAsync(stall.Token);
                byte[] buffer = new byte[IoBufferBytes];
                long expected = end - start + 1;
                long writeOffset = start;
                int read;
                stall.CancelAfter(StallTimeout);
                while (writeOffset - start < expected &&
                       (read = await stream.ReadAsync(buffer.AsMemory(0, (int)Math.Min(buffer.Length, expected - (writeOffset - start))), stall.Token)) > 0)
                {
                    stall.CancelAfter(StallTimeout);
                    await RandomAccess.WriteAsync(handle, buffer.AsMemory(0, read), writeOffset, ct);
                    writeOffset += read;
                }
                if (writeOffset - start != expected)
                    throw new IOException($"Parça eksik indi ({writeOffset - start}/{expected}).");
                return hadThrottle;
            }
            catch (RangeNotHonoredException) { throw; }
            catch when (attempt < 4 && !ct.IsCancellationRequested)
            {
                if (!hadThrottle) gate.ReportThrottle();
                await Task.Delay(TimeSpan.FromMilliseconds(250 * Math.Pow(2, attempt - 1) + Random.Shared.Next(50, 150)), ct);
            }
        }
        return hadThrottle;
    }

    private static async Task<long> DownloadSegmentWithRetryAsync(
        HttpClient client,
        HlsSegment seg,
        IReadOnlyDictionary<string, string> headers,
        string path,
        AdaptiveChannelGate gate,
        CancellationToken ct)
    {
        Uri url = seg.Url;
        string partPath = path + ".part";
        for (int attempt = 1; attempt <= 4; attempt++)
        {
            try
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, url);
                foreach (var kv in headers) req.Headers.TryAddWithoutValidation(kv.Key, kv.Value);
                // TB-14: #EXT-X-BYTERANGE segmentleri yalnızca kendi bayt aralığını ister.
                if (seg.ByteRangeLength is long brLen)
                    req.Headers.Range = new RangeHeaderValue(seg.ByteRangeStart ?? 0, (seg.ByteRangeStart ?? 0) + brLen - 1);
                using var stall = CancellationTokenSource.CreateLinkedTokenSource(ct);
                stall.CancelAfter(StallTimeout * 2);
                using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, stall.Token);
                if (resp.StatusCode == HttpStatusCode.TooManyRequests || resp.StatusCode == HttpStatusCode.ServiceUnavailable)
                {
                    gate.ReportThrottle();
                    throw new HttpRequestException($"HTTP {(int)resp.StatusCode}");
                }
                resp.EnsureSuccessStatusCode();
                if (seg.ByteRangeLength is not null && resp.StatusCode != HttpStatusCode.PartialContent)
                    throw new NotSupportedException("Sunucu HLS bayt aralığı isteğini desteklemiyor.");

                long length;
                long? expectedLength = resp.Content.Headers.ContentLength;
                await using (var input = await resp.Content.ReadAsStreamAsync(stall.Token))
                await using (var output = new FileStream(partPath, FileMode.Create, FileAccess.Write, FileShare.None, IoBufferBytes, useAsync: true))
                {
                    var buf = new byte[IoBufferBytes];
                    int n;
                    stall.CancelAfter(StallTimeout);
                    while ((n = await input.ReadAsync(buf.AsMemory(0, buf.Length), stall.Token)) > 0)
                    {
                        stall.CancelAfter(StallTimeout);
                        await output.WriteAsync(buf.AsMemory(0, n), ct);
                    }
                    length = output.Length;
                }
                if (length == 0 || (expectedLength is long el && el != length))
                    throw new IOException("Segment yarıda kesildi.");
                File.Move(partPath, path, overwrite: true);
                return length;
            }
            catch (NotSupportedException) { TryDelete(partPath); throw; }
            catch when (attempt < 4 && !ct.IsCancellationRequested)
            {
                TryDelete(partPath);
                gate.ReportThrottle();
                await Task.Delay(TimeSpan.FromMilliseconds(250 * Math.Pow(2, attempt - 1) + Random.Shared.Next(50, 150)), ct);
            }
        }
        TryDelete(partPath);
        // TB-10: hata mesajında sorgu dizesi (token) yer almaz.
        throw new HttpRequestException($"Segment indirilemedi: {url.GetLeftPart(UriPartial.Path)}");
    }

    private static async Task DownloadSingleStreamAsync(
        HttpClient client,
        Uri url,
        IReadOnlyDictionary<string, string> headers,
        string path,
        long knownTotal,
        IProgress<DownloadProgress>? progress,
        string jobId,
        CancellationToken ct)
    {
        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        foreach (var kv in headers) req.Headers.TryAddWithoutValidation(kv.Key, kv.Value);
        using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
        resp.EnsureSuccessStatusCode();
        long expected = resp.Content.Headers.ContentLength ?? knownTotal;
        await using var input = await resp.Content.ReadAsStreamAsync(ct);
        await using var output = new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.None, IoBufferBytes, useAsync: true);
        // TB-12: tek akışta da bayt bazlı ilerleme.
        byte[] buffer = new byte[IoBufferBytes];
        long done = 0;
        int read;
        var lastReport = Stopwatch.StartNew();
        while ((read = await input.ReadAsync(buffer, ct)) > 0)
        {
            await output.WriteAsync(buffer.AsMemory(0, read), ct);
            done += read;
            if (progress != null && lastReport.ElapsedMilliseconds > 200)
            {
                lastReport.Restart();
                double pct = expected > 0 ? Math.Min(99.9, Math.Round(done * 100.0 / expected, 1)) : 0;
                progress.Report(new DownloadProgress(jobId, JobState.Downloading, (int)(done / 1024), (int)(Math.Max(expected, done) / 1024), pct,
                    expected > 0 ? $"Tek bağlantı • %{pct:F1}" : $"Tek bağlantı • {done / 1048576} MB"));
            }
        }
        if (expected > 0 && done != expected)
            throw new IOException($"Bağlantı yarıda kesildi ({done}/{expected} bayt).");
    }

    /// <summary>
    /// AIMD (Additive Increase / Multiplicative Decrease) adaptif eşzamanlılık kapısı.
    /// </summary>
    private sealed class AdaptiveChannelGate : IDisposable
    {
        private readonly SemaphoreSlim _semaphore;
        private readonly int _min;
        private readonly int _max;
        private readonly object _lock = new();
        private int _currentLimit;
        private int _activeCount;
        private int _successStreak;

        public int CurrentLimit => Volatile.Read(ref _currentLimit);

        public AdaptiveChannelGate(int initialChannels, int minChannels, int maxChannels)
        {
            _min = minChannels;
            _max = maxChannels;
            _currentLimit = Math.Clamp(initialChannels, minChannels, maxChannels);
            _semaphore = new SemaphoreSlim(_max, _max);
        }

        public async Task WaitAsync(CancellationToken ct)
        {
            while (true)
            {
                await _semaphore.WaitAsync(ct);
                lock (_lock)
                {
                    if (_activeCount < _currentLimit)
                    {
                        _activeCount++;
                        return;
                    }
                }
                _semaphore.Release();
                await Task.Delay(25, ct);
            }
        }

        public void Release()
        {
            lock (_lock)
            {
                if (_activeCount > 0) _activeCount--;
            }
            _semaphore.Release();
        }

        public void ReportSuccess(long elapsedMs)
        {
            lock (_lock)
            {
                // Yavaş bağlantılarda (>2.5 sn/parça) kanalı gereksiz şişirme; hızlı bağlantıda 64'e çıkar
                if (elapsedMs > 2500) return;
                _successStreak++;
                if (_successStreak >= 10 && _currentLimit < _max)
                {
                    _currentLimit = Math.Min(_max, _currentLimit + 4);
                    _successStreak = 0;
                }
            }
        }

        public void ReportThrottle()
        {
            lock (_lock)
            {
                _successStreak = 0;
                _currentLimit = Math.Max(_min, _currentLimit / 2);
            }
        }

        public void Dispose() => _semaphore.Dispose();
    }
}
