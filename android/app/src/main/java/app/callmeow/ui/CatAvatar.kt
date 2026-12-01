package app.callmeow.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.clip
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer

private val furs = listOf(
    Color(0xFFF2994A), Color(0xFF8D6E63), Color(0xFF616161), Color(0xFFE0C097),
    Color(0xFF424242), Color(0xFFD7A86E), Color(0xFFB0BEC5), Color(0xFFEF8E5F),
)
private val bgs = listOf(
    Color(0xFFFFE3C7), Color(0xFFE8DCD5), Color(0xFFE3E7EA), Color(0xFFFFF1D6),
    Color(0xFFDCE8E0), Color(0xFFF7E1D0), Color(0xFFE0E6F5), Color(0xFFFBE0E0),
)

/** A little cat face, its colors picked from the user's id so everyone keeps the same cat.
 *  Online friends get a happy cat: smiling eyes, rosy cheeks and a little bounce. */
@Composable
fun CatAvatar(seed: Long, size: Dp, online: Boolean = false, modifier: Modifier = Modifier) {
    val i = ((seed * 2654435761L) ushr 8).toInt().let { if (it < 0) -it else it }
    val fur = furs[i % furs.size]
    val bg = bgs[(i / 8) % bgs.size]
    val bob = if (online) {
        val t = rememberInfiniteTransition(label = "happy")
        t.animateFloat(0f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "bob").value
    } else 0f
    Box(modifier.size(size)) {
        Canvas(
            Modifier
                .size(size)
                .clip(CircleShape)
                .background(bg)
                .graphicsLayer { translationY = -bob * this.size.height * 0.04f; rotationZ = (bob - 0.5f) * 6f },
        ) {
            val w = this.size.width
            val h = this.size.height
            val cx = w / 2
            val headR = w * 0.30f
            val cy = h * 0.58f
            // ears
            val ear = Path().apply {
                moveTo(cx - headR * 0.95f, cy - headR * 0.35f)
                lineTo(cx - headR * 0.80f, cy - headR * 1.45f)
                lineTo(cx - headR * 0.15f, cy - headR * 0.85f)
                close()
                moveTo(cx + headR * 0.95f, cy - headR * 0.35f)
                lineTo(cx + headR * 0.80f, cy - headR * 1.45f)
                lineTo(cx + headR * 0.15f, cy - headR * 0.85f)
                close()
            }
            drawPath(ear, fur)
            drawCircle(fur, headR, Offset(cx, cy))
            // eyes
            val eyeY = cy - headR * 0.1f
            val eyeDx = headR * 0.42f
            if (online) {
                // ^ ^ smiling eyes and blush
                val happy = Stroke(width = headR * 0.09f, cap = StrokeCap.Round)
                for (dx in listOf(-eyeDx, eyeDx)) {
                    val e = Path().apply {
                        moveTo(cx + dx - headR * 0.14f, eyeY + headR * 0.05f)
                        quadraticTo(cx + dx, eyeY - headR * 0.20f, cx + dx + headR * 0.14f, eyeY + headR * 0.05f)
                    }
                    drawPath(e, Color(0xFF2B2420), style = happy)
                    drawOval(Color(0x66F48FB1), Offset(cx + dx * 1.35f - headR * 0.14f, eyeY + headR * 0.18f), Size(headR * 0.28f, headR * 0.14f))
                }
            } else {
                drawOval(Color(0xFF2B2420), Offset(cx - eyeDx - headR * 0.09f, eyeY - headR * 0.16f), Size(headR * 0.18f, headR * 0.30f))
                drawOval(Color(0xFF2B2420), Offset(cx + eyeDx - headR * 0.09f, eyeY - headR * 0.16f), Size(headR * 0.18f, headR * 0.30f))
            }
            // nose and mouth
            val nose = Path().apply {
                moveTo(cx - headR * 0.10f, cy + headR * 0.18f)
                lineTo(cx + headR * 0.10f, cy + headR * 0.18f)
                lineTo(cx, cy + headR * 0.30f)
                close()
            }
            drawPath(nose, Color(0xFFF48FB1))
            val stroke = Stroke(width = headR * 0.06f)
            val mouth = Path().apply {
                moveTo(cx, cy + headR * 0.30f)
                quadraticTo(cx - headR * 0.10f, cy + headR * 0.48f, cx - headR * 0.25f, cy + headR * 0.38f)
                moveTo(cx, cy + headR * 0.30f)
                quadraticTo(cx + headR * 0.10f, cy + headR * 0.48f, cx + headR * 0.25f, cy + headR * 0.38f)
            }
            drawPath(mouth, Color(0xFF2B2420), style = stroke)
            if (online) {
                // open little smile
                val smile = Path().apply {
                    moveTo(cx - headR * 0.16f, cy + headR * 0.42f)
                    quadraticTo(cx, cy + headR * 0.68f, cx + headR * 0.16f, cy + headR * 0.42f)
                    close()
                }
                drawPath(smile, Color(0xFFE57373))
            }
        }
        if (online) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(size * 0.26f)
                    .clip(CircleShape)
                    .background(Mint)
                    .border(2.dp, MaterialTheme.colorScheme.background, CircleShape),
            )
        }
    }
}
