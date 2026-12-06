package app.zmby.ui.components

import app.zmby.TraceRecomposition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import app.zmby.ui.theme.Z
import coil.compose.AsyncImage

private val Placeholder = Color(0xFF1D2A30)

@Composable
fun Artwork(url: String?, modifier: Modifier = Modifier) {
    Box(modifier.background(Placeholder)) {
        if (url != null) {
            AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

/** 16:9 card for 继续观看 and episodes: server label, progress bar, caption below. */
@Composable
fun MediaCard16x9(
    imageUrl: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 400.dp,
    title: String? = null,
    topStart: String? = null,
    topEnd: String? = null,
    watched: Boolean = false,
    progress: Float = 0f,
    onFocus: (() -> Unit)? = null,
    focusKey: String? = null,
    /** Opacity of the artwork and caption (cards without a resource); the focus outline stays opaque. */
    dim: Float = 1f,
    caption: @Composable () -> Unit = {},
) {
    TraceRecomposition("Card.media")
    CardFrame(onClick, width, width * 9 / 16, onFocus, caption, label = title ?: topStart, focusKey = focusKey, dim = dim, modifier = modifier) {
        Artwork(imageUrl, Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.45f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.7f))))
        if (topStart != null) GlassChip(topStart, Modifier.align(Alignment.TopStart).padding(14.dp))
        if (watched) WatchedMark(Modifier.align(Alignment.TopStart).padding(14.dp))
        if (topEnd != null) GlassChip(topEnd, Modifier.align(Alignment.TopEnd).padding(12.dp), fontSize = 15, horizontalPadding = 12.dp)
        if (title != null) {
            Text(
                title,
                fontSize = 26.sp,
                fontWeight = FontWeight.ExtraBold,
                lineHeight = 30.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 18.dp, end = 18.dp, bottom = 34.dp),
            )
        }
        if (progress > 0f) {
            ProgressBar(progress, Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 16.dp))
        }
    }
}

/**
 * Shared card focus treatment (ui-spec §1.2): the whole card, caption included, scales 1.08 from its
 * top-left corner; the 4 px white outline and the large shadow belong to the artwork only.
 *
 * [dim] fades the artwork and caption inside their own bounds. Callers must not fade the whole card
 * with an outer graphicsLayer: alpha below 1 renders it into an offscreen buffer of the unscaled
 * size, which cuts off the scaled outline and the shadow on the right and bottom.
 */
@Composable
private fun CardFrame(
    onClick: () -> Unit,
    width: Dp,
    height: Dp,
    onFocus: (() -> Unit)?,
    caption: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    focusKey: String? = null,
    dim: Float = 1f,
    restingShadow: Dp = 0.dp,
    art: @Composable BoxScope.() -> Unit,
) {
    val cardShape = RoundedCornerShape(22.dp)
    val focused = remember { mutableStateOf(false) }
    val input = Modifier.rememberFocusInput(focused, onClick, onFocus, label, focusKey)
    Box(modifier.width(width).cardScale(focused).then(input)) {
        Column {
            Box(
                Modifier
                    .width(width)
                    .height(height)
                    .graphicsLayer {
                        shape = cardShape
                        clip = true
                        val raised = focused.value
                        shadowElevation = if (dim < 1f) 0f else if (raised) 40.dp.toPx() else restingShadow.toPx()
                        ambientShadowColor = Color.Black.copy(alpha = if (raised) 0.7f else 0.35f)
                        spotShadowColor = ambientShadowColor
                    }
                    .drawWithCache {
                        val stroke = 4.dp.toPx()
                        val inset = Offset(stroke / 2, stroke / 2)
                        val bounds = Size((size.width - stroke).coerceAtLeast(0f), (size.height - stroke).coerceAtLeast(0f))
                        val corner = CornerRadius(22.dp.toPx() - stroke / 2)
                        val pen = Stroke(stroke)
                        onDrawWithContent {
                            drawContent()
                            if (focused.value) drawRoundRect(Z.focusFill, inset, bounds, corner, style = pen)
                        }
                    },
            ) {
                // Chips sit on the card's own artwork, not on the page backdrop: plain glass, without
                // the backdrop slice and the per-chip position callback it needs on every scroll frame.
                CompositionLocalProvider(LocalBackdrop provides null) {
                    if (dim >= 1f) art() else Box(Modifier.matchParentSize().graphicsLayer { alpha = dim }) { art() }
                }
            }
            Box(Modifier.padding(top = 14.dp).then(if (dim >= 1f) Modifier else Modifier.graphicsLayer { alpha = dim })) { caption() }
        }
    }
}

/** Only the layer retargets its scale when the remote moves. The poster and caption keep their composition. */
private fun Modifier.cardScale(focused: State<Boolean>): Modifier = composed {
    val scale = animateFloatAsState(if (focused.value) 1.08f else 1f, tween(150), label = "card-focus")
    graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
        transformOrigin = TransformOrigin(0f, 0f)
    }
}

@Composable
fun WatchedMark(modifier: Modifier = Modifier) {
    Box(modifier.size(30.dp).clip(CircleShape).background(Z.focusFill), contentAlignment = Alignment.Center) {
        Icon(Glyph.Check, size = 18.dp, color = Z.onFocus, strokeWidth = 3f)
    }
}

/** 2:3 poster with an optional version-count label; title and subtitle sit below the art. */
@Composable
fun PosterCard2x3(
    imageUrl: String?,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 196.dp,
    topEnd: String? = null,
    subtitle: String? = null,
    onFocus: (() -> Unit)? = null,
    focusKey: String? = null,
    /** Opacity of the poster and caption (only on TMDB, no resource); the focus outline stays opaque. */
    dim: Float = 1f,
    restingShadow: Dp = 0.dp,
    captionShadow: Shadow = Shadow.None,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    TraceRecomposition("Card.poster")
    CardFrame(onClick, width, width * 3 / 2, onFocus, label = title, focusKey = focusKey, dim = dim, modifier = modifier, restingShadow = restingShadow, caption = {
        Column {
            if (imageUrl != null) {
                Text(title, style = TextStyle(shadow = captionShadow), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (subtitle != null) {
                Text(subtitle, style = TextStyle(shadow = captionShadow), fontSize = 18.sp, color = Z.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }) {
        Artwork(imageUrl, Modifier.fillMaxSize())
        if (imageUrl == null) {
            Text(
                title,
                fontSize = 24.sp,
                fontWeight = FontWeight.ExtraBold,
                lineHeight = 29.sp,
                maxLines = 3,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 14.dp, end = 14.dp, bottom = 16.dp),
            )
        }
        if (topEnd != null) GlassChip(topEnd, Modifier.align(Alignment.TopEnd).padding(10.dp), fontSize = 15, horizontalPadding = 12.dp)
        overlay()
    }
}

/** Section heading used above rows. */
@Composable
fun RowTitle(text: String, size: Int = 30, trailing: String? = null, textShadow: Shadow = Shadow.None) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(text, style = TextStyle(shadow = textShadow), fontSize = size.sp, fontWeight = FontWeight.Bold)
        if (trailing != null) Text(trailing, style = TextStyle(shadow = textShadow), fontSize = 20.sp, color = Z.textSecondary)
    }
}
