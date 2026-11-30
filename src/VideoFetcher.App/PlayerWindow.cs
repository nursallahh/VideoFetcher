using System.Diagnostics;
using Microsoft.UI;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using VideoFetcher.Core.Services;
using VideoFetcher.Infrastructure.Media;
using VideoFetcher.Infrastructure.Settings;
using Windows.Media.Core;
using Windows.Media.Playback;

namespace VideoFetcher.App;

/// <summary>
/// Uygulama içi oynatıcı: altyazı seçimi (yanındaki .srt + videonun içindekiler), ±0,5 sn zamanlama ve otomatik
/// eşitleme (sese göre), hız, kaldığı yerden devam, "Giriş atlansın mı?" sorusu, jenerikte "Sonraki bölüm".
/// </summary>
public sealed class PlayerWindow : Window
{
    private sealed record Track(string Label, string Lang, List<SubtitleCue> Cues);

    private readonly string _path;
    private readonly IntroService _intro;
    private readonly MediaPlayer _player = new();
    private readonly MediaPlayerElement _element = new() { AreTransportControlsEnabled = false, HorizontalAlignment = HorizontalAlignment.Stretch, VerticalAlignment = VerticalAlignment.Stretch };
    private readonly TextBlock _subtitle = new() { FontSize = 26, Foreground = new SolidColorBrush(Colors.White), TextAlignment = TextAlignment.Center, TextWrapping = TextWrapping.Wrap };
    private readonly Border _subtitleBox;
    private readonly ComboBox _trackBox = new() { MinWidth = 210, PlaceholderText = "Altyazı" };
    private readonly ComboBox _speedBox = new() { Width = 90 };
    private readonly TextBlock _offsetText = new() { Foreground = new SolidColorBrush(Colors.White), VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(4, 0, 4, 0) };
    private readonly Border _skipBox;
    private readonly Button _nextButton = new() { Content = "Sonraki bölüm  ▶", Visibility = Visibility.Collapsed };
    private readonly TextBlock _toast = new() { FontSize = 18, Foreground = new SolidColorBrush(Colors.White) };
    private readonly Border _toastBox;
    private readonly Button _syncButton = new() { Content = "⟲ Eşitle" };
    private readonly DispatcherQueueTimer _timer;
    private readonly CancellationTokenSource _cts = new();

    // Alt kontrol çubuğu (yerleşik büyük denetimler yerine): ince, fare hareket edince görünür, durunca ~0,8 sn'de gizlenir.
    private readonly Border _controls;
    private readonly Slider _seek = new() { Minimum = 0, Maximum = 1, StepFrequency = 1, IsThumbToolTipEnabled = false, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(6, 0, 6, 0) };
    private readonly TextBlock _time = new() { FontSize = 12, Foreground = new SolidColorBrush(ColorHelper.FromArgb(230, 255, 255, 255)), VerticalAlignment = VerticalAlignment.Center, FontFamily = new FontFamily("Consolas") };
    private readonly Button _playBtn = SmallButton("⏸");
    private readonly Grid _topBar = new();
    private bool _updatingSeek, _overControls, _dragging;
    private Windows.Foundation.Point? _lastPointer;
    private double _moveAcc;
    private long _lastMoveAt, _hideAfter;
    private const long HideDelayMs = 800;
    private long? _markStart;

    private List<Track> _tracks = [];
    private int _selected = -1;
    private long _offsetMs;
    private SkipInfo? _skip;
    private bool _introAnswered;
    private string? _nextPath;
    private int _saveTick;
    private long _toastUntil;

    public PlayerWindow(string path, IntroService intro)
    {
        _path = path;
        _intro = intro;
        Title = Path.GetFileNameWithoutExtension(path);
        try { AppWindow.Resize(new Windows.Graphics.SizeInt32(1280, 780)); } catch { }
        _offsetMs = PlaybackStore.SubtitleOffset(path);

        _subtitleBox = new Border
        {
            Child = _subtitle, Background = new SolidColorBrush(ColorHelper.FromArgb(150, 0, 0, 0)), CornerRadius = new CornerRadius(6),
            Padding = new Thickness(12, 4, 12, 4), HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Bottom,
            Margin = new Thickness(40, 0, 40, 96), Visibility = Visibility.Collapsed, IsHitTestVisible = false,
        };

        var skipBtn = new Button { Content = "Atla  ⏭", Background = new SolidColorBrush(Colors.White), Foreground = new SolidColorBrush(Colors.Black) };
        var noBtn = new Button { Content = "Hayır" };
        var alwaysBtn = new Button { Content = "Hep atla" };
        skipBtn.Click += (_, _) => SkipIntro("Giriş atlandı");
        noBtn.Click += (_, _) => { _introAnswered = true; _skipBox!.Visibility = Visibility.Collapsed; };
        alwaysBtn.Click += (_, _) => { AppSettings.Update(s => s.AutoSkipIntro = true); SkipIntro("Girişler artık otomatik atlanacak"); };
        var skipRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        skipRow.Children.Add(skipBtn); skipRow.Children.Add(noBtn); skipRow.Children.Add(alwaysBtn);
        var skipCol = new StackPanel { Spacing = 8 };
        skipCol.Children.Add(new TextBlock { Text = "Giriş atlansın mı?", Foreground = new SolidColorBrush(Colors.White), FontWeight = Microsoft.UI.Text.FontWeights.SemiBold, FontSize = 15 });
        skipCol.Children.Add(skipRow);
        _skipBox = new Border
        {
            Child = skipCol, Background = new SolidColorBrush(ColorHelper.FromArgb(215, 15, 17, 24)), CornerRadius = new CornerRadius(14), Padding = new Thickness(16, 12, 16, 12),
            HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Bottom, Margin = new Thickness(0, 0, 28, 100), Visibility = Visibility.Collapsed,
        };
        _nextButton.HorizontalAlignment = HorizontalAlignment.Right;
        _nextButton.VerticalAlignment = VerticalAlignment.Bottom;
        _nextButton.Margin = new Thickness(0, 0, 28, 100);
        _nextButton.Background = new SolidColorBrush(Colors.White);
        _nextButton.Foreground = new SolidColorBrush(Colors.Black);
        _nextButton.Click += (_, _) => OpenNext();

        _toastBox = new Border
        {
            Child = _toast, Background = new SolidColorBrush(ColorHelper.FromArgb(170, 0, 0, 0)), CornerRadius = new CornerRadius(10), Padding = new Thickness(16, 10, 16, 10),
            HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center, Visibility = Visibility.Collapsed, IsHitTestVisible = false,
        };

        // Üst çubuk: altyazı, zamanlama, eşitleme, hız, harici oynatıcı
        foreach (var s in new[] { "0.5×", "0.75×", "1×", "1.25×", "1.5×", "1.75×", "2×" }) _speedBox.Items.Add(s);
        _speedBox.SelectedIndex = 2;
        _speedBox.SelectionChanged += (_, _) =>
        {
            double[] rates = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2];
            if (_speedBox.SelectedIndex >= 0) _player.PlaybackSession.PlaybackRate = rates[_speedBox.SelectedIndex];
        };
        _trackBox.SelectionChanged += (_, _) => { _selected = _trackBox.SelectedIndex - 1; UpdateSubtitle(); };
        var minus = new Button { Content = "−0,5 sn" };
        var plus = new Button { Content = "+0,5 sn" };
        minus.Click += (_, _) => ChangeOffset(-500);
        plus.Click += (_, _) => ChangeOffset(500);
        _syncButton.Click += async (_, _) => await AutoSyncAsync();
        var external = new Button { Content = "Harici oynatıcıda aç" };
        external.Click += (_, _) => { try { Process.Start(new ProcessStartInfo(_path) { UseShellExecute = true }); } catch { } };
        var bar = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Padding = new Thickness(12, 8, 12, 8), Background = new SolidColorBrush(ColorHelper.FromArgb(255, 15, 19, 29)) };
        bar.Children.Add(_trackBox); bar.Children.Add(minus); bar.Children.Add(_offsetText); bar.Children.Add(plus); bar.Children.Add(_syncButton);
        bar.Children.Add(new TextBlock { Text = "Hız", Foreground = new SolidColorBrush(Colors.White), VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(12, 0, 0, 0) });
        bar.Children.Add(_speedBox); bar.Children.Add(external);
        bar.Children.Add(BuildMarkButton());
        _topBar.Children.Add(bar);

        var stage = new Grid { Background = new SolidColorBrush(Colors.Black) };
        stage.Children.Add(_element);
        stage.Children.Add(_subtitleBox);
        stage.Children.Add(_skipBox);
        stage.Children.Add(_nextButton);
        stage.Children.Add(_toastBox);
        _controls = BuildControls();
        stage.Children.Add(_controls);
        stage.PointerMoved += OnStagePointerMoved;
        stage.PointerExited += (_, _) => _lastPointer = null;
        stage.Tapped += (_, e) => { if (!IsOnOverlay(e.OriginalSource)) TogglePlay(); };
        stage.DoubleTapped += (_, e) => { if (!IsOnOverlay(e.OriginalSource)) { TogglePlay(); ToggleFullScreen(); } };
        var root = new Grid();
        root.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        root.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        root.Children.Add(_topBar);
        root.PreviewKeyDown += OnKey;
        Grid.SetRow(stage, 1);
        root.Children.Add(stage);
        Content = root;

        _element.SetMediaPlayer(_player);
        long resume = PlaybackStore.ResumePosition(path);
        _player.MediaOpened += (_, _) =>
        {
            if (resume > 0)
            {
                _player.PlaybackSession.Position = TimeSpan.FromMilliseconds(resume);
                DispatcherQueue.TryEnqueue(() => ShowToast($"Kaldığı yerden: {TimeSpan.FromMilliseconds(resume):hh\\:mm\\:ss}"));
            }
        };
        _player.Source = MediaSource.CreateFromUri(new Uri(path));
        _player.Play();
        UpdateOffsetText();

        _timer = DispatcherQueue.CreateTimer();
        _timer.Interval = TimeSpan.FromMilliseconds(200);
        _timer.Tick += (_, _) => Tick();
        _timer.Start();
        _intro.SetPlaying(path, true);
        // Hızlı kapanış: pencere hemen gizlenir; arka plandaki ffmpeg işleri iptal edilir, oynatıcı UI iş parçacığı dışında kapatılır.
        AppWindow.Closing += (_, _) => { try { AppWindow.Hide(); } catch { } };
        Closed += (_, _) =>
        {
            _timer.Stop();
            SavePosition();
            try { _cts.Cancel(); } catch { }
            var p = _player;
            try { _player.Pause(); } catch { }
            try { _element.SetMediaPlayer(null); } catch { }
            _ = Task.Run(() =>
            {
                try { p.Source = null; p.Dispose(); } catch { }
                _intro.SetPlaying(_path, false);
                _ = _intro.FlushChaptersAsync(_path);
            });
        };
        _ = LoadAsync();
    }

    private async Task LoadAsync()
    {
        _skip = _intro.Lookup(_path);
        _nextPath = FindNextEpisode();
        var tracks = new List<Track>();
        try
        {
            string dir = Path.GetDirectoryName(_path)!;
            string stem = Path.GetFileNameWithoutExtension(_path);
            var me = EpisodeName.Parse(Path.GetFileName(_path));
            bool SameEpisode(string srtFile)
            {
                if (Path.GetFileName(srtFile).StartsWith(stem, StringComparison.OrdinalIgnoreCase)) return true;
                if (!me.IsSeries) return false;
                var n = EpisodeName.Parse(Path.GetFileNameWithoutExtension(srtFile));
                return n.IsSeries && n.Episode == me.Episode && (n.Season ?? 1) == (me.Season ?? 1) && EpisodeName.Fold(n.Title) == EpisodeName.Fold(me.Title);
            }
            foreach (var f in Directory.GetFiles(dir, "*.srt").Where(SameEpisode))
            {
                var cues = SubtitleText.Parse(SubtitleText.Decode(await File.ReadAllBytesAsync(f), "tr"));
                if (cues.Count < 3) continue;
                string lang = SubtitleText.DetectCues(cues) ?? "und";
                tracks.Add(new Track($"{SubtitleText.LangName(lang)} (.srt)", lang, cues));
            }
        }
        catch { }
        try
        {
            foreach (var (lang, cues) in await FfmpegTools.EmbeddedSubtitlesAsync(_path, _cts.Token))
            {
                string l = lang != "und" ? lang : SubtitleText.DetectCues(cues) ?? "und";
                tracks.Add(new Track($"{SubtitleText.LangName(l)} (video içi)", l, cues));
            }
        }
        catch { }
        DispatcherQueue.TryEnqueue(() =>
        {
            _tracks = tracks;
            _trackBox.Items.Clear();
            _trackBox.Items.Add("Altyazı kapalı");
            foreach (var t in tracks) _trackBox.Items.Add(t.Label);
            _trackBox.SelectedIndex = tracks.Count > 0 ? 1 : 0;
            // Giriş analizi yoksa altyazı boşluğundan tahmin (eski yöntem): ilk 8 dk'da konuşmasız ≥ 40 sn.
            if (_skip is null && tracks.Count > 0) _skip = GuessFromSubtitles(tracks[0].Cues);
        });
        await FindIntroInBackgroundAsync();
    }

    /// <summary>
    /// Bu bölüm henüz taranmadıysa (ya da yalnızca altyazıdan tahmin edildiyse): aynı dizinin klasördeki diğer bölümleriyle
    /// birlikte arka planda ses parmak izi taranır. "Girişleri bul"a basmaya gerek kalmaz.
    /// </summary>
    private async Task FindIntroInBackgroundAsync()
    {
        if (_intro.Lookup(_path) is { HasIntro: true }) return;
        if (!EpisodeName.Parse(Path.GetFileName(_path)).IsSeries) return;
        try
        {
            var info = await Task.Run(() => _intro.AnalyzeSeriesAsync(_path, _cts.Token));
            if (_cts.IsCancellationRequested) return;
            DispatcherQueue.TryEnqueue(() =>
            {
                if (info is { HasIntro: true })
                {
                    _skip = info;
                    _introAnswered = false;
                    if (Position < info.IntroEndMs) ShowToast("Giriş bulundu");
                }
                else if (_skip is null && _intro.ReasonFor(_path) is { } why) ShowToast("Giriş bulunamadı: " + why, 4_000);
            });
        }
        catch (OperationCanceledException) { }
        catch { }
    }

    private static SkipInfo? GuessFromSubtitles(List<SubtitleCue> cues)
    {
        if (cues.Count < 20) return null;
        long firstGap = cues[0].StartMs;
        if (firstGap is >= 40_000 and <= 240_000) return new SkipInfo(0, firstGap - 1_000, Source: "Altyazı");
        for (int i = 0; i < cues.Count - 1; i++)
        {
            long a = cues[i].EndMs, b = cues[i + 1].StartMs;
            if (a > 8 * 60_000L) break;
            if (b - a is >= 40_000 and <= 180_000) return new SkipInfo(a + 1_000, b - 1_000, Source: "Altyazı");
        }
        return null;
    }

    private long Position => (long)_player.PlaybackSession.Position.TotalMilliseconds;
    private long Duration => (long)_player.PlaybackSession.NaturalDuration.TotalMilliseconds;

    private void Tick()
    {
        UpdateSubtitle();
        long pos = Position, dur = Duration;
        // Giriş
        bool inIntro = _skip is { HasIntro: true } s && pos >= s.IntroStartMs && pos < s.IntroEndMs - 1_500;
        if (_skip is { HasIntro: true } s2 && pos < s2.IntroStartMs - 2_000) _introAnswered = false;
        if (inIntro && !_introAnswered)
        {
            if (AppSettings.Current.AutoSkipIntro) SkipIntro("Giriş atlandı");
            else _skipBox.Visibility = Visibility.Visible;
        }
        else _skipBox.Visibility = Visibility.Collapsed;
        // Jenerik → sonraki bölüm
        bool atCredits = (_skip?.CreditsStartMs is { } cs && pos >= cs) || (dur > 0 && dur - pos < 20_000);
        _nextButton.Visibility = _nextPath is not null && atCredits && !inIntro ? Visibility.Visible : Visibility.Collapsed;
        if (_toastBox.Visibility == Visibility.Visible && Environment.TickCount64 > _toastUntil) _toastBox.Visibility = Visibility.Collapsed;
        if (++_saveTick % 25 == 0) SavePosition();
        UpdateControls(pos, dur);
    }

    // ---- Alt kontrol çubuğu ----

    private static Button SmallButton(string text) => new()
    {
        Content = text, FontSize = 13, Padding = new Thickness(8, 2, 8, 2), MinWidth = 0, MinHeight = 0,
        Background = new SolidColorBrush(Colors.Transparent), Foreground = new SolidColorBrush(Colors.White), BorderThickness = new Thickness(0),
        VerticalAlignment = VerticalAlignment.Center,
    };

    private Border BuildControls()
    {
        _playBtn.Click += (_, _) => TogglePlay();
        var back = SmallButton("−10");
        var fwd = SmallButton("+10");
        back.Click += (_, _) => SeekBy(-10_000);
        fwd.Click += (_, _) => SeekBy(10_000);
        var full = SmallButton("⛶");
        full.Click += (_, _) => ToggleFullScreen();
        _seek.ValueChanged += (_, e) =>
        {
            if (_updatingSeek) return;
            _player.PlaybackSession.Position = TimeSpan.FromSeconds(e.NewValue);
            UpdateTimeText((long)(e.NewValue * 1000), Duration);
        };
        _seek.AddHandler(UIElement.PointerPressedEvent, new PointerEventHandler((_, _) => _dragging = true), true);
        _seek.AddHandler(UIElement.PointerReleasedEvent, new PointerEventHandler((_, _) => _dragging = false), true);
        _seek.AddHandler(UIElement.PointerCaptureLostEvent, new PointerEventHandler((_, _) => _dragging = false), true);

        var g = new Grid { ColumnSpacing = 2 };
        foreach (var w in new[] { GridLength.Auto, GridLength.Auto, GridLength.Auto, new GridLength(1, GridUnitType.Star), GridLength.Auto, GridLength.Auto })
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = w });
        void Put(FrameworkElement e, int c) { Grid.SetColumn(e, c); g.Children.Add(e); }
        Put(_playBtn, 0); Put(back, 1); Put(fwd, 2); Put(_seek, 3); Put(_time, 4); Put(full, 5);

        var border = new Border
        {
            Child = g, Height = 40, Padding = new Thickness(8, 0, 10, 0), VerticalAlignment = VerticalAlignment.Bottom,
            Background = new SolidColorBrush(ColorHelper.FromArgb(140, 0, 0, 0)), Visibility = Visibility.Collapsed,
        };
        border.PointerEntered += (_, _) => _overControls = true;
        border.PointerExited += (_, _) => _overControls = false;
        return border;
    }

    /// <summary>Fare gerçekten hareket ederse (titreme değil, ~12 piksel) çubuk görünür; durduktan 0,8 sn sonra gizlenir.</summary>
    private void OnStagePointerMoved(object sender, PointerRoutedEventArgs e)
    {
        var p = e.GetCurrentPoint((UIElement)sender).Position;
        if (_lastPointer is { } last)
        {
            double d = Math.Abs(p.X - last.X) + Math.Abs(p.Y - last.Y);
            long now = Environment.TickCount64;
            if (now - _lastMoveAt > 400) _moveAcc = 0; // ara verilmiş hareketler toplanmaz
            _moveAcc += d;
            if (d > 0) _lastMoveAt = now;
            if (_moveAcc >= 12) { ShowControls(); _moveAcc = 0; }
        }
        _lastPointer = p;
    }

    private bool IsOnOverlay(object? source)
    {
        for (var d = source as DependencyObject; d is not null; d = VisualTreeHelper.GetParent(d))
            if (ReferenceEquals(d, _controls) || ReferenceEquals(d, _skipBox) || ReferenceEquals(d, _nextButton)) return true;
        return false;
    }

    private void ShowControls()
    {
        _hideAfter = Environment.TickCount64 + HideDelayMs;
        if (_controls.Visibility != Visibility.Visible)
        {
            _controls.Visibility = Visibility.Visible;
            UpdateControls(Position, Duration);
        }
    }

    private void UpdateControls(long pos, long dur)
    {
        bool paused = _player.PlaybackSession.PlaybackState == MediaPlaybackState.Paused;
        _playBtn.Content = paused ? "▶" : "⏸";
        if (_controls.Visibility == Visibility.Visible && !paused && !_overControls && !_dragging && Environment.TickCount64 > _hideAfter)
            _controls.Visibility = Visibility.Collapsed;
        if (_controls.Visibility != Visibility.Visible) return;
        if (_overControls || _dragging) _hideAfter = Environment.TickCount64 + HideDelayMs;
        if (!_dragging && dur > 0)
        {
            _updatingSeek = true;
            _seek.Maximum = Math.Max(1, dur / 1000.0);
            _seek.Value = Math.Clamp(pos / 1000.0, 0, _seek.Maximum);
            _updatingSeek = false;
        }
        if (!_dragging) UpdateTimeText(pos, dur);
    }

    private void UpdateTimeText(long pos, long dur)
    {
        static string F(long ms) { var t = TimeSpan.FromMilliseconds(Math.Max(0, ms)); return t.TotalHours >= 1 ? t.ToString(@"h\:mm\:ss") : t.ToString(@"m\:ss"); }
        _time.Text = dur > 0 ? $"{F(pos)} / {F(dur)}" : F(pos);
    }

    private void TogglePlay()
    {
        if (_player.PlaybackSession.PlaybackState == MediaPlaybackState.Playing) _player.Pause(); else _player.Play();
        ShowControls();
    }

    private void SeekBy(long deltaMs)
    {
        long d = Duration;
        long t = Math.Max(0, Position + deltaMs);
        if (d > 0) t = Math.Min(t, d - 500);
        _player.PlaybackSession.Position = TimeSpan.FromMilliseconds(t);
        ShowControls();
    }

    private void ToggleFullScreen()
    {
        try
        {
            bool full = AppWindow.Presenter.Kind == AppWindowPresenterKind.FullScreen;
            AppWindow.SetPresenter(full ? AppWindowPresenterKind.Default : AppWindowPresenterKind.FullScreen);
            _topBar.Visibility = full ? Visibility.Visible : Visibility.Collapsed;
        }
        catch { }
    }

    private void OnKey(object sender, KeyRoutedEventArgs e)
    {
        if (e.OriginalSource is ComboBox or TextBox) return;
        switch (e.Key)
        {
            case Windows.System.VirtualKey.Space: TogglePlay(); e.Handled = true; break;
            case Windows.System.VirtualKey.Left: SeekBy(-10_000); e.Handled = true; break;
            case Windows.System.VirtualKey.Right: SeekBy(10_000); e.Handled = true; break;
            case Windows.System.VirtualKey.F: ToggleFullScreen(); e.Handled = true; break;
            case Windows.System.VirtualKey.Escape when AppWindow.Presenter.Kind == AppWindowPresenterKind.FullScreen: ToggleFullScreen(); e.Handled = true; break;
        }
    }

    // ---- Girişi elle işaretleme ----

    private Button BuildMarkButton()
    {
        var btn = new Button { Content = "⏭ Giriş" };
        var menu = new MenuFlyout();
        var start = new MenuFlyoutItem { Text = "Giriş burada başlıyor" };
        var end = new MenuFlyoutItem { Text = "Giriş burada bitiyor (kaydet)" };
        var scan = new MenuFlyoutItem { Text = "Bu diziyi şimdi tara" };
        start.Click += (_, _) => { _markStart = Position; ShowToast($"Giriş başı: {TimeSpan.FromMilliseconds(Position):mm\\:ss} — şimdi bitişe gidip ikinciyi seçin", 3_500); };
        end.Click += async (_, _) =>
        {
            long s = _markStart ?? (_skip?.IntroStartMs ?? 0), e = Position;
            if (e - s < 5_000) { ShowToast("Önce giriş başını işaretleyin (bitişten en az 5 sn önce)"); return; }
            _skip = (_skip ?? new SkipInfo(Source: "Elle")) with { IntroStartMs = s, IntroEndMs = e };
            _introAnswered = true;
            _markStart = null;
            ShowToast("Giriş kaydedildi");
            try
            {
                int n = await Task.Run(() => _intro.MarkAsync(_path, s, e, _cts.Token));
                if (n > 0) ShowToast($"Giriş kaydedildi; {n} bölüme daha uygulandı");
            }
            catch { }
        };
        scan.Click += async (_, _) => { ShowToast("Taranıyor… (birkaç dakika sürebilir)", 3_000); await FindIntroInBackgroundAsync(); if (_skip is { HasIntro: true }) ShowToast("Giriş hazır: " + TimeSpan.FromMilliseconds(_skip.IntroStartMs ?? 0).ToString(@"mm\:ss") + "–" + TimeSpan.FromMilliseconds(_skip.IntroEndMs ?? 0).ToString(@"mm\:ss")); };
        menu.Items.Add(start); menu.Items.Add(end); menu.Items.Add(new MenuFlyoutSeparator()); menu.Items.Add(scan);
        btn.Flyout = menu;
        return btn;
    }

    private void SkipIntro(string message)
    {
        _introAnswered = true;
        _skipBox.Visibility = Visibility.Collapsed;
        if (_skip?.IntroEndMs is { } end) _player.PlaybackSession.Position = TimeSpan.FromMilliseconds(end);
        ShowToast(message);
    }

    private void UpdateSubtitle()
    {
        string? line = _selected >= 0 && _selected < _tracks.Count ? SubtitleText.At(_tracks[_selected].Cues, Position - _offsetMs) : null;
        _subtitle.Text = line ?? "";
        _subtitleBox.Visibility = line is null ? Visibility.Collapsed : Visibility.Visible;
    }

    private void ChangeOffset(long delta)
    {
        _offsetMs += delta;
        PlaybackStore.SaveSubtitleOffset(_path, _offsetMs);
        UpdateOffsetText();
    }

    private void UpdateOffsetText() => _offsetText.Text = _offsetMs == 0 ? "0 sn" : $"{(_offsetMs > 0 ? "+" : "−")}{Math.Abs(_offsetMs) / 1000.0:0.0} sn";

    /// <summary>Seçili altyazıyı videonun sesine göre eşitler (birkaç saniye sürer).</summary>
    private async Task AutoSyncAsync()
    {
        if (_selected < 0 || _selected >= _tracks.Count) { ShowToast("Önce bir altyazı seçin"); return; }
        _syncButton.IsEnabled = false;
        _syncButton.Content = "Eşitleniyor…";
        try
        {
            var t = _tracks[_selected];
            long dur = Duration > 0 ? Duration : await FfmpegTools.DurationMsAsync(_path, CancellationToken.None);
            var r = await Task.Run(() => SubtitleSync.EstimateAdaptiveAsync(t.Cues, dur, span => FfmpegTools.SpeechWindowsAsync(_path, dur, span, _cts.Token)));
            if (r is null) { ShowToast("Eşitlenemedi: konuşma ile altyazı eşleşmedi"); return; }
            if (!r.Changes) { ShowToast("Altyazı zaten eşit"); return; }
            _tracks[_selected] = t with { Cues = SubtitleSync.Apply(t.Cues, r) };
            _offsetMs = 0;
            PlaybackStore.SaveSubtitleOffset(_path, 0);
            UpdateOffsetText();
            ShowToast("Eşitlendi: " + r.Describe());
        }
        catch (Exception ex) { ShowToast("Eşitlenemedi: " + ex.Message); }
        finally { _syncButton.IsEnabled = true; _syncButton.Content = "⟲ Eşitle"; }
    }

    private void ShowToast(string msg, int ms = 2_500)
    {
        _toast.Text = msg;
        _toastBox.Visibility = Visibility.Visible;
        _toastUntil = Environment.TickCount64 + ms;
    }

    private void SavePosition()
    {
        try { if (Duration > 0) PlaybackStore.SavePosition(_path, Position, Duration); } catch { }
    }

    /// <summary>Aynı dizinin sonraki bölümü (aynı klasör ya da bir üst klasördeki sezon klasörleri).</summary>
    private string? FindNextEpisode()
    {
        var me = EpisodeName.Parse(Path.GetFileName(_path));
        if (!me.IsSeries) return null;
        try
        {
            string dir = Path.GetDirectoryName(_path)!;
            string root = Path.GetDirectoryName(dir) ?? dir;
            var files = Directory.EnumerateFiles(root, "*.mp4", SearchOption.AllDirectories).Take(2000).ToList();
            string series = EpisodeName.Fold(me.Title);
            string? Find(int season, int episode) => files.FirstOrDefault(f =>
            {
                var n = EpisodeName.Parse(Path.GetFileName(f));
                return n.IsSeries && EpisodeName.Fold(n.Title) == series && (n.Season ?? 1) == season && n.Episode == episode;
            });
            return Find(me.Season ?? 1, (me.Episode ?? 0) + 1) ?? Find((me.Season ?? 1) + 1, 1);
        }
        catch { return null; }
    }

    private void OpenNext()
    {
        if (_nextPath is null) return;
        if (Duration > 0) PlaybackStore.SavePosition(_path, Duration, Duration);
        new PlayerWindow(_nextPath, _intro).Activate();
        Close();
    }
}
