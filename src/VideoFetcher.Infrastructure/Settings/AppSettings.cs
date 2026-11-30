using System.Text.Json;

namespace VideoFetcher.Infrastructure.Settings;

/// <summary>
/// Kullanıcı ayarları (%LocalAppData%\VideoFetcher\settings.json). API anahtarları kullanıcının kendisinindir;
/// uygulamaya gömülmez ve günlüğe yazılmaz.
/// </summary>
public sealed class AppSettings
{
    public string SubdlKey { get; set; } = "";
    public string WyzieKey { get; set; } = "";
    /// <summary>Sayfada altyazı seçilmediyse indirirken internetten otomatik bul.</summary>
    public bool AutoOnlineSubtitles { get; set; } = true;
    /// <summary>İnternetten bulunan altyazıyı sese göre otomatik eşitle.</summary>
    public bool AutoSyncSubtitles { get; set; } = true;
    /// <summary>Giriş başlayınca sormadan atla.</summary>
    public bool AutoSkipIntro { get; set; }
    /// <summary>Dizileri "Dizi\Sezon 01" klasörlerine ayır.</summary>
    public bool SeriesFolders { get; set; } = true;
    /// <summary>Panodaki video bağlantısı için "İndir" öner.</summary>
    public bool ClipboardWatch { get; set; } = true;

    public static string Directory => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "VideoFetcher");
    private static string FilePath => Path.Combine(Directory, "settings.json");
    private static readonly object Gate = new();
    private static AppSettings? _current;

    public static AppSettings Current
    {
        get
        {
            lock (Gate)
            {
                if (_current is not null) return _current;
                try
                {
                    if (File.Exists(FilePath)) _current = JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(FilePath));
                }
                catch { }
                return _current ??= new AppSettings();
            }
        }
    }

    public static void Update(Action<AppSettings> change)
    {
        lock (Gate)
        {
            var s = Current;
            change(s);
            try
            {
                System.IO.Directory.CreateDirectory(Directory);
                File.WriteAllText(FilePath, JsonSerializer.Serialize(s, new JsonSerializerOptions { WriteIndented = true }));
            }
            catch { }
        }
    }
}

/// <summary>Oynatıcı: kaldığı yer ve altyazı kayması (dosya yoluna göre).</summary>
public static class PlaybackStore
{
    private sealed class Entry
    {
        public long PositionMs { get; set; }
        public long DurationMs { get; set; }
        public long SubtitleOffsetMs { get; set; }
        public DateTime UpdatedAt { get; set; }
    }

    private static readonly object Gate = new();
    private static Dictionary<string, Entry>? _map;
    private static string FilePath => Path.Combine(AppSettings.Directory, "playback.json");

    private static Dictionary<string, Entry> Map
    {
        get
        {
            if (_map is not null) return _map;
            try { if (File.Exists(FilePath)) _map = JsonSerializer.Deserialize<Dictionary<string, Entry>>(File.ReadAllText(FilePath)); } catch { }
            return _map ??= new Dictionary<string, Entry>(StringComparer.OrdinalIgnoreCase);
        }
    }

    private static void Save()
    {
        try
        {
            System.IO.Directory.CreateDirectory(AppSettings.Directory);
            var trimmed = Map.OrderByDescending(kv => kv.Value.UpdatedAt).Take(500).ToDictionary(kv => kv.Key, kv => kv.Value);
            File.WriteAllText(FilePath, JsonSerializer.Serialize(trimmed));
        }
        catch { }
    }

    /// <summary>Devam edilecek konum (baştan 10 sn ile sondan %5 arasında değilse 0).</summary>
    public static long ResumePosition(string path)
    {
        lock (Gate)
        {
            if (!Map.TryGetValue(path, out var e)) return 0;
            if (e.PositionMs < 10_000 || (e.DurationMs > 0 && e.PositionMs > e.DurationMs * 0.95)) return 0;
            return e.PositionMs;
        }
    }

    /// <summary>İzlenip bitmiş mi (depolama temizliği için).</summary>
    public static bool IsFinished(string path)
    {
        lock (Gate) return Map.TryGetValue(path, out var e) && e.DurationMs > 0 && e.PositionMs >= e.DurationMs * 0.92;
    }

    public static void SavePosition(string path, long positionMs, long durationMs)
    {
        lock (Gate)
        {
            if (!Map.TryGetValue(path, out var e)) Map[path] = e = new Entry();
            e.PositionMs = positionMs; e.DurationMs = durationMs; e.UpdatedAt = DateTime.Now;
            Save();
        }
    }

    public static long SubtitleOffset(string path) { lock (Gate) return Map.TryGetValue(path, out var e) ? e.SubtitleOffsetMs : 0; }

    public static void SaveSubtitleOffset(string path, long offsetMs)
    {
        lock (Gate)
        {
            if (!Map.TryGetValue(path, out var e)) Map[path] = e = new Entry();
            e.SubtitleOffsetMs = offsetMs; e.UpdatedAt = DateTime.Now;
            Save();
        }
    }
}
