package com.saschah.opennodal.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * The Drawer look: glass over the picture, one lime signal colour, tabular figures for
 * every number. Light and dark follow the system.
 */
@Immutable
data class OnColors(
    val dark: Boolean,
    val background: Color,
    val text: Color,
    val muted: Color,
    val hair: Color,
    val track: Color,
    val chip: Color,
    val segmentOn: Color,
    val handle: Color,
    val accent: Color,
    /** The accent where it is text or a thin line on the background: lime is too pale on white. */
    val accentInk: Color,
    val onAccent: Color,
    val glassFill: Color,
    val glassStrongFill: Color,
    val glassEdge: Color,
    val glassHighlight: Color,
    val dotEmpty: Color,
    val danger: Color,
    val warn: Color,
)

val Lime = Color(0xFFC8F03C)

val DarkOn = OnColors(
    dark = true,
    background = Color(0xFF000000),
    text = Color(0xFFF2F5EC),
    muted = Color(0xFF9FA796),
    hair = Color(0x1AFFFFFF),
    track = Color(0x24FFFFFF),
    chip = Color(0x1AFFFFFF),
    segmentOn = Color(0x38FFFFFF),
    handle = Color(0x59FFFFFF),
    accent = Lime,
    accentInk = Lime,
    onAccent = Color(0xFF10140A),
    glassFill = Color(0x9E181A16),
    glassStrongFill = Color(0xEB181A16),
    glassEdge = Color(0x24FFFFFF),
    glassHighlight = Color(0x2EFFFFFF),
    dotEmpty = Color(0x52FFFFFF),
    danger = Color(0xFFFF8A7A),
    warn = Color(0xFFFFC66D),
)

val LightOn = OnColors(
    dark = false,
    background = Color(0xFFF6F7F2),
    text = Color(0xFF14170F),
    muted = Color(0xFF5A6150),
    hair = Color(0x1A14170F),
    track = Color(0x1F14170F),
    chip = Color(0x0F14170F),
    segmentOn = Color(0xFFFFFFFF),
    handle = Color(0x4014170F),
    accent = Lime,
    accentInk = Color(0xFF4E6400),
    onAccent = Color(0xFF14170F),
    glassFill = Color(0xC7FFFFFF),
    glassStrongFill = Color(0xEBFAFBF7),
    glassEdge = Color(0xB8FFFFFF),
    glassHighlight = Color(0xF2FFFFFF),
    dotEmpty = Color(0x4214170F),
    danger = Color(0xFFC2361F),
    warn = Color(0xFF9A5B00),
)

val LocalOn = staticCompositionLocalOf { DarkOn }

/** The current colours. */
val on: OnColors @Composable get() = LocalOn.current

@Composable
fun OnTheme(content: @Composable () -> Unit) {
    val c = if (isSystemInDarkTheme()) DarkOn else LightOn
    val scheme = if (c.dark) {
        darkColorScheme(primary = c.accent, onPrimary = c.onAccent, background = c.background, surface = c.background,
            onBackground = c.text, onSurface = c.text, secondary = c.accent, error = c.danger)
    } else {
        lightColorScheme(primary = c.accentInk, onPrimary = Color.White, background = c.background, surface = c.background,
            onBackground = c.text, onSurface = c.text, secondary = c.accentInk, error = c.danger)
    }
    CompositionLocalProvider(LocalOn provides c) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}

/** Springs: one bouncy, for things that arrive; one settled, for things that move. */
object Motion {
    fun <T> bouncy() = spring<T>(dampingRatio = 0.62f, stiffness = 380f)
    fun <T> settled() = spring<T>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 420f)
    fun <T> snappy() = spring<T>(dampingRatio = 0.8f, stiffness = 900f)
}

/** Every number: tabular figures, so counts tick in place instead of jiggling. */
object Type {
    private const val TNUM = "tnum"
    val title = TextStyle(fontSize = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
    val body = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium)
    val bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
    val button = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    /** Small upper-case labels: the instrument voice. */
    val label = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.9.sp, fontFeatureSettings = TNUM)
    val chip = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.4.sp, fontFeatureSettings = TNUM)
    val number = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM, textAlign = TextAlign.Center)
    val numberSmall = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM)
}

/**
 * Glass: a translucent fill, a hairline edge and a highlight along the top. No drop shadow;
 * the edge and the highlight carry the depth.
 */
fun Modifier.glass(c: OnColors, shape: Shape, strong: Boolean = false): Modifier = glass(c, shape) { if (strong) 1f else 0f }

/** The same, with [strength] from clear (0) to strong (1), read while drawing. */
fun Modifier.glass(c: OnColors, shape: Shape, strength: () -> Float): Modifier =
    this.clip(shape)
        .drawWithContent {
            drawRect(lerp(c.glassFill, c.glassStrongFill, strength().coerceIn(0f, 1f)))
            drawContent()
            drawRect(
                Brush.verticalGradient(0f to c.glassHighlight.copy(alpha = c.glassHighlight.alpha * 0.55f), 0.18f to Color.Transparent),
            )
        }
        .border(1.dp, c.glassEdge, shape)

/** A press that gives: down at once, and even the quickest tap is seen; then it springs back past its size. */
@Composable
fun Modifier.pressable(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val scale = remember { Animatable(1f) }
    LaunchedEffect(source) {
        source.interactions.collect { i ->
            when (i) {
                is PressInteraction.Press -> scale.animateTo(0.92f, tween(70))
                is PressInteraction.Release, is PressInteraction.Cancel ->
                    launch { scale.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 520f)) }
            }
        }
    }
    return this.graphicsLayer { scaleX = scale.value; scaleY = scale.value }
        .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
}

/** The handle at the top of a sheet that can be pulled away. */
@Composable
fun ColumnScope.SheetGrip() {
    Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 9.dp, bottom = 5.dp).width(36.dp).height(5.dp).clip(CircleShape).background(on.handle))
}

@Composable
fun GlassIconButton(glyph: Glyph, label: String, modifier: Modifier = Modifier, size: Dp = 44.dp, enabled: Boolean = true, ink: Color = on.text, onClick: () -> Unit) {
    val c = on
    Box(
        modifier.size(size).graphicsLayer { alpha = if (enabled) 1f else 0.4f }.glass(c, CircleShape).pressable(enabled, onClick),
        contentAlignment = Alignment.Center,
    ) { GlyphIcon(glyph, ink, Modifier.size(size * 0.42f), contentDescription = label) }
}

@Composable
fun ChipIconButton(glyph: Glyph, label: String, modifier: Modifier = Modifier, size: Dp = 52.dp, enabled: Boolean = true, onClick: () -> Unit) {
    val c = on
    Box(
        modifier.size(size).graphicsLayer { alpha = if (enabled) 1f else 0.4f }.clip(CircleShape).background(c.chip).pressable(enabled, onClick),
        contentAlignment = Alignment.Center,
    ) { GlyphIcon(glyph, c.text, Modifier.size(20.dp), contentDescription = label) }
}

@Composable
fun AccentButton(
    text: String,
    modifier: Modifier = Modifier,
    glyph: Glyph? = null,
    enabled: Boolean = true,
    height: Dp = 56.dp,
    padding: PaddingValues = PaddingValues(horizontal = 22.dp),
    onClick: () -> Unit,
) {
    val c = on
    val fill by animateColorAsState(if (enabled) c.accent else c.chip, Motion.settled(), label = "accentFill")
    val ink by animateColorAsState(if (enabled) c.onAccent else c.muted, Motion.settled(), label = "accentInk")
    Row(
        modifier.height(height).clip(CircleShape).background(fill)
            .drawWithContent {
                drawContent()
                if (enabled) drawLine(Color.White.copy(alpha = 0.5f), Offset(size.height / 2, 0.5f), Offset(size.width - size.height / 2, 0.5f), 1f)
            }
            .pressable(enabled, onClick).padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (glyph != null) GlyphIcon(glyph, ink, Modifier.size(20.dp))
        Text(text, style = Type.button, color = ink, maxLines = 1)
    }
}

@Composable
fun ChipButton(text: String, modifier: Modifier = Modifier, glyph: Glyph? = null, enabled: Boolean = true, onClick: () -> Unit) {
    val c = on
    Row(
        modifier.height(46.dp).graphicsLayer { alpha = if (enabled) 1f else 0.4f }.clip(CircleShape).background(c.chip)
            .pressable(enabled, onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (glyph != null) GlyphIcon(glyph, c.text, Modifier.size(17.dp))
        Text(text, style = Type.body, color = c.text, maxLines = 1)
    }
}

/**
 * A segmented control whose selection is a pill that slides (and overshoots a touch) to the
 * chosen option.
 */
@Composable
fun <T> Segmented(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    optionEnabled: (T) -> Boolean = { true },
    onSelect: (T) -> Unit,
) {
    val c = on
    val index = options.indexOf(selected).coerceAtLeast(0)
    val pos by animateFloatAsState(index.toFloat(), Motion.bouncy(), label = "segment")
    BoxWithConstraints(
        modifier.height(36.dp).graphicsLayer { alpha = if (enabled) 1f else 0.45f }
            .clip(RoundedCornerShape(12.dp)).background(c.chip).padding(3.dp),
    ) {
        val w = maxWidth / options.size
        Box(
            Modifier.width(w).fillMaxHeight().offset(x = w * pos)
                .clip(RoundedCornerShape(9.dp)).background(c.segmentOn),
        )
        Row(Modifier.fillMaxHeight()) {
            options.forEachIndexed { i, o ->
                val ok = enabled && optionEnabled(o)
                val ink by animateColorAsState(if (i == index) c.text else c.muted, Motion.settled(), label = "segInk")
                Box(
                    Modifier.width(w).fillMaxHeight().clip(RoundedCornerShape(9.dp))
                        .graphicsLayer { alpha = if (optionEnabled(o)) 1f else 0.35f }
                        .clickable(enabled = ok, indication = null, interactionSource = remember { MutableInteractionSource() }) { onSelect(o) },
                    contentAlignment = Alignment.Center,
                ) { Text(label(o), style = Type.chip, color = ink, maxLines = 1) }
            }
        }
    }
}

/** Width a segmented control wants: each option the same, wide enough for its label. */
fun segmentedWidth(options: Int, each: Dp = 52.dp): Dp = each * options + 6.dp

@Composable
fun GlassChip(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val c = on
    Row(
        modifier.height(36.dp).glass(c, CircleShape).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/** The icons, drawn as strokes on a 24-unit grid, so they match the type's weight. */
enum class Glyph { Close, Gear, Undo, Share, Save, Grid, Back, ChevronUp, ChevronDown, Lock, Sphere, More, Wide, Planet, Trash, Info, Box, Check, Retry, Globe }

@Composable
fun GlyphIcon(glyph: Glyph, tint: Color, modifier: Modifier = Modifier, contentDescription: String? = null) {
    val desc = contentDescription
    Canvas(modifier.then(if (desc != null) Modifier.semantics { this.contentDescription = desc } else Modifier)) {
        drawGlyph(glyph, tint)
    }
}

fun DrawScope.drawGlyph(glyph: Glyph, tint: Color) {
    val u = size.minDimension / 24f
    val stroke = Stroke(width = 1.9f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun p(vararg pts: Float, close: Boolean = false) = Path().apply {
        moveTo(pts[0] * u, pts[1] * u)
        var i = 2
        while (i < pts.size) { lineTo(pts[i] * u, pts[i + 1] * u); i += 2 }
        if (close) close()
    }
    fun line(vararg pts: Float) = drawPath(p(*pts), tint, style = stroke)
    fun circle(cx: Float, cy: Float, r: Float, fill: Boolean = false) =
        if (fill) drawCircle(tint, r * u, Offset(cx * u, cy * u)) else drawCircle(tint, r * u, Offset(cx * u, cy * u), style = stroke)
    fun rrect(x: Float, y: Float, w: Float, h: Float, r: Float) = drawRoundRect(
        tint, Offset(x * u, y * u), androidx.compose.ui.geometry.Size(w * u, h * u),
        androidx.compose.ui.geometry.CornerRadius(r * u), style = stroke,
    )
    when (glyph) {
        Glyph.Close -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
        Glyph.Gear -> {
            // A cog: eight flat-topped teeth around a hub.
            val cog = Path()
            val teeth = 8
            for (k in 0 until teeth * 4) {
                val a = (k / (teeth * 4f)) * 2 * kotlin.math.PI.toFloat() - kotlin.math.PI.toFloat() / 2
                val r = if ((k / 2) % 2 == 0) 9.6f else 7.4f
                val x = (12f + r * kotlin.math.cos(a)) * u
                val y = (12f + r * kotlin.math.sin(a)) * u
                if (k == 0) cog.moveTo(x, y) else cog.lineTo(x, y)
            }
            cog.close()
            drawPath(cog, tint, style = stroke)
            circle(12f, 12f, 3f)
        }
        Glyph.Undo -> {
            line(9f, 14f, 4f, 9f, 9f, 4f)
            drawPath(Path().apply {
                moveTo(4f * u, 9f * u); lineTo(14f * u, 9f * u)
                cubicTo(17.5f * u, 9f * u, 20f * u, 11.5f * u, 20f * u, 15f * u)
                cubicTo(20f * u, 18.5f * u, 17.5f * u, 21f * u, 14f * u, 21f * u); lineTo(11f * u, 21f * u)
            }, tint, style = stroke)
        }
        Glyph.Share -> { line(12f, 15f, 12f, 3f); line(7f, 8f, 12f, 3f, 17f, 8f); line(5f, 13f, 5f, 21f, 19f, 21f, 19f, 13f) }
        Glyph.Save -> { line(12f, 3f, 12f, 15f); line(7f, 10f, 12f, 15f, 17f, 10f); line(5f, 21f, 19f, 21f) }
        Glyph.Grid -> { rrect(3f, 3f, 7f, 7f, 1.5f); rrect(14f, 3f, 7f, 7f, 1.5f); rrect(3f, 14f, 7f, 7f, 1.5f); rrect(14f, 14f, 7f, 7f, 1.5f) }
        Glyph.Back -> line(15f, 5f, 8f, 12f, 15f, 19f)
        Glyph.ChevronUp -> line(6f, 15f, 12f, 9f, 18f, 15f)
        Glyph.ChevronDown -> line(6f, 9f, 12f, 15f, 18f, 9f)
        Glyph.Lock -> {
            rrect(5f, 11f, 14f, 10f, 2f)
            drawPath(Path().apply {
                moveTo(8f * u, 11f * u); lineTo(8f * u, 8f * u)
                cubicTo(8f * u, 5.5f * u, 9.8f * u, 4f * u, 12f * u, 4f * u)
                cubicTo(14.2f * u, 4f * u, 16f * u, 5.5f * u, 16f * u, 8f * u); lineTo(16f * u, 11f * u)
            }, tint, style = stroke)
        }
        Glyph.Sphere, Glyph.Globe -> {
            circle(12f, 12f, 9f)
            drawOval(tint, Offset(8f * u, 3f * u), androidx.compose.ui.geometry.Size(8f * u, 18f * u), style = stroke)
            line(3f, 12f, 21f, 12f)
        }
        Glyph.More -> { circle(5f, 12f, 1.7f, true); circle(12f, 12f, 1.7f, true); circle(19f, 12f, 1.7f, true) }
        Glyph.Wide -> { rrect(2.5f, 7f, 19f, 10f, 2.5f); line(2.5f, 14f, 8f, 11f, 12f, 13.5f, 16f, 10.5f, 21.5f, 13.5f) }
        Glyph.Planet -> { circle(12f, 12f, 9f); circle(12f, 12f, 3.6f) }
        Glyph.Trash -> { line(4f, 7f, 20f, 7f); line(9f, 7f, 9f, 4f, 15f, 4f, 15f, 7f); line(6f, 7f, 7f, 20f, 17f, 20f, 18f, 7f) }
        Glyph.Info -> { circle(12f, 12f, 9f); line(12f, 11f, 12f, 16.5f); circle(12f, 7.6f, 1.2f, true) }
        Glyph.Box -> { rrect(3f, 6f, 18f, 13f, 2f); line(3f, 10f, 21f, 10f) }
        Glyph.Check -> line(5f, 12.5f, 10f, 17.5f, 19f, 7f)
        Glyph.Retry -> {
            drawArc(tint, -60f, 290f, false, Offset(4f * u, 4f * u), androidx.compose.ui.geometry.Size(16f * u, 16f * u), style = stroke)
            line(16.5f, 2.5f, 17f, 6.5f, 13f, 7f)
        }
    }
}

/** Clear of the status bar and of cutouts at the sides (a camera island can sit at a corner). */
@Composable
fun Modifier.safeTop(): Modifier = this.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))

/** Clear of the home indicator and of cutouts at the sides. */
@Composable
fun Modifier.safeBottom(): Modifier = this.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))

/** A thin line under a section: used by settings and sheets. */
@Composable
fun Hairline(modifier: Modifier = Modifier) {
    val c = on
    Box(modifier.height(1.dp).background(c.hair))
}

/** An upper-case label in the instrument voice. */
@Composable
fun Label(text: String, modifier: Modifier = Modifier, color: Color = on.muted) {
    Text(text.uppercase(), style = Type.label, color = color, modifier = modifier, maxLines = 1)
}

/** A rounded-rectangle shape helper. */
fun rounded(dp: Int) = RoundedCornerShape(dp.dp)
