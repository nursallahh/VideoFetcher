package io.github.nursallahh.videofetcher.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Tasarım tuvalindeki çizgi ikonlar (24×24, 2 px çizgi). material-icons-extended eklemeden (APK boyutu)
 * klasör, indir, yer imi gibi ikonlar için.
 */
object VfIcons {
    private fun stroke(name: String, d: String, width: Float = 2f) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(d), stroke = SolidColor(Color.Black), strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        .build()

    private fun fill(name: String, d: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(d), fill = SolidColor(Color.Black))
        .build()

    val Menu = stroke("menu", "M4 7h16M4 12h16M4 17h10")
    val Back = stroke("back", "M15 6l-6 6 6 6")
    val Close = stroke("close", "M6 6l12 12M18 6L6 18", 2.2f)
    val Download = stroke("download", "M12 4v12M6 11l6 6 6-6M5 20h14", 2.4f)
    val Globe = stroke("globe", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18zM3 12h18M12 3c3 3.5 3 14.5 0 18M12 3c-3 3.5-3 14.5 0 18")
    val Folder = stroke("folder", "M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
    val Bookmark = stroke("bookmark", "M6 4h12v16l-6-4-6 4z")
    val History = stroke("history", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18zM12 7v5l3 2")
    val Lock = stroke("lock", "M7 11h10a2 2 0 0 1 2 2v5a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2v-5a2 2 0 0 1 2-2zM8 11V8a4 4 0 0 1 8 0v3")
    val Settings = stroke("settings", "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6zM19 12a7 7 0 0 0-.1-1.2l2-1.6-2-3.4-2.4 1a7 7 0 0 0-2-1.2L14 3h-4l-.5 2.6a7 7 0 0 0-2 1.2l-2.4-1-2 3.4 2 1.6A7 7 0 0 0 5 12c0 .4 0 .8.1 1.2l-2 1.6 2 3.4 2.4-1a7 7 0 0 0 2 1.2L10 21h4l.5-2.6a7 7 0 0 0 2-1.2l2.4 1 2-3.4-2-1.6c.1-.4.1-.8.1-1.2z")
    val Plus = stroke("plus", "M12 5v14M5 12h14")
    val Check = stroke("check", "M5 12l5 5 9-10", 2.4f)
    val Up = stroke("up", "M6 15l6-6 6 6")
    val Down = stroke("down", "M6 9l6 6 6-6")
    val Retry = stroke("retry", "M20 12a8 8 0 1 1-2.3-5.6M20 4v5h-5")
    val Reload = stroke("reload", "M4 12a8 8 0 0 1 13.7-5.6L20 9M20 4v5h-5M20 12a8 8 0 0 1-13.7 5.6L4 15M4 20v-5h5")
    val Share = stroke("share", "M16 5a2 2 0 1 0 4 0a2 2 0 1 0-4 0zM4 12a2 2 0 1 0 4 0a2 2 0 1 0-4 0zM16 19a2 2 0 1 0 4 0a2 2 0 1 0-4 0zM8 11l8-5M8 13l8 5")
    val Trash = stroke("trash", "M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13")
    val Play = fill("play", "M8 5v14l11-7z")
    val Pause = fill("pause", "M7 5h3.5v14H7zM13.5 5H17v14h-3.5z")
    val Scissors = stroke("trim", "M6 4a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5zM6 15a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5zM8 8l12 10M8 16L20 6")
    val Skip = stroke("skip", "M5 4l10 8-10 8zM19 5v14")
    val Captions = stroke("captions", "M3 6a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2zM7 12h4M13 12h4M7 15h10")
    val Tv = stroke("tv", "M3 6a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2zM8 21h8M12 17v4")
    val Broom = stroke("clean", "M14 4l6 6M4 20l8-8M9 11l4 4-4 5H4v-5z")
    val Shrink = stroke("shrink", "M4 14h6v6M20 10h-6V4M14 10l7-7M3 21l7-7")
    val Sparkle = stroke("effect", "M12 3l1.8 5.2L19 10l-5.2 1.8L12 17l-1.8-5.2L5 10l5.2-1.8z")
}
