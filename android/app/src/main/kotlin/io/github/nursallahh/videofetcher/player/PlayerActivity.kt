package io.github.nursallahh.videofetcher.player

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.github.nursallahh.videofetcher.VideoFetcherApp
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.core.util.SubtitleLang
import io.github.nursallahh.videofetcher.core.util.Subtitles
import io.github.nursallahh.videofetcher.media.AndroidEmbeddedSubtitles
import io.github.nursallahh.videofetcher.media.AndroidSpeechProbe
import io.github.nursallahh.videofetcher.ui.Vf
import io.github.nursallahh.videofetcher.ui.VfIcons
import io.github.nursallahh.videofetcher.ui.VfIconButton
import io.github.nursallahh.videofetcher.ui.VideoFetcherTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Uygulama içi oynatıcı (ExoPlayer):
 * - altyazı seçimi (videonun içindeki izler, yanındaki .srt, dosyadan ekle); altyazıyı kendisi çizer, böylece
 * - altyazı zamanlaması ±0,5 sn kaydırılabilir ve düzeltilmiş hâli dosyaya kaydedilir,
 * - kaldığı yerden devam, 0,5×–2× hız,
 * - jestler: solda dikey = parlaklık, sağda dikey = ses, yatay = sarma, çift dokunma = ±10 sn,
 * - TV'ye yansıtma (Chromecast).
 */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {
    private lateinit var player: ExoPlayer
    private lateinit var store: PlaybackStore
    private var uriKey = ""
    private var limiter: Any? = null
    private var loweredTo: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data ?: run { finish(); return }
        uriKey = uri.toString()
        store = PlaybackStore(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        // Ses koruması: telefon sesi çok yüksekse başlarken biraz kısılır.
        loweredTo = VolumeGuard.lowerIfLoud(this)
        player = ExoPlayer.Builder(this).build().apply {
            // Ani yüksek seslere sınırlayıcı (ses oturumu oluşunca bağlanır).
            addListener(object : androidx.media3.common.Player.Listener {
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    VolumeGuard.release(limiter)
                    limiter = VolumeGuard.attachLimiter(this@PlayerActivity, audioSessionId)
                }
            })
            // Altyazıyı oynatıcı değil uygulama çizer (zamanlama kaydırması için): ExoPlayer'ın kendi altyazısı kapalı.
            trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            setMediaItem(MediaItem.fromUri(uri))
            prepare()
            val resume = store.position(uriKey)
            if (resume > 0) seekTo(resume)
            playWhenReady = true
        }
        // ExoPlayer ses oturumunu kurulurken üretir (dinleyici bu ilk değeri bildirmeyebilir).
        if (limiter == null) limiter = VolumeGuard.attachLimiter(this, player.audioSessionId)
        val title = intent.getStringExtra(EXTRA_TITLE) ?: SidecarSubtitles.displayName(this, uri)?.substringBeforeLast('.') ?: "Video"
        val mime = intent.type ?: "video/mp4"
        setContent { VideoFetcherTheme { PlayerUi(uri, title, mime, store.position(uriKey)) } }
    }

    override fun onPause() {
        super.onPause()
        if (::player.isInitialized) { store.savePosition(uriKey, player.currentPosition, player.duration.coerceAtLeast(0)); player.pause() }
    }

    override fun onDestroy() {
        VolumeGuard.release(limiter)
        if (::player.isInitialized) player.release()
        super.onDestroy()
    }

    private val cast: CastController get() = (application as VideoFetcherApp).graph.cast

    @Composable
    private fun PlayerUi(uri: Uri, title: String, mime: String, resumedAt: Long) {
        val scope = rememberCoroutineScope()
        var controls by remember { mutableStateOf(true) }
        var lastTouch by remember { mutableLongStateOf(System.currentTimeMillis()) }
        var position by remember { mutableLongStateOf(0L) }
        var duration by remember { mutableLongStateOf(0L) }
        var playing by remember { mutableStateOf(true) }
        var speed by remember { mutableFloatStateOf(1f) }
        var speedMenu by remember { mutableStateOf(false) }
        var tracks by remember { mutableStateOf<List<SidecarSubtitles.Track>>(emptyList()) }
        var selected by remember { mutableIntStateOf(-1) }
        var offset by remember { mutableLongStateOf(store.subtitleOffset(uriKey)) }
        var subSheet by remember { mutableStateOf(false) }
        var syncing by remember { mutableStateOf(false) }
        var edited by remember { mutableStateOf(false) }
        var castSheet by remember { mutableStateOf(false) }
        var toast by remember { mutableStateOf<String?>(when {
            loweredTo != null -> "Ses yüksekti; %$loweredTo'a indirildi"
            resumedAt > 0 -> "Kaldığı yerden: ${Format.duration(resumedAt / 1000.0)}"
            else -> null
        }) }
        var gestureLabel by remember { mutableStateOf<String?>(null) }
        val castName by cast.connected.collectAsState()
        // Bölüm atlama: giriş / kapanış jeneriği altyazıdaki boşluklardan; sonraki bölüm kitaplıktan.
        var next by remember { mutableStateOf<io.github.nursallahh.videofetcher.library.LibraryItem?>(null) }
        LaunchedEffect(title) {
            val me = io.github.nursallahh.videofetcher.core.util.MediaNamer.parse(title)
            if (!me.isSeries) return@LaunchedEffect
            val items = runCatching { (application as VideoFetcherApp).graph.library.list(400) }.getOrDefault(emptyList())
            next = items.firstOrNull { item ->
                val n = io.github.nursallahh.videofetcher.core.util.MediaNamer.parse(item.name.substringBeforeLast('.'))
                n.isSeries && io.github.nursallahh.videofetcher.core.util.MediaNamer.fold(n.title) == io.github.nursallahh.videofetcher.core.util.MediaNamer.fold(me.title) &&
                    ((n.season ?: 1) == (me.season ?: 1) && n.episode == (me.episode ?: 0) + 1)
            } ?: items.firstOrNull { item ->
                val n = io.github.nursallahh.videofetcher.core.util.MediaNamer.parse(item.name.substringBeforeLast('.'))
                n.isSeries && io.github.nursallahh.videofetcher.core.util.MediaNamer.fold(n.title) == io.github.nursallahh.videofetcher.core.util.MediaNamer.fold(me.title) &&
                    (n.season ?: 1) == (me.season ?: 1) + 1 && n.episode == 1
            }
        }
        val castStatus by cast.status.collectAsState()

        // Altyazılar: önce yanındaki .srt, sonra videonun içindeki izler
        LaunchedEffect(uri) {
            val found = withContext(Dispatchers.IO) {
                val side = SidecarSubtitles.find(this@PlayerActivity, uri)
                val inner = runCatching { AndroidEmbeddedSubtitles().readTracks(this@PlayerActivity, uri) }.getOrDefault(emptyList())
                    .mapIndexed { i, (lang, cues) ->
                        val l = SubtitleLang.normalize(lang).takeIf { it != "und" }
                            ?: SubtitleLang.detect(cues.take(200).joinToString(" ") { it.text }) ?: "und"
                        SidecarSubtitles.Track("${SidecarSubtitles.langName(l)} (video içi${if (i > 0) " ${i + 1}" else ""})", l, cues)
                    }
                side + inner
            }
            tracks = found
            if (selected < 0 && found.isNotEmpty()) selected = 0
        }
        // Konum takibi + kontrollerin kendiliğinden gizlenmesi + konumun düzenli kaydı
        LaunchedEffect(Unit) {
            var saveTick = 0
            while (true) {
                position = player.currentPosition
                duration = player.duration.takeIf { it > 0 } ?: 0L
                playing = player.isPlaying
                if (controls && playing && System.currentTimeMillis() - lastTouch > 3_500) controls = false
                if (++saveTick % 50 == 0) store.savePosition(uriKey, position, duration)
                delay(100)
            }
        }
        LaunchedEffect(toast) { if (toast != null) { delay(2_500); toast = null } }
        val subtitlePick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
            if (picked != null) scope.launch {
                val t = withContext(Dispatchers.IO) {
                    val text = SidecarSubtitles.readText(this@PlayerActivity, picked) ?: return@withContext null
                    val cues = Subtitles.parse(text).takeIf { it.isNotEmpty() } ?: return@withContext null
                    val l = SubtitleLang.detect(cues.take(200).joinToString(" ") { it.text }) ?: "und"
                    SidecarSubtitles.Track("${SidecarSubtitles.langName(l)} (eklenen dosya)", l, cues)
                }
                if (t == null) toast = "Bu dosyada okunabilir altyazı yok" else { tracks = tracks + t; selected = tracks.size - 1 }
            }
        }
        fun touch() { lastTouch = System.currentTimeMillis(); controls = true }
        val audio = remember { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        subtitleView?.visibility = View.GONE
                        player = this@PlayerActivity.player
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            // Jest katmanı
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { if (controls) controls = false else touch() },
                            onDoubleTap = { o ->
                                val d = if (o.x < size.width / 2) -10_000L else 10_000L
                                player.seekTo((player.currentPosition + d).coerceIn(0, player.duration.coerceAtLeast(0)))
                                gestureLabel = if (d < 0) "−10 sn" else "+10 sn"
                            },
                        )
                    }
                    .pointerInput(Unit) {
                        var mode = 0 // 1 parlaklık, 2 ses, 3 sarma
                        var acc = 0f
                        var startPos = 0L
                        var startValue = 0f
                        detectDragGestures(
                            onDragStart = { o ->
                                mode = 0; acc = 0f; startPos = player.currentPosition
                                startValue = if (o.x < size.width / 2) {
                                    window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                                } else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                                mode = if (o.x < size.width / 2) -1 else -2 // yön henüz belli değil
                            },
                            onDragEnd = {
                                if (mode == 3) player.seekTo((startPos + (acc / size.width * 120_000).toLong()).coerceIn(0, player.duration.coerceAtLeast(0)))
                                gestureLabel = null; mode = 0
                            },
                            onDragCancel = { gestureLabel = null; mode = 0 },
                        ) { change, drag ->
                            change.consume()
                            if (mode < 0) {
                                if (abs(drag.x) > abs(drag.y)) mode = 3 else mode = if (mode == -1) 1 else 2
                                acc = 0f
                            }
                            when (mode) {
                                1 -> {
                                    acc -= drag.y
                                    val v = (startValue + acc / size.height).coerceIn(0.02f, 1f)
                                    window.attributes = window.attributes.apply { screenBrightness = v }
                                    gestureLabel = "Parlaklık %${(v * 100).toInt()}"
                                }
                                2 -> {
                                    acc -= drag.y
                                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                                    val v = (startValue + acc / size.height * max).toInt().coerceIn(0, max)
                                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                                    gestureLabel = "Ses %${v * 100 / maxOf(1, max)}"
                                }
                                3 -> {
                                    acc += drag.x
                                    val d = (acc / size.width * 120_000).toLong()
                                    val target = (startPos + d).coerceIn(0, player.duration.coerceAtLeast(0))
                                    gestureLabel = "${if (d >= 0) "+" else "−"}${abs(d) / 1000} sn · ${Format.duration(target / 1000.0)}"
                                }
                            }
                        }
                    },
            )
            // Altyazı
            val cues = tracks.getOrNull(selected)?.cues
            val line = cues?.let { Subtitles.at(it, position - offset) }
            if (line != null && castName == null) {
                Text(
                    line, color = Color.White, fontSize = 20.sp, textAlign = TextAlign.Center, lineHeight = 26.sp,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (controls) 110.dp else 36.dp, start = 24.dp, end = 24.dp)
                        .clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            // Giriş / jenerik: önce analiz sonucu (AniSkip, SkipDB, bölümler arası ses parmak izi), yoksa altyazı boşlukları.
            val graph = (application as VideoFetcherApp).graph
            var stored by remember { mutableStateOf<io.github.nursallahh.videofetcher.core.util.SkipInfo?>(null) }
            // Elle işaretleme: ⏭ → "Giriş burada başlıyor" / "burada bitiyor"
            var markStart by remember { mutableStateOf<Long?>(null) }
            var markMenu by remember { mutableStateOf(false) }
            var reloadSkip by remember { mutableIntStateOf(0) }
            LaunchedEffect(uri, reloadSkip) { stored = withContext(Dispatchers.IO) { runCatching { graph.intro.lookup(uri, title) }.getOrNull() } }
            val autoSkip = graph.settings.settings.collectAsState().value.autoSkipIntro
            val skip = remember(cues, duration) { cues?.let { io.github.nursallahh.videofetcher.core.util.SkipPoints.find(it, duration) } }
            val st = stored?.takeIf { it.hasIntro || it.hasCredits }
            val introS = if (st?.hasIntro == true) st.introStartMs else skip?.introStartMs
            val introE = if (st?.hasIntro == true) st.introEndMs else skip?.introEndMs
            val creditsS = st?.creditsStartMs ?: skip?.creditsStartMs
            val inIntro = introS != null && introE != null && position in introS..(introE - 1_500)
            var introAnswered by remember { mutableStateOf(false) }
            // Kullanıcı girişin öncesine geri sararsa soru yeniden sorulur
            val beforeIntro = introS != null && position < introS - 2_000
            LaunchedEffect(beforeIntro) { if (beforeIntro) introAnswered = false }
            LaunchedEffect(inIntro, autoSkip) {
                if (inIntro && autoSkip && !introAnswered && castName == null && introE != null) { introAnswered = true; player.seekTo(introE); toast = "Giriş atlandı" }
            }
            if (castName == null && inIntro && !autoSkip && !introAnswered && introE != null) {
                Column(
                    Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = if (controls) 110.dp else 40.dp)
                        .clip(RoundedCornerShape(14.dp)).background(Color.Black.copy(alpha = 0.82f)).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Giriş atlansın mı?", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.clip(RoundedCornerShape(10.dp)).background(Color.White).clickable { introAnswered = true; player.seekTo(introE); toast = "Giriş atlandı" }
                            .padding(horizontal = 14.dp, vertical = 8.dp)) { Text("Atla  ⏭", color = Color.Black, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) }
                        TextButton(onClick = { introAnswered = true }) { Text("Hayır", color = Color.White, fontSize = 13.sp) }
                        TextButton(onClick = { introAnswered = true; graph.settings.update { it.copy(autoSkipIntro = true) }; player.seekTo(introE); toast = "Girişler artık otomatik atlanacak" }) {
                            Text("Hep atla", color = Vf.Sky, fontSize = 13.sp)
                        }
                    }
                }
            }
            val atCredits = (creditsS != null && position >= creditsS) || (duration > 0 && duration - position < 20_000)
            if (castName == null && !inIntro && atCredits && next != null) {
                Box(
                    Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = if (controls) 110.dp else 40.dp)
                        .clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha = 0.92f))
                        .clickable {
                            next?.let { n ->
                                store.savePosition(uriKey, player.duration, player.duration)
                                startActivity(intent(this@PlayerActivity, n.uri, n.mimeType, n.name.substringBeforeLast('.'))); finish()
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) { Text("Sonraki bölüm  ▶", color = Color.Black, fontWeight = FontWeight.SemiBold, fontSize = 14.sp) }
            }
            (gestureLabel ?: toast)?.let { msg ->
                Text(msg, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 16.dp, vertical = 10.dp))
            }
            castName?.let { name ->
                Column(Modifier.align(Alignment.Center).clip(RoundedCornerShape(14.dp)).background(Vf.Surface).padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("$name ekranında oynatılıyor", color = Vf.Text, fontWeight = FontWeight.SemiBold)
                    castStatus?.let { Text(it, color = Vf.Muted, fontSize = 13.sp) }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        VfIconButton(VfIcons.Back, "10 sn geri", { cast.seekBy(-10_000) }, bg = Vf.Surface2)
                        VfIconButton(VfIcons.Play, "Oynat / duraklat", { cast.togglePause() }, bg = Vf.Surface2)
                        TextButton(onClick = { val p = cast.stop(); player.seekTo(p); player.play() }) { Text("Yansıtmayı bitir", color = Vf.AccentText) }
                    }
                }
            }

            AnimatedVisibility(controls, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).pointerInput(Unit) { detectTapGestures(onTap = { controls = false }) }) {
                    // Üst çubuk
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        VfIconButton(VfIcons.Back, "Geri", { finish() }, bg = Color.Transparent, tint = Color.White)
                        Text(title, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Box {
                            TextButton(onClick = { touch(); speedMenu = true }) { Text("${if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()}×", color = Color.White) }
                            DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }) {
                                listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f).forEach { s ->
                                    DropdownMenuItem(text = { Text("$s×") }, onClick = { speedMenu = false; speed = s; player.setPlaybackSpeed(s) })
                                }
                            }
                        }
                        VfIconButton(VfIcons.Captions, "Altyazı", { touch(); subSheet = true }, bg = Color.Transparent, tint = if (selected >= 0) Vf.Sky else Color.White)
                        Box {
                            VfIconButton(VfIcons.Skip, "Girişi işaretle", { touch(); markMenu = true }, bg = Color.Transparent, tint = if (markStart != null) Vf.Sky else Color.White)
                            DropdownMenu(expanded = markMenu, onDismissRequest = { markMenu = false }) {
                                DropdownMenuItem(text = { Text("Giriş burada başlıyor (${Format.duration(player.currentPosition / 1000.0).ifBlank { "0:00" }})") }, onClick = {
                                    markMenu = false; markStart = player.currentPosition
                                    toast = "Girişin bittiği yerde yine ⏭ → \"burada bitiyor\""
                                })
                                DropdownMenuItem(enabled = markStart != null, text = { Text("Giriş burada bitiyor (${Format.duration(player.currentPosition / 1000.0).ifBlank { "0:00" }})") }, onClick = {
                                    markMenu = false
                                    val s0 = markStart ?: return@DropdownMenuItem
                                    val e0 = player.currentPosition
                                    markStart = null
                                    if (e0 - s0 < 3_000) { toast = "Bitiş, başlangıçtan en az 3 sn sonra olmalı"; return@DropdownMenuItem }
                                    scope.launch {
                                        val n = withContext(Dispatchers.IO) { runCatching { graph.intro.mark(uri, title, s0, e0) }.getOrDefault(0) }
                                        reloadSkip++
                                        toast = if (n > 0) "Giriş kaydedildi · dizinin $n bölümünde daha bulundu" else "Giriş kaydedildi"
                                    }
                                })
                                if (st?.hasIntro == true) DropdownMenuItem(text = { Text("Şimdi girişi atla") }, onClick = {
                                    markMenu = false; st.introEndMs?.let { player.seekTo(it) }; toast = "Giriş atlandı"
                                })
                            }
                        }
                        if (cast.available) VfIconButton(VfIcons.Tv, "TV'ye yansıt", { touch(); castSheet = true }, bg = Color.Transparent, tint = if (castName != null) Vf.Sky else Color.White)
                        VfIconButton(VfIcons.Share, "Başka uygulamada aç", {
                            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            try { startActivity(i) } catch (_: ActivityNotFoundException) { toast = "Başka oynatıcı bulunamadı" }
                        }, bg = Color.Transparent, tint = Color.White)
                    }
                    // Orta
                    Row(Modifier.align(Alignment.Center), horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { touch(); player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0)) }) { Text("−10", color = Color.White, fontSize = 18.sp) }
                        VfIconButton(if (playing) VfIcons.Pause else VfIcons.Play, if (playing) "Duraklat" else "Oynat",
                            { touch(); if (player.isPlaying) player.pause() else player.play() }, bg = Color.White.copy(alpha = 0.18f), tint = Color.White, size = 64.dp, iconSize = 30.dp)
                        TextButton(onClick = { touch(); player.seekTo(player.currentPosition + 10_000) }) { Text("+10", color = Color.White, fontSize = 18.sp) }
                    }
                    // Alt çubuk
                    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Slider(
                            value = if (duration > 0) position.toFloat() / duration else 0f,
                            onValueChange = { v -> touch(); if (duration > 0) player.seekTo((v * duration).toLong()) },
                            colors = SliderDefaults.colors(thumbColor = Vf.Accent, activeTrackColor = Vf.Accent),
                        )
                        Row {
                            Text(Format.duration(position / 1000.0).ifBlank { "0:00" }, color = Color.White, fontSize = 12.sp)
                            Spacer(Modifier.weight(1f))
                            Text(Format.duration(duration / 1000.0), color = Color.White, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        if (subSheet) SubtitleDialog(
            tracks, selected, offset, syncing, edited,
            onAutoSync = {
                val t = tracks.getOrNull(selected) ?: return@SubtitleDialog
                syncing = true
                scope.launch {
                    val base = Subtitles.offset(t.cues, offset)
                    val r = withContext(Dispatchers.IO) {
                        runCatching {
                            val probe = AndroidSpeechProbe(this@PlayerActivity)
                            io.github.nursallahh.videofetcher.core.util.SubtitleSync.estimateAdaptive(base, probe.durationMs(uri)) { span -> probe.windows(uri, span) }
                        }.getOrNull()
                    }
                    syncing = false
                    when {
                        r == null -> toast = "Ses ile güvenilir eşleşme bulunamadı; elle ayarlayın"
                        !r.changes -> toast = "Altyazı sesle zaten uyumlu"
                        else -> {
                            tracks = tracks.toMutableList().also { it[selected] = t.copy(cues = io.github.nursallahh.videofetcher.core.util.SubtitleSync.apply(base, r)) }
                            offset = 0; store.saveSubtitleOffset(uriKey, 0); edited = true
                            toast = "Eşitlendi: ${r.describe()} · kalıcı olması için \"Dosyaya kaydet\""
                        }
                    }
                }
            },
            onSelect = { selected = it },
            onOffset = { o -> offset = o; store.saveSubtitleOffset(uriKey, o) },
            onAddFile = { subtitlePick.launch(arrayOf("application/x-subrip", "text/vtt", "text/plain", "application/octet-stream", "*/*")) },
            onSave = {
                val t = tracks.getOrNull(selected) ?: return@SubtitleDialog
                scope.launch {
                    val msg = runCatching { SidecarSubtitles.save(this@PlayerActivity, uri, t, Subtitles.offset(t.cues, offset)) }.getOrElse { "Kaydedilemedi" }
                    // Kaydedilen dosya artık doğru zamanlamada: oynatıcıdaki kaydırma sıfırlanır.
                    tracks = tracks.toMutableList().also { it[selected] = t.copy(cues = Subtitles.offset(t.cues, offset)) }
                    offset = 0; store.saveSubtitleOffset(uriKey, 0); edited = false
                    toast = msg
                }
            },
            onDismiss = { subSheet = false },
        )
        if (castSheet) CastDialog(cast, onDismiss = { castSheet = false }) { device ->
            castSheet = false
            val t = tracks.getOrNull(selected)
            cast.play(device, CastController.Media(title, fileUri = uri, mime = mime,
                cues = t?.let { Subtitles.offset(it.cues, offset) }, subtitleLang = t?.lang ?: "tr", startMs = player.currentPosition))
            player.pause()
        }
        DisposableEffect(Unit) { onDispose { store.savePosition(uriKey, player.currentPosition, player.duration.coerceAtLeast(0)) } }
    }

    companion object {
        const val EXTRA_TITLE = "title"

        fun intent(context: Context, uri: Uri, mime: String?, title: String? = null): Intent =
            Intent(context, PlayerActivity::class.java).setDataAndType(uri, mime ?: "video/mp4").putExtra(EXTRA_TITLE, title)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

@Composable
private fun SubtitleDialog(
    tracks: List<SidecarSubtitles.Track>, selected: Int, offset: Long, syncing: Boolean, edited: Boolean,
    onAutoSync: () -> Unit,
    onSelect: (Int) -> Unit, onOffset: (Long) -> Unit, onAddFile: () -> Unit, onSave: () -> Unit, onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Vf.Surface2,
        title = { Text("Altyazı") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PickRow("Kapalı", selected < 0) { onSelect(-1) }
                tracks.forEachIndexed { i, t -> PickRow(t.label, i == selected) { onSelect(i) } }
                TextButton(onClick = onAddFile) { Text("+ Dosyadan altyazı ekle", color = Vf.AccentText) }
                if (selected >= 0) {
                    Text("Zamanlama", color = Vf.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                    TextButton(onClick = onAutoSync, enabled = !syncing) {
                        Text(if (syncing) "Ses dinleniyor… (birkaç sn)" else "Otomatik eşitle (sese göre)", color = Vf.AccentText)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { onOffset(offset - 500) }) { Text("−0,5 sn", color = Vf.Text) }
                        Text(
                            when { offset == 0L -> "0"; offset > 0 -> "+%.1f sn".format(offset / 1000.0); else -> "%.1f sn".format(offset / 1000.0) }.replace('.', ','),
                            color = Vf.Text, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(64.dp), textAlign = TextAlign.Center,
                        )
                        TextButton(onClick = { onOffset(offset + 500) }) { Text("+0,5 sn", color = Vf.Text) }
                    }
                    Text("Altyazı sesten önce geliyorsa + , sonra geliyorsa − tuşuna basın.", color = Vf.Muted, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { onOffset(0) }, enabled = offset != 0L) { Text("Sıfırla", color = Vf.Text) }
                        TextButton(onClick = onSave, enabled = offset != 0L || edited) { Text("Dosyaya kaydet", color = Vf.AccentText) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Tamam", color = Vf.AccentText) } },
    )
}

@Composable
private fun PickRow(label: String, active: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (active) Vf.AccentSoft else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
    ) { Text(label, color = if (active) Vf.AccentSoftText else Vf.Text, fontSize = 14.sp) }
}

/** TV seçimi: aynı Wi-Fi'deki Chromecast / Google TV cihazları. */
@Composable
fun CastDialog(cast: CastController, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val devices by cast.devices.collectAsState()
    DisposableEffect(Unit) { cast.startDiscovery(); onDispose { cast.stopDiscovery() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Vf.Surface2,
        title = { Text("TV'ye yansıt") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (devices.isEmpty()) Text("Aranıyor… Telefon ve TV aynı Wi-Fi ağında olmalı (Chromecast ya da Google TV).", color = Vf.Muted, fontSize = 13.sp)
                devices.forEach { d ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onPick(d.id) }.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Icon(VfIcons.Tv, null, tint = Vf.Sky, modifier = Modifier.size(20.dp))
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(d.name, color = Vf.Text, fontSize = 15.sp)
                            d.description?.takeIf { it.isNotBlank() }?.let { Text(it, color = Vf.Muted, fontSize = 12.sp) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Kapat", color = Vf.AccentText) } },
    )
}
