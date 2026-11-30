using System.Diagnostics;
using System.Globalization;
using System.Text;
using VideoFetcher.Core.Services;
using VideoFetcher.Infrastructure.Bootstrap;

namespace VideoFetcher.Infrastructure.Media;

/// <summary>
/// Yeni özellikler için ffmpeg/ffprobe yardımcıları: ses çözme (altyazı eşitleme, giriş bulma), süre, bölüm
/// işaretleri (VLC), gömülü altyazıyı okuma, küçültme (H.265).
/// </summary>
public static class FfmpegTools
{
    public static string Resolve(string exeName, string fallback)
    {
        var candidates = new[]
        {
            Path.Combine(ToolBootstrapService.ToolsDirectory, exeName),
            Path.Combine(AppContext.BaseDirectory, "tools", exeName),
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Microsoft", "WinGet", "Links", exeName),
        };
        foreach (var c in candidates) if (File.Exists(c)) return c;
        return fallback;
    }

    public static string Ffmpeg => Resolve("ffmpeg.exe", "ffmpeg");
    public static string Ffprobe => Resolve("ffprobe.exe", "ffprobe");

    /// <summary>ffmpeg'i çalıştırır; hata kodunda son stderr satırıyla hata fırlatır.</summary>
    public static async Task RunAsync(IEnumerable<string> args, CancellationToken ct, IProgress<double>? progress = null, double durationSec = 0)
    {
        var psi = new ProcessStartInfo { FileName = Ffmpeg, RedirectStandardError = true, UseShellExecute = false, CreateNoWindow = true };
        foreach (var a in args) psi.ArgumentList.Add(a);
        using var p = new Process { StartInfo = psi };
        p.Start();
        await using var reg = ct.Register(() => { try { if (!p.HasExited) p.Kill(true); } catch { } });
        var tail = new Queue<string>();
        string? line;
        while ((line = await p.StandardError.ReadLineAsync(ct)) is not null)
        {
            if (tail.Count >= 8) tail.Dequeue();
            tail.Enqueue(line);
            if (progress is not null && durationSec > 0)
            {
                int i = line.IndexOf("time=", StringComparison.Ordinal);
                if (i >= 0 && TimeSpan.TryParse(line.Substring(i + 5, Math.Min(11, line.Length - i - 5)), CultureInfo.InvariantCulture, out var t))
                    progress.Report(Math.Clamp(t.TotalSeconds / durationSec, 0, 1));
            }
        }
        await p.WaitForExitAsync(ct);
        if (p.ExitCode != 0) throw new InvalidOperationException($"FFmpeg ({p.ExitCode}): {tail.LastOrDefault()}");
    }

    private static async Task<string> ProbeAsync(string args, CancellationToken ct)
    {
        var psi = new ProcessStartInfo { FileName = Ffprobe, Arguments = args, RedirectStandardOutput = true, UseShellExecute = false, CreateNoWindow = true };
        using var p = Process.Start(psi);
        if (p is null) return "";
        string s = await p.StandardOutput.ReadToEndAsync(ct);
        await p.WaitForExitAsync(ct);
        return s.Trim();
    }

    public static async Task<long> DurationMsAsync(string file, CancellationToken ct)
    {
        try
        {
            string s = await ProbeAsync($"-v error -show_entries format=duration -of csv=p=0 \"{file}\"", ct);
            return double.TryParse(s, NumberStyles.Float, CultureInfo.InvariantCulture, out double d) ? (long)(d * 1000) : 0;
        }
        catch (OperationCanceledException) { throw; }
        catch { return 0; }
    }

    /// <summary>(yükseklik, kodek, toplam bit hızı).</summary>
    public static async Task<(int Height, string Codec, long BitRate)> VideoInfoAsync(string file, CancellationToken ct)
    {
        try
        {
            string s = await ProbeAsync($"-v error -select_streams v:0 -show_entries stream=height,codec_name:format=bit_rate -of default=nw=1 \"{file}\"", ct);
            int h = 0; string codec = ""; long br = 0;
            foreach (var l in s.Split('\n', StringSplitOptions.TrimEntries))
            {
                if (l.StartsWith("height=")) int.TryParse(l[7..], out h);
                else if (l.StartsWith("codec_name=")) codec = l[11..];
                else if (l.StartsWith("bit_rate=")) long.TryParse(l[9..], out br);
            }
            return (h, codec, br);
        }
        catch (OperationCanceledException) { throw; }
        catch { return (0, "", 0); }
    }

    /// <summary>
    /// [fromMs, fromMs+lengthMs) aralığındaki sesi tek kanal 16 bit PCM olarak çözer ve parça parça [sink]'e verir
    /// (ptsUs: parçanın ilk örneğinin dosyadaki zamanı).
    /// </summary>
    public static async Task ReadPcmAsync(string file, long fromMs, long lengthMs, int rate, Action<short[], int, long> sink, CancellationToken ct)
    {
        var psi = new ProcessStartInfo { FileName = Ffmpeg, RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false, CreateNoWindow = true };
        foreach (var a in new[] { "-v", "error", "-ss", (fromMs / 1000.0).ToString("0.###", CultureInfo.InvariantCulture), "-t", (lengthMs / 1000.0).ToString("0.###", CultureInfo.InvariantCulture),
                     "-i", file, "-vn", "-sn", "-ac", "1", "-ar", rate.ToString(CultureInfo.InvariantCulture), "-f", "s16le", "-" })
            psi.ArgumentList.Add(a);
        using var p = new Process { StartInfo = psi };
        p.Start();
        await using var reg = ct.Register(() => { try { if (!p.HasExited) p.Kill(true); } catch { } });
        _ = p.StandardError.ReadToEndAsync(ct);
        var stream = p.StandardOutput.BaseStream;
        var buf = new byte[65536];
        var shorts = new short[32768];
        long samples = 0;
        int carry = -1;
        while (true)
        {
            int n = await stream.ReadAsync(buf.AsMemory(0, buf.Length), ct);
            if (n <= 0) break;
            int count = 0, i = 0;
            if (carry >= 0 && n > 0) { shorts[count++] = (short)(carry | (buf[0] << 8)); i = 1; carry = -1; }
            for (; i + 1 < n; i += 2) shorts[count++] = (short)(buf[i] | (buf[i + 1] << 8));
            if (i < n) carry = buf[i];
            long ptsUs = fromMs * 1000 + samples * 1_000_000L / rate;
            sink(shorts, count, ptsUs);
            samples += count;
        }
        await p.WaitForExitAsync(ct);
    }

    /// <summary>Giriş/jenerik için bir aralığın parmak izi.</summary>
    public static async Task<AudioFingerprint.Print?> FingerprintAsync(string file, long fromMs, long toMs, CancellationToken ct)
    {
        try
        {
            var fp = new AudioFingerprint(AudioFingerprint.Rate, 1);
            await ReadPcmAsync(file, fromMs, toMs - fromMs, AudioFingerprint.Rate, (s, n, pts) => fp.Feed(s, n, pts), ct);
            var r = fp.Result();
            return r.Count > 100 ? r : null;
        }
        catch (OperationCanceledException) { throw; }
        catch { return null; }
    }

    /// <summary>Altyazı eşitleme için konuşma pencereleri: videonun %20, %50, %80'inden [spanMs] uzunluğunda.</summary>
    public static async Task<IReadOnlyList<SubtitleSync.Window>> SpeechWindowsAsync(string file, long durationMs, long spanMs, CancellationToken ct)
    {
        var spans = new List<(long From, long To)>();
        if (durationMs <= 0) spans.Add((0L, spanMs * 3));
        else if (durationMs <= spanMs * 4) spans.Add((0L, durationMs));
        else foreach (double pct in new[] { 0.2, 0.5, 0.8 }) { long c = (long)(durationMs * pct); spans.Add((c - spanMs / 2, c + spanMs / 2)); }
        var outList = new List<SubtitleSync.Window>();
        foreach (var (from, to) in spans)
        {
            var meter = new SubtitleSync.SpeechMeter(16_000, 1);
            try { await ReadPcmAsync(file, Math.Max(0, from), to - Math.Max(0, from), 16_000, (s, n, pts) => meter.Feed(s, n, pts), ct); }
            catch (OperationCanceledException) { throw; }
            catch { continue; }
            var w = meter.GetWindow(Math.Max(0, from), to);
            if (w is not null) outList.Add(w);
        }
        return outList;
    }

    /// <summary>Videonun içindeki altyazı izleri (dil, satırlar). Bölüm izi (chapter) atlanır.</summary>
    public static async Task<List<(string Lang, List<SubtitleCue> Cues)>> EmbeddedSubtitlesAsync(string file, CancellationToken ct)
    {
        var result = new List<(string, List<SubtitleCue>)>();
        try
        {
            string s = await ProbeAsync($"-v error -select_streams s -show_entries stream=index:stream_tags=language -of csv=p=0 \"{file}\"", ct);
            int k = 0;
            foreach (var row in s.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).Take(6))
            {
                string lang = row.Contains(',') ? row[(row.IndexOf(',') + 1)..] : "und";
                string tmp = Path.Combine(Path.GetTempPath(), $"vf_sub_{Guid.NewGuid():N}.srt");
                try
                {
                    await RunAsync(["-y", "-v", "error", "-i", file, "-map", $"0:s:{k}", "-f", "srt", tmp], ct);
                    var cues = SubtitleText.Parse(await File.ReadAllTextAsync(tmp, ct));
                    if (cues.Count >= 3 && !cues.All(c => ChapterNames.Contains(c.Text.Trim()))) result.Add((NormalizeLang(lang), cues));
                }
                catch (OperationCanceledException) { throw; }
                catch { }
                finally { try { File.Delete(tmp); } catch { } }
                k++;
            }
        }
        catch (OperationCanceledException) { throw; }
        catch { }
        return result;
    }

    public static readonly HashSet<string> ChapterNames = ["Başlangıç", "Giriş", "Bölüm", "Jenerik", "Sahne sonu", "Önceki bölümlerde"];

    public static string NormalizeLang(string raw)
    {
        string s = raw.Trim().ToLowerInvariant();
        if (s.StartsWith("tr") || s.StartsWith("tur")) return "tr";
        if (s.StartsWith("en")) return "en";
        if (s is "ger" or "deu" or "de") return "de";
        if (s is "fre" or "fra" or "fr") return "fr";
        if (s is "spa" or "es") return "es";
        return s.Length == 2 ? s : "und";
    }

    /// <summary>
    /// Bölüm işaretleri (Giriş, Bölüm, Jenerik): VLC, MPC-HC, PotPlayer "sonraki bölüm" ile girişi atlar.
    /// ffmpeg FFMETADATA ile yazılır (kopyasız akış kopyası; dosya yerinde değiştirilir).
    /// </summary>
    public static async Task<bool> AddChaptersAsync(string file, IReadOnlyList<(long StartMs, string Title)> chapters, long durationMs, CancellationToken ct)
    {
        if (chapters.Count < 2 || durationMs <= 0) return false;
        string meta = Path.Combine(Path.GetTempPath(), $"vf_chap_{Guid.NewGuid():N}.txt");
        string tmp = Path.Combine(Path.GetDirectoryName(file)!, $".vf_chap_{Guid.NewGuid():N}{Path.GetExtension(file)}");
        try
        {
            var sb = new StringBuilder(";FFMETADATA1\n");
            for (int i = 0; i < chapters.Count; i++)
            {
                long end = i + 1 < chapters.Count ? chapters[i + 1].StartMs : durationMs;
                sb.Append("[CHAPTER]\nTIMEBASE=1/1000\n")
                  .Append("START=").Append(chapters[i].StartMs).Append('\n')
                  .Append("END=").Append(Math.Max(chapters[i].StartMs + 1, end)).Append('\n')
                  .Append("title=").Append(chapters[i].Title.Replace("=", "\\=").Replace(";", "\\;")).Append('\n');
            }
            await File.WriteAllTextAsync(meta, sb.ToString(), new UTF8Encoding(false), ct);
            await RunAsync(["-y", "-v", "error", "-i", file, "-f", "ffmetadata", "-i", meta, "-map", "0", "-map_metadata", "0", "-map_chapters", "1", "-c", "copy", "-movflags", "+faststart", tmp], ct);
            if (!File.Exists(tmp) || new FileInfo(tmp).Length < new FileInfo(file).Length * 0.9) return false;
            File.Move(tmp, file, overwrite: true);
            return true;
        }
        finally
        {
            try { File.Delete(meta); } catch { }
            try { if (File.Exists(tmp)) File.Delete(tmp); } catch { }
        }
    }

    /// <summary>Altyazıyı ayrı iz olarak (mov_text) gömer; dosya yerinde değiştirilir.</summary>
    public static async Task<bool> EmbedSubtitleInPlaceAsync(string file, string srtPath, string lang3, string title, CancellationToken ct)
    {
        string tmp = Path.Combine(Path.GetDirectoryName(file)!, $".vf_sub_{Guid.NewGuid():N}{Path.GetExtension(file)}");
        try
        {
            await RunAsync(["-y", "-v", "error", "-i", file, "-i", srtPath, "-map", "0", "-map", "1:0", "-c", "copy", "-c:s", "mov_text",
                $"-metadata:s:s:{await SubtitleStreamCountAsync(file, ct)}", $"language={lang3}", "-movflags", "+faststart", tmp], ct);
            if (!File.Exists(tmp) || new FileInfo(tmp).Length < new FileInfo(file).Length * 0.9) return false;
            File.Move(tmp, file, overwrite: true);
            return true;
        }
        finally { try { if (File.Exists(tmp)) File.Delete(tmp); } catch { } }
    }

    private static async Task<int> SubtitleStreamCountAsync(string file, CancellationToken ct)
    {
        string s = await ProbeAsync($"-v error -select_streams s -show_entries stream=index -of csv=p=0 \"{file}\"", ct);
        return s.Split('\n', StringSplitOptions.RemoveEmptyEntries).Length;
    }

    /// <summary>
    /// Küçült (H.265): hedef bit hızı her zaman kaynağın altında; zaten iyi sıkıştırılmışsa yapılmaz (dosyayı asla
    /// büyütmez). Önce donanım kodlayıcı (NVENC/QSV/AMF), olmazsa libx265. Ses ve altyazı kopyalanır.
    /// </summary>
    public static async Task<string> ShrinkAsync(string input, string output, IProgress<double>? progress, CancellationToken ct)
    {
        long size = new FileInfo(input).Length;
        long dur = await DurationMsAsync(input, ct);
        var (height, codec, br) = await VideoInfoAsync(input, ct);
        var decision = ShrinkPlan.Decide(size, dur, height, codec.Contains("hevc") || codec.Contains("h265"), br > 0 ? br : null);
        if (decision.SkipReason is { } why) throw new InvalidOperationException(why);
        long vbps = decision.VideoBps;
        string k = (vbps / 1000).ToString(CultureInfo.InvariantCulture) + "k";
        string max = (vbps * 3 / 2 / 1000).ToString(CultureInfo.InvariantCulture) + "k";
        string buf = (vbps * 2 / 1000).ToString(CultureInfo.InvariantCulture) + "k";
        var encoders = new[] { "hevc_nvenc", "hevc_qsv", "hevc_amf", "libx265" };
        Exception? last = null;
        foreach (var enc in encoders)
        {
            var args = new List<string> { "-y", "-v", "info", "-i", input, "-map", "0:v:0", "-map", "0:a?", "-map", "0:s?", "-c:v", enc, "-b:v", k, "-maxrate", max, "-bufsize", buf };
            if (enc == "libx265") args.AddRange(["-preset", "fast", "-x265-params", "log-level=error"]);
            args.AddRange(["-tag:v", "hvc1", "-c:a", "copy", "-c:s", "copy", "-movflags", "+faststart", output]);
            try
            {
                await RunAsync(args, ct, progress, dur / 1000.0);
                if (new FileInfo(output).Length >= size)
                {
                    File.Delete(output);
                    throw new InvalidOperationException("Küçültülmüş dosya orijinalden küçük olmadı; orijinal korundu.");
                }
                return enc;
            }
            catch (OperationCanceledException) { throw; }
            catch (InvalidOperationException ex) when (ex.Message.StartsWith("Küçültülmüş")) { throw; }
            catch (Exception ex) { last = ex; try { File.Delete(output); } catch { } }
        }
        throw new InvalidOperationException("Küçültülemedi: " + (last?.Message ?? "kodlayıcı bulunamadı"));
    }
}
