package com.uzairansar.hermex.ui.bots

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.uzairansar.hermex.core.network.bots.BotAvatarExpression
import com.uzairansar.hermex.core.network.bots.BotAvatarShape
import com.uzairansar.hermex.core.network.bots.BotLiveStatus
import com.uzairansar.hermex.core.network.bots.BotProfile
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Renders a bot's drawn silhouette shape + Bloub expression + adaptive light/dark color +
 * live working/waiting status ring. Mirrors iOS `BotProfileAppearance.swift`.
 */
@Composable
fun BotAvatarView(
    bot: BotProfile,
    size: Dp = 44.dp,
    showStatusRing: Boolean = true,
    modifier: Modifier = Modifier,
) {
    BotAvatarView(
        shape = bot.shape,
        colorHex = bot.colorHex,
        expression = bot.expression,
        liveStatus = if (showStatusRing) bot.liveStatus else BotLiveStatus.IDLE,
        size = size,
        modifier = modifier,
    )
}

@Composable
fun BotAvatarView(
    shape: BotAvatarShape,
    colorHex: String,
    expression: BotAvatarExpression = BotAvatarExpression.NEUTRAL,
    liveStatus: BotLiveStatus = BotLiveStatus.IDLE,
    size: Dp = 44.dp,
    modifier: Modifier = Modifier,
) {
    val isDark = isSystemInDarkTheme()
    val bodyColor = resolveAdaptiveBodyColor(colorHex, isDark)
    val eyeColor = resolveEyeColor(bodyColor)
    val ringColor = when (liveStatus) {
        BotLiveStatus.WAITING -> Color(0xFFFF9F3C)
        BotLiveStatus.WORKING -> Color(0xFF38BDF8)
        BotLiveStatus.IDLE -> null
    }

    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val pad = if (ringColor != null) w * 0.08f else w * 0.03f
        val innerW = w - pad * 2f
        val innerH = h - pad * 2f

        ringColor?.let { ring ->
            drawCircle(
                color = ring,
                radius = minOf(w, h) * 0.48f,
                center = Offset(w / 2f, h / 2f),
                style = Stroke(width = w * 0.055f),
            )
        }

        drawBotSilhouette(shape, bodyColor, pad, innerW, innerH)
        drawBotEyes(expression, eyeColor, w, h)
    }
}

private fun DrawScope.drawBotSilhouette(
    shape: BotAvatarShape,
    color: Color,
    pad: Float,
    w: Float,
    h: Float,
) {
    val cx = pad + w / 2f
    val cy = pad + h / 2f
    val r = minOf(w, h) / 2f
    when (shape) {
        BotAvatarShape.CIRCLE, BotAvatarShape.PEBBLE -> {
            drawCircle(color = color, radius = r, center = Offset(cx, cy))
        }
        BotAvatarShape.PILL, BotAvatarShape.CAPSULE -> {
            drawRoundRect(
                color = color,
                topLeft = Offset(pad, pad + h * 0.1f),
                size = Size(w, h * 0.8f),
                cornerRadius = CornerRadius(h * 0.4f, h * 0.4f),
            )
        }
        BotAvatarShape.TRIANGLE, BotAvatarShape.ACORN, BotAvatarShape.BELL -> {
            val path = Path().apply {
                moveTo(cx, pad)
                lineTo(pad + w, pad + h * 0.92f)
                lineTo(pad, pad + h * 0.92f)
                close()
            }
            drawPath(path, color)
        }
        BotAvatarShape.HEXAGON, BotAvatarShape.OCTAGON, BotAvatarShape.PENTAGON, BotAvatarShape.DIAMOND, BotAvatarShape.GEM -> {
            val sides = when (shape) {
                BotAvatarShape.DIAMOND, BotAvatarShape.GEM -> 4
                BotAvatarShape.PENTAGON -> 5
                BotAvatarShape.OCTAGON -> 8
                else -> 6
            }
            val path = Path().apply {
                for (i in 0 until sides) {
                    val angle = (2.0 * PI * i / sides) - PI / 2.0
                    val px = cx + (r * cos(angle)).toFloat()
                    val py = cy + (r * sin(angle)).toFloat()
                    if (i == 0) moveTo(px, py) else lineTo(px, py)
                }
                close()
            }
            drawPath(path, color)
        }
        BotAvatarShape.STAR, BotAvatarShape.SPARK, BotAvatarShape.FLOWER, BotAvatarShape.CLOVER -> {
            val points = if (shape == BotAvatarShape.SPARK || shape == BotAvatarShape.CLOVER) 4 else 5
            val innerR = r * 0.56f
            val path = Path().apply {
                for (i in 0 until points * 2) {
                    val rad = if (i % 2 == 0) r else innerR
                    val angle = (PI * i / points) - PI / 2.0
                    val px = cx + (rad * cos(angle)).toFloat()
                    val py = cy + (rad * sin(angle)).toFloat()
                    if (i == 0) moveTo(px, py) else lineTo(px, py)
                }
                close()
            }
            drawPath(path, color)
        }
        BotAvatarShape.DROP, BotAvatarShape.LEAF -> {
            val path = Path().apply {
                moveTo(cx, pad)
                cubicTo(pad + w, pad + h * 0.45f, pad + w * 0.95f, pad + h, cx, pad + h)
                cubicTo(pad + w * 0.05f, pad + h, pad, pad + h * 0.45f, cx, pad)
                close()
            }
            drawPath(path, color)
        }
        BotAvatarShape.CLOUD, BotAvatarShape.BLOB, BotAvatarShape.BEAN -> {
            drawCircle(color, r * 0.62f, Offset(cx - r * 0.34f, cy + r * 0.14f))
            drawCircle(color, r * 0.62f, Offset(cx + r * 0.34f, cy + r * 0.14f))
            drawCircle(color, r * 0.68f, Offset(cx, cy - r * 0.14f))
        }
        else -> {
            // Squircle / Shield / Badge / Arch / Crown / Dome / Crest / Anvil
            drawRoundRect(
                color = color,
                topLeft = Offset(pad, pad),
                size = Size(w, h),
                cornerRadius = CornerRadius(r * 0.58f, r * 0.58f),
            )
        }
    }
}

private fun DrawScope.drawBotEyes(
    expression: BotAvatarExpression,
    eyeColor: Color,
    w: Float,
    h: Float,
) {
    val eyeY = h * 0.47f
    val leftX = w * 0.36f
    val rightX = w * 0.64f
    val eyeR = w * 0.062f
    val stroke = Stroke(width = w * 0.055f, cap = StrokeCap.Round)

    when (expression) {
        BotAvatarExpression.HAPPY, BotAvatarExpression.LAUGHING, BotAvatarExpression.PROUD -> {
            val arcH = w * 0.07f
            listOf(leftX, rightX).forEach { ex ->
                val p = Path().apply {
                    moveTo(ex - eyeR, eyeY + arcH * 0.3f)
                    quadraticTo(ex, eyeY - arcH, ex + eyeR, eyeY + arcH * 0.3f)
                }
                drawPath(p, eyeColor, style = stroke)
            }
        }
        BotAvatarExpression.SLEEPY, BotAvatarExpression.BORED, BotAvatarExpression.SHY -> {
            listOf(leftX, rightX).forEach { ex ->
                drawLine(
                    color = eyeColor,
                    start = Offset(ex - eyeR, eyeY),
                    end = Offset(ex + eyeR, eyeY),
                    strokeWidth = w * 0.055f,
                    cap = StrokeCap.Round,
                )
            }
        }
        BotAvatarExpression.SURPRISED, BotAvatarExpression.EXCITED, BotAvatarExpression.SCARED -> {
            drawCircle(eyeColor, eyeR * 1.25f, Offset(leftX, eyeY))
            drawCircle(eyeColor, eyeR * 1.25f, Offset(rightX, eyeY))
        }
        BotAvatarExpression.CURIOUS, BotAvatarExpression.CONFUSED -> {
            drawCircle(eyeColor, eyeR * 0.9f, Offset(leftX, eyeY))
            drawCircle(eyeColor, eyeR * 1.25f, Offset(rightX, eyeY - h * 0.02f))
        }
        BotAvatarExpression.SAD -> {
            drawCircle(eyeColor, eyeR * 0.95f, Offset(leftX, eyeY + h * 0.03f))
            drawCircle(eyeColor, eyeR * 0.95f, Offset(rightX, eyeY + h * 0.03f))
        }
        BotAvatarExpression.ANGRY, BotAvatarExpression.WARY -> {
            drawLine(eyeColor, Offset(leftX - eyeR, eyeY - eyeR * 0.6f), Offset(leftX + eyeR, eyeY + eyeR * 0.2f), w * 0.055f, StrokeCap.Round)
            drawLine(eyeColor, Offset(rightX - eyeR, eyeY + eyeR * 0.2f), Offset(rightX + eyeR, eyeY - eyeR * 0.6f), w * 0.055f, StrokeCap.Round)
        }
        BotAvatarExpression.NEUTRAL, BotAvatarExpression.ATTENTIVE -> {
            drawCircle(eyeColor, eyeR, Offset(leftX, eyeY))
            drawCircle(eyeColor, eyeR, Offset(rightX, eyeY))
        }
    }
}

private fun resolveAdaptiveBodyColor(colorHex: String, isDarkTheme: Boolean): Color {
    val clean = colorHex.trim().removePrefix("#")
    if (clean.equals("ffffff", ignoreCase = true) || clean.equals("fff", ignoreCase = true)) {
        return if (isDarkTheme) Color.White else Color(0xFF1A1A1E)
    }
    val parsed = runCatching {
        val value = clean.toLong(16)
        when (clean.length) {
            6 -> Color((0xFF000000L or value).toInt())
            8 -> Color(value.toInt())
            else -> Color(0xFF8B5CF6)
        }
    }.getOrDefault(Color(0xFF8B5CF6))
    return parsed
}

private fun resolveEyeColor(body: Color): Color {
    val luminance = 0.299f * body.red + 0.587f * body.green + 0.114f * body.blue
    return if (luminance > 0.62f) Color(0xFF141418) else Color.White
}
