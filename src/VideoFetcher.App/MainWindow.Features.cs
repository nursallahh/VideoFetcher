using System.Diagnostics;
using System.Net.Http;
using System.Text;
using System.Text.RegularExpressions;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using VideoFetcher.Core.Interfaces;
using VideoFetcher.Core.Models;
using VideoFetcher.Core.Services;
using VideoFetcher.Infrastructure.Media;
using VideoFetcher.Infrastructure.Settings;
using VideoFetcher.Infrastructure.Subtitles;
using Windows.ApplicationModel.DataTransfer;

namespace VideoFetcher.App;

/// <summary>
/// Android sürümünden taşınan özellikler: akıllı dosya adları ve dizi klasörleri, otomatik altyazı (site → tahmin →
/// internet), sese göre altyazı eşitleme, yalnızca altyazı indirme, indirilmiş videoya altyazı ekleme, giriş/jenerik
/// bulma + VLC bölüm işaretleri, uygulama içi oynatıcı, küçültme (H.265), depolama temizliği, panodan yakalama,
/// en hızlı kaynağı seçme, ayarlar.
/// </summary>
public sealed partial class MainWindow
{
    private static string OutDir => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyVideos), "VideoFetcher");
    private string? _lastClipboard;
    private bool _libraryBusy;

    // ---------------------------------------------------------------- adlandırma

    private static string QualityTag(MediaStreamCandidate c)
    {
        var m = Regex.Match(FormatQualityLabel(c), @"\d{3,4}p");
        if (m.Success) return m.Value;
        return FormatQualityLabel(c).StartsWith("4K") ? "2160p" : "Video";
    }

    /// <summary>"Dexter - S01E03 [1080p].mp4", dizilerde "Dexter\Sezon 01\" klasöründe.</summary>
    private static string BuildFinalPath(MediaStreamCandidate candidate, string extraTags)
    {
        var name = EpisodeName.Parse(candidate.Title);
        string display = string.IsNullOrWhiteSpace(name.Title) ? candidate.Title : name.Display();
        string dir = AppSettings.Current.SeriesFolders && name.Folder() is { } folder ? Path.Combine(OutDir, folder) : OutDir;
        Directory.CreateDirectory(dir);
        string tags = extraTags.Replace("_Trim", " (kırpılmış)").Replace("_Cinema", " (sinema)").Replace("_SDR", "");
        return UniquePath(Path.Combine(dir, $"{EpisodeName.SafeFileName(display)} [{QualityTag(candidate)}]{tags}.mp4"));
    }

    private static string FirstLang(string? tag) => (tag ?? "tr").Split(',')[0].Trim() is { Length: > 0 } l ? l : "tr";

    // ---------------------------------------------------------------- indirme sonu: altyazı + ad + giriş analizi

    /// <summary>
    /// Ham videoyu nihai adına taşır; altyazı seçildiyse (ya da otomatikse bulunursa) indirir, gerekirse sese göre
    /// eşitler, videoya gömer ve yanına .srt kaydeder. Sonra giriş/jenerik analizini arka planda başlatır.
    /// </summary>
    private async Task<(string FinalPath, string? SubLang, string? Note)> FinishOutputAsync(QueuedDownloadJob job, string rawVideoPath, string extraTags, CancellationToken ct)
    {
        var candidate = job.Candidate;
        string finalPath = BuildFinalPath(candidate, extraTags);
        List<SubtitleCue>? cues = null;
        string? lang = null, note = null;
        SubtitleCandidate? used = job.Subtitle;
        try
        {
            if (used is not null)
            {
                HudProgressLabel.Text = $"Altyazı indiriliyor ({used.Language.ToUpperInvariant()})...";
                cues = await DownloadCuesAsync(used, ct);
                lang = NormalizeSubLang(used.Language, cues);
            }
            else if (job.AutoSubLang is { } want)
            {
                HudProgressLabel.Text = $"{SubtitleText.LangName(want)} altyazı aranıyor (site → internet)...";
                var found = await AutoFindSubtitleAsync(candidate, job.PageSubtitles, rawVideoPath, want, ct);
                if (found is { } f) { cues = f.Cues; used = f.Source; lang = want; }
                else note = $"{SubtitleText.LangName(want)} altyazı bulunamadı";
            }
            if (cues is { Count: > 0 } && used is not null && used.SourceKind != "Siteİçi" && AppSettings.Current.AutoSyncSubtitles)
            {
                HudProgressLabel.Text = "Altyazı videonun sesine göre eşitleniyor...";
                long dur = await FfmpegTools.DurationMsAsync(rawVideoPath, ct);
                var r = await SubtitleSync.EstimateAdaptiveAsync(cues, dur, span => FfmpegTools.SpeechWindowsAsync(rawVideoPath, dur, span, ct));
                if (r is { Changes: true }) { cues = SubtitleSync.Apply(cues, r); note = "altyazı eşitlendi (" + r.Describe() + ")"; }
            }
        }
        catch (OperationCanceledException) { throw; }
        catch (Exception ex) { cues = null; note = "Altyazı indirilemedi: " + ex.Message; }

        if (cues is { Count: > 0 } && lang is not null && _engine is FfmpegConversionEngine ff)
        {
            string srt = Path.Combine(Path.GetTempPath(), $"sub_{Guid.NewGuid():N}.srt");
            try
            {
                await File.WriteAllTextAsync(srt, SubtitleText.ToSrt(cues), new UTF8Encoding(false), ct);
                HudProgressLabel.Text = $"Altyazı videoya ekleniyor ({SubtitleText.LangName(lang)})...";
                await ff.EmbedSoftSubtitleAsync(rawVideoPath, srt, SubtitleText.Iso3(lang), finalPath, ct);
                try { File.Delete(rawVideoPath); } catch { }
            }
            catch (OperationCanceledException) { throw; }
            catch
            {
                // Gömülemezse video altyazısız kaydedilir; .srt yine yanında olur.
                if (File.Exists(finalPath)) File.Delete(finalPath);
                File.Move(rawVideoPath, finalPath, overwrite: false);
            }
            // Yan .srt: gömülü izi göstermeyen oynatıcılar aynı adlı .srt'yi açar.
            try { File.Copy(srt, Path.Combine(Path.GetDirectoryName(finalPath)!, Path.GetFileNameWithoutExtension(finalPath) + $".{lang}.srt"), overwrite: true); } catch { }
            try { File.Delete(srt); } catch { }
        }
        else
        {
            File.Move(rawVideoPath, finalPath, overwrite: false);
            lang = null;
        }

        // Giriş / jenerik (dizi ve animelerde): arka planda, kullanıcıyı bekletmeden.
        string analyzed = finalPath;
        _ = Task.Run(async () => { try { await _intro.AnalyzeAsync(analyzed, CancellationToken.None); } catch { } });
        return (finalPath, lang, note);
    }

    private static string NormalizeSubLang(string raw, List<SubtitleCue> cues)
    {
        string l = FfmpegTools.NormalizeLang(raw);
        return l != "und" ? l : SubtitleText.DetectCues(cues) ?? "tr";
    }

    private async Task<List<SubtitleCue>> DownloadCuesAsync(SubtitleCandidate sub, CancellationToken ct)
    {
        if (!string.IsNullOrWhiteSpace(sub.InlineContent)) return SubtitleText.Parse(sub.InlineContent);
        string tmp = Path.Combine(Path.GetTempPath(), $"sub_{Guid.NewGuid():N}.srt");
        try
        {
            await _subtitles.DownloadToSrtAsync(sub, tmp, ct);
            return SubtitleText.Parse(await File.ReadAllTextAsync(tmp, ct));
        }
        finally { try { File.Delete(tmp); } catch { } }
    }

    /// <summary>Otomatik altyazı: sayfadaki (dili tutan) → akışın yanındaki tahmin → internet (karma + süre denetimi).</summary>
    private async Task<(List<SubtitleCue> Cues, SubtitleCandidate Source)?> AutoFindSubtitleAsync(
        MediaStreamCandidate candidate, IReadOnlyList<SubtitleCandidate> pageSubs, string? videoPath, string lang, CancellationToken ct)
    {
        // 1) Sayfada yakalananlar
        foreach (var s in pageSubs.Take(8))
        {
            try
            {
                var cues = await DownloadCuesAsync(s, ct);
                if (cues.Count < 3 || SubtitleText.LooksLikeThumbnails(string.Join("\n", cues.Take(5).Select(c => c.Text)))) continue;
                string? detected = SubtitleText.DetectCues(cues);
                string hinted = FfmpegTools.NormalizeLang(s.Language);
                if (detected == lang || (detected is null && hinted == lang)) return (cues, s);
            }
            catch (OperationCanceledException) { throw; }
            catch { }
        }
        var client = _httpFactory.CreateClient("HighSpeedMediaClient");
        // 2) Oynatıcının yüklemediği site altyazısı
        try
        {
            if (await SubtitleGuesser.FindAsync(client, candidate.Url, candidate.RequestHeaders, lang, ct) is { } g)
                return (SubtitleText.Parse(g.InlineContent!), g);
        }
        catch (OperationCanceledException) { throw; }
        catch { }
        // 3) Videonun içinde zaten varsa yeniden eklemeye gerek yok
        if (videoPath is not null && (await FfmpegTools.EmbeddedSubtitlesAsync(videoPath, ct)).Any(t => t.Lang == lang)) return null;
        // 4) İnternet
        double durSec = videoPath is not null ? await FfmpegTools.DurationMsAsync(videoPath, ct) / 1000.0 : candidate.DurationSeconds;
        var hits = await _subtitles.SearchAsync(candidate.Title, lang, videoPath, ct);
        foreach (var h in hits.Take(5))
        {
            try
            {
                var cues = await DownloadCuesAsync(h, ct);
                if (cues.Count < 3) continue;
                string? detected = SubtitleText.DetectCues(cues);
                if (detected is not null && detected != lang) continue;
                if (!SubtitleText.FitsDuration(cues, durSec)) continue; // başka bölümün / yapımın altyazısı
                return (cues, h);
            }
            catch (OperationCanceledException) { throw; }
            catch { }
        }
        return null;
    }

    // ---------------------------------------------------------------- yalnızca altyazı

    private async void OnSubtitleOnlyClick(object sender, RoutedEventArgs e)
    {
        if (_activeTab is null) return;
        var tab = _activeTab;
        int idx = QualitySelector.SelectedIndex;
        var candidate = idx >= 0 && idx < tab.PrimaryStreams.Count ? tab.PrimaryStreams[idx] : null;
        string title = !string.IsNullOrWhiteSpace(SubtitleQueryBox.Text) ? SubtitleQueryBox.Text.Trim() : candidate?.Title ?? HudTitleText.Text;
        int subIdx = SubtitleSelector.SelectedIndex;
        SubtitleCandidate? sub = subIdx >= 0 && subIdx < tab.SubtitleCandidates.Count ? tab.SubtitleCandidates[subIdx] : null;
        string lang = FirstLang((SubtitleLangBox.SelectedItem as ComboBoxItem)?.Tag?.ToString());
        var btn = (Button)sender;
        btn.IsEnabled = false;
        ProgressPanel.Visibility = Visibility.Visible;
        HudProgressLabel.Text = "Altyazı hazırlanıyor...";
        try
        {
            List<SubtitleCue>? cues = null;
            if (sub is not null) { cues = await DownloadCuesAsync(sub, tab.PageCts.Token); lang = NormalizeSubLang(sub.Language, cues); }
            else
            {
                var probe = candidate ?? new MediaStreamCandidate("x", "", title, StreamProtocol.DirectFile, "", "", "", null, false, null, new Dictionary<string, string>());
                var found = await AutoFindSubtitleAsync(probe with { Title = title }, tab.InPageSubtitles.ToList(), null, lang, tab.PageCts.Token);
                cues = found?.Cues;
            }
            if (cues is not { Count: > 0 }) { HudProgressLabel.Text = $"{SubtitleText.LangName(lang)} altyazı bulunamadı. \"Ara\" ile listeden seçebilirsiniz."; return; }
            var name = EpisodeName.Parse(title);
            string dir = AppSettings.Current.SeriesFolders && name.Folder() is { } f ? Path.Combine(OutDir, f) : OutDir;
            Directory.CreateDirectory(dir);
            string file = UniquePath(Path.Combine(dir, $"{EpisodeName.SafeFileName(string.IsNullOrWhiteSpace(name.Title) ? title : name.Display())}.{lang}.srt"));
            await File.WriteAllTextAsync(file, SubtitleText.ToSrt(cues), new UTF8Encoding(false));
            HudProgressLabel.Text = $"Altyazı kaydedildi: {Path.GetFileName(file)}";
        }
        catch (OperationCanceledException) { HudProgressLabel.Text = "İptal edildi."; }
        catch (Exception ex) { HudProgressLabel.Text = "Altyazı indirilemedi: " + ex.Message; }
        finally { btn.IsEnabled = true; }
    }

    // ---------------------------------------------------------------- en hızlı kaynak

    private async void OnFastestSourceClick(object sender, RoutedEventArgs e)
    {
        if (_activeTab is null || _activeTab.PrimaryStreams.Count < 2) { HudProgressLabel.Text = "Karşılaştırılacak en az iki kaynak gerekli."; ProgressPanel.Visibility = Visibility.Visible; return; }
        var tab = _activeTab;
        var btn = (Button)sender;
        btn.IsEnabled = false;
        ProgressPanel.Visibility = Visibility.Visible;
        HudProgressLabel.Text = "Kaynaklar ölçülüyor (her biri ≈4 sn)...";
        try
        {
            var list = tab.PrimaryStreams.Take(6).ToList();
            var speeds = await Task.WhenAll(list.Select(c => MeasureSpeedAsync(c, tab.PageCts.Token)));
            int best = Array.IndexOf(speeds, speeds.Max());
            if (speeds[best] <= 0) { HudProgressLabel.Text = "Kaynaklar ölçülemedi."; return; }
            QualitySelector.SelectedIndex = tab.PrimaryStreams.IndexOf(list[best]);
            HudProgressLabel.Text = "En hızlı: " + string.Join(" · ", list.Select((c, i) => $"{QualityTag(c)} {speeds[i] * 8 / 1e6:0} Mbps{(i == best ? " ✓" : "")}"));
        }
        catch (Exception ex) { HudProgressLabel.Text = "Ölçülemedi: " + ex.Message; }
        finally { btn.IsEnabled = true; }
    }

    /// <summary>Kaynaktan ≈4 sn deneme indirmesi; bayt/sn.</summary>
    private async Task<double> MeasureSpeedAsync(MediaStreamCandidate c, CancellationToken ct)
    {
        try
        {
            var client = _httpFactory.CreateClient("HighSpeedMediaClient");
            string url = c.Url;
            if (c.Protocol == StreamProtocol.Dash) return 0;
            if (c.Protocol == StreamProtocol.Hls)
            {
                var parsed = _hlsParser.Parse(await FetchTextAsync(client, url, c.RequestHeaders, ct), new Uri(url), c.Title, c.RequestHeaders);
                if (parsed.IsMaster && parsed.Variants.Count > 0)
                    parsed = _hlsParser.Parse(await FetchTextAsync(client, parsed.Variants[0].Url, c.RequestHeaders, ct), new Uri(parsed.Variants[0].Url), c.Title, c.RequestHeaders);
                var seg = parsed.Segments.Skip(1).FirstOrDefault() ?? parsed.Segments.FirstOrDefault();
                if (seg is null) return 0;
                url = seg.Url.ToString();
            }
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(TimeSpan.FromSeconds(4));
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            foreach (var kv in c.RequestHeaders) req.Headers.TryAddWithoutValidation(kv.Key, kv.Value);
            if (c.Protocol == StreamProtocol.DirectFile) req.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(0, 8L * 1024 * 1024);
            var sw = Stopwatch.StartNew();
            long bytes = 0;
            try
            {
                using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token);
                if (!resp.IsSuccessStatusCode) return 0;
                await using var s = await resp.Content.ReadAsStreamAsync(cts.Token);
                var buf = new byte[256 * 1024];
                int n;
                while ((n = await s.ReadAsync(buf, cts.Token)) > 0) bytes += n;
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested) { }
            return bytes / Math.Max(0.25, sw.Elapsed.TotalSeconds);
        }
        catch { return 0; }
    }

    // ---------------------------------------------------------------- pano

    private async void OnWindowActivatedForClipboard(object sender, WindowActivatedEventArgs args)
    {
        if (args.WindowActivationState == WindowActivationState.Deactivated || !AppSettings.Current.ClipboardWatch) return;
        try
        {
            var content = Clipboard.GetContent();
            if (!content.Contains(StandardDataFormats.Text)) return;
            string text = (await content.GetTextAsync()).Trim();
            if (text.Length > 2048 || text == _lastClipboard || !Uri.TryCreate(text, UriKind.Absolute, out var uri) || (uri.Scheme != "http" && uri.Scheme != "https")) return;
            if (_activeTab is not null && string.Equals(_activeTab.Url, text, StringComparison.OrdinalIgnoreCase)) return;
            _lastClipboard = text;
            string path = uri.AbsolutePath.ToLowerInvariant();
            bool media = path.EndsWith(".m3u8") || path.EndsWith(".mp4") || path.EndsWith(".mpd") || path.EndsWith(".webm") || path.EndsWith(".mkv");
            ClipBar.Title = media ? "Panoda video bağlantısı" : "Panoda bir bağlantı var";
            ClipBar.Message = uri.Host + (uri.AbsolutePath.Length > 1 ? uri.AbsolutePath[..Math.Min(60, uri.AbsolutePath.Length)] : "");
            var action = new Button { Content = media ? "İndir" : "Aç ve videoyu bul" };
            action.Click += (_, _) =>
            {
                ClipBar.IsOpen = false;
                if (media && _activeTab is not null)
                {
                    var protocol = path.EndsWith(".m3u8") ? StreamProtocol.Hls : path.EndsWith(".mpd") ? StreamProtocol.Dash : StreamProtocol.DirectFile;
                    string title = Path.GetFileNameWithoutExtension(uri.AbsolutePath);
                    OnMediaDetected(_activeTab, new MediaStreamCandidate(Guid.NewGuid().ToString("N")[..8], text, string.IsNullOrWhiteSpace(title) ? uri.Host : title,
                        protocol, "", "", protocol == StreamProtocol.Hls ? "HLS" : protocol == StreamProtocol.Dash ? "DASH" : "MP4", null, false, null, new Dictionary<string, string>()));
                    FloatingHud.Visibility = Visibility.Visible;
                }
                else _ = CreateNewTabAsync(text);
            };
            ClipBar.ActionButton = action;
            ClipBar.IsOpen = true;
        }
        catch { }
    }

    // ---------------------------------------------------------------- ayarlar

    private async void OnSettingsClick(object sender, RoutedEventArgs e)
    {
        if (Content?.XamlRoot is null) return;
        var s = AppSettings.Current;
        var subdl = new PasswordBox { Header = "SubDL API anahtarı (isteğe bağlı · subdl.com → hesap → API)", Password = s.SubdlKey };
        var wyzie = new PasswordBox { Header = "Wyzie Subs anahtarı (isteğe bağlı · sub.wyzie.io/redeem)", Password = s.WyzieKey };
        var autoSub = new ToggleSwitch { Header = "Altyazı seçilmediyse internetten otomatik bul", IsOn = s.AutoOnlineSubtitles };
        var autoSync = new ToggleSwitch { Header = "İnternetten bulunan altyazıyı sese göre eşitle", IsOn = s.AutoSyncSubtitles };
        var autoSkip = new ToggleSwitch { Header = "Girişi sormadan atla (oynatıcı)", IsOn = s.AutoSkipIntro };
        var folders = new ToggleSwitch { Header = "Dizileri \"Dizi\\Sezon 01\" klasörlerine ayır", IsOn = s.SeriesFolders };
        var clip = new ToggleSwitch { Header = "Panodaki bağlantılar için İndir öner", IsOn = s.ClipboardWatch };
        var panel = new StackPanel { Spacing = 10, Width = 440 };
        foreach (var c in new FrameworkElement[] { subdl, wyzie, autoSub, autoSync, autoSkip, folders, clip }) panel.Children.Add(c);
        var dlg = new ContentDialog { Title = "Ayarlar", Content = new ScrollViewer { Content = panel, MaxHeight = 520 }, PrimaryButtonText = "Kaydet", CloseButtonText = "Vazgeç", DefaultButton = ContentDialogButton.Primary, XamlRoot = Content.XamlRoot };
        if (await dlg.ShowAsync() != ContentDialogResult.Primary) return;
        AppSettings.Update(x =>
        {
            x.SubdlKey = subdl.Password.Trim(); x.WyzieKey = wyzie.Password.Trim();
            x.AutoOnlineSubtitles = autoSub.IsOn; x.AutoSyncSubtitles = autoSync.IsOn; x.AutoSkipIntro = autoSkip.IsOn;
            x.SeriesFolders = folders.IsOn; x.ClipboardWatch = clip.IsOn;
        });
    }

    // ---------------------------------------------------------------- kütüphane

    private string? SelectedLibraryFile()
    {
        int idx = LibraryList.SelectedIndex;
        return idx >= 0 && idx < _libraryFiles.Count ? _libraryFiles[idx] : null;
    }

    private void ShowLibraryStatus(string text, double? pct = null)
    {
        FloatingHud.Visibility = Visibility.Visible;
        ProgressPanel.Visibility = Visibility.Visible;
        HudProgressLabel.Text = text;
        HudProgress.IsIndeterminate = pct is null;
        if (pct is { } p) HudProgress.Value = p * 100;
    }

    private void EndLibraryStatus()
    {
        HudProgress.IsIndeterminate = false;
        _libraryBusy = false;
    }

    private void OnPlayExternalClick(object sender, RoutedEventArgs e)
    {
        if (SelectedLibraryFile() is { } f) Process.Start(new ProcessStartInfo(f) { UseShellExecute = true });
    }

    /// <summary>İndirilmiş videoya sonradan altyazı: internette bulunur (karma + ad + süre), eşitlenir, gömülür, yanına .srt.</summary>
    private async void OnLibraryAddSubtitleClick(object sender, RoutedEventArgs e)
    {
        if (SelectedLibraryFile() is not { } file || _libraryBusy || Content?.XamlRoot is null) return;
        var dlg = new ContentDialog
        {
            Title = "Altyazı ekle",
            Content = "İnternette bu videoya uyan altyazı aranır (dosya karması, ad ve süre denetimiyle), sese göre eşitlenir, videonun içine eklenir ve yanına .srt kaydedilir.",
            PrimaryButtonText = "Türkçe", SecondaryButtonText = "İngilizce", CloseButtonText = "Vazgeç", XamlRoot = Content.XamlRoot,
        };
        var res = await dlg.ShowAsync();
        if (res == ContentDialogResult.None) return;
        string lang = res == ContentDialogResult.Primary ? "tr" : "en";
        LibraryButton.Flyout?.Hide();
        _libraryBusy = true;
        try
        {
            ShowLibraryStatus($"{SubtitleText.LangName(lang)} altyazı aranıyor: {Path.GetFileName(file)}");
            if ((await FfmpegTools.EmbeddedSubtitlesAsync(file, CancellationToken.None)).Any(t => t.Lang == lang))
            { ShowLibraryStatus($"Bu videoda zaten {SubtitleText.LangName(lang)} altyazı var.", 1); return; }
            var probe = new MediaStreamCandidate("lib", "", Path.GetFileNameWithoutExtension(file), StreamProtocol.DirectFile, "", "", "", null, false, null, new Dictionary<string, string>());
            var found = await AutoFindSubtitleAsync(probe, [], file, lang, CancellationToken.None);
            if (found is not { } f) { ShowLibraryStatus($"İnternette uygun {SubtitleText.LangName(lang)} altyazı bulunamadı.", 1); return; }
            var cues = f.Cues;
            string note = "";
            if (AppSettings.Current.AutoSyncSubtitles)
            {
                ShowLibraryStatus("Altyazı videonun sesine göre eşitleniyor...");
                long dur = await FfmpegTools.DurationMsAsync(file, CancellationToken.None);
                var r = await SubtitleSync.EstimateAdaptiveAsync(cues, dur, span => FfmpegTools.SpeechWindowsAsync(file, dur, span, CancellationToken.None));
                if (r is { Changes: true }) { cues = SubtitleSync.Apply(cues, r); note = " · eşitlendi (" + r.Describe() + ")"; }
            }
            string srt = Path.Combine(Path.GetDirectoryName(file)!, Path.GetFileNameWithoutExtension(file) + $".{lang}.srt");
            await File.WriteAllTextAsync(srt, SubtitleText.ToSrt(cues), new UTF8Encoding(false));
            ShowLibraryStatus("Altyazı videoya ekleniyor...");
            bool embedded = false;
            try { embedded = await FfmpegTools.EmbedSubtitleInPlaceAsync(file, srt, SubtitleText.Iso3(lang), SubtitleText.LangName(lang), CancellationToken.None); } catch { }
            ShowLibraryStatus((embedded ? $"{SubtitleText.LangName(lang)} altyazı videoya eklendi" : $"{SubtitleText.LangName(lang)} altyazı .srt olarak kaydedildi") + $" ({f.Source.ReleaseName}){note}", 1);
        }
        catch (Exception ex) { ShowLibraryStatus("Altyazı eklenemedi: " + ex.Message, 1); }
        finally { EndLibraryStatus(); }
    }

    private async void OnLibraryShrinkClick(object sender, RoutedEventArgs e)
    {
        if (SelectedLibraryFile() is not { } file || _libraryBusy) return;
        LibraryButton.Flyout?.Hide();
        _libraryBusy = true;
        string output = UniquePath(Path.Combine(Path.GetDirectoryName(file)!, Path.GetFileNameWithoutExtension(file) + " (küçük).mp4"));
        try
        {
            ShowLibraryStatus($"Küçültülüyor (H.265): {Path.GetFileName(file)}", 0);
            var progress = new Progress<double>(p => ShowLibraryStatus($"Küçültülüyor (H.265) · %{p * 100:0}", p));
            string enc = await FfmpegTools.ShrinkAsync(file, output, progress, CancellationToken.None);
            long before = new FileInfo(file).Length, after = new FileInfo(output).Length;
            ShowLibraryStatus($"Küçültüldü ({enc}): {before / 1048576.0:0} MB → {after / 1048576.0:0} MB · orijinal silinmedi", 1);
            OnRefreshLibraryClick(this, new RoutedEventArgs());
        }
        catch (Exception ex) { ShowLibraryStatus(ex.Message, 1); }
        finally { EndLibraryStatus(); }
    }

    /// <summary>İndirilmiş dizi/anime bölümlerinde giriş ve jenerik bulunur; MP4'lere bölüm işareti yazılır.</summary>
    private async void OnScanIntrosClick(object sender, RoutedEventArgs e)
    {
        if (_libraryBusy) return;
        LibraryButton.Flyout?.Hide();
        _libraryBusy = true;
        try
        {
            Directory.CreateDirectory(OutDir);
            var files = Directory.EnumerateFiles(OutDir, "*.mp4", SearchOption.AllDirectories)
                .Where(f => EpisodeName.Parse(Path.GetFileName(f)).IsSeries && _intro.Lookup(f) is not { HasIntro: true })
                .OrderBy(f => File.GetCreationTime(f)).ToList();
            if (files.Count == 0) { ShowLibraryStatus("Taranacak dizi bölümü yok (girişler zaten bulunmuş olabilir).", 1); return; }
            for (int i = 0; i < files.Count; i++)
            {
                ShowLibraryStatus($"Girişler ve jenerikler aranıyor · {i + 1}/{files.Count} · {Path.GetFileName(files[i])}", (double)i / files.Count);
                try { await Task.Run(() => _intro.AnalyzeAsync(files[i], CancellationToken.None)); } catch { }
            }
            int found = files.Count(f => _intro.Lookup(f) is { HasIntro: true });
            string? why = files.Select(_intro.ReasonFor).FirstOrDefault(r => r is not null);
            ShowLibraryStatus(found > 0
                ? $"{found}/{files.Count} bölümde giriş bulundu. Oynatıcı \"Giriş atlansın mı?\" diye soracak; VLC'de \"Sonraki bölüm\" ile atlanır."
                  + (found < files.Count && why is not null ? $" Bulunamayanlar: {why}." : "")
                : $"Giriş bulunamadı: {why ?? "bilinmeyen neden"}. Oynatıcıda \"⏭ Giriş\" menüsünden elle işaretleyebilirsiniz.", 1);
        }
        catch (Exception ex) { ShowLibraryStatus("Taranamadı: " + ex.Message, 1); }
        finally { EndLibraryStatus(); }
    }

    /// <summary>Depolama temizliği: sonuna kadar izlenmiş videolar (ve yanlarındaki .srt) listelenir, onayla silinir.</summary>
    private async void OnCleanupClick(object sender, RoutedEventArgs e)
    {
        if (Content?.XamlRoot is null) return;
        LibraryButton.Flyout?.Hide();
        Directory.CreateDirectory(OutDir);
        var watched = Directory.EnumerateFiles(OutDir, "*.mp4", SearchOption.AllDirectories).Where(PlaybackStore.IsFinished).ToList();
        if (watched.Count == 0)
        {
            await new ContentDialog { Title = "Depolama temizliği", Content = "Sonuna kadar izlenmiş video yok.", CloseButtonText = "Tamam", XamlRoot = Content.XamlRoot }.ShowAsync();
            return;
        }
        long total = watched.Sum(f => new FileInfo(f).Length);
        var dlg = new ContentDialog
        {
            Title = "Depolama temizliği",
            Content = $"Sonuna kadar izlenmiş {watched.Count} video ({total / 1073741824.0:0.0} GB) silinsin mi?\n\n" + string.Join("\n", watched.Take(12).Select(Path.GetFileName)) + (watched.Count > 12 ? "\n…" : ""),
            PrimaryButtonText = "Sil", CloseButtonText = "Vazgeç", DefaultButton = ContentDialogButton.Close, XamlRoot = Content.XamlRoot,
        };
        if (await dlg.ShowAsync() != ContentDialogResult.Primary) return;
        int deleted = 0;
        foreach (var f in watched)
        {
            try
            {
                File.Delete(f); deleted++;
                foreach (var srt in Directory.GetFiles(Path.GetDirectoryName(f)!, Path.GetFileNameWithoutExtension(f) + "*.srt")) File.Delete(srt);
            }
            catch { }
        }
        ShowLibraryStatus($"{deleted} video silindi ({total / 1073741824.0:0.0} GB boşaldı).", 1);
        EndLibraryStatus();
        OnRefreshLibraryClick(this, new RoutedEventArgs());
    }
}
