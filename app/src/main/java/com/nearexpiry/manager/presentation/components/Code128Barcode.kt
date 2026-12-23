package com.nearexpiry.manager.presentation.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.floor
import kotlin.math.min

/**
 * Pure ISO/IEC 15417 Code 128 encoder (zero external dependencies).
 *
 * Uses Code Set C when the value is all digits with an even length >= 4 for
 * wider, easier-to-scan bars; otherwise uses Code Set B (all printable ASCII
 * 32..126) verbatim with no padding or truncation.
 */
internal object Code128Encoder {
    const val QUIET_ZONE_MODULES = 10
    private const val START_B = 104
    private const val START_C = 105
    private const val STOP = 106

    /** Width patterns (bar, space, bar, space, bar, space[, bar]) for values 0..106. */
    val PATTERNS: Array<String> = arrayOf(
        "212222", "222122", "222221", "121223", "121322", "131222", "122213", "122312", "132212", "221213",
        "221312", "231212", "112232", "122132", "122231", "113222", "123122", "123221", "223211", "221132",
        "221231", "213212", "223112", "312131", "311222", "321122", "321221", "312212", "322112", "322211",
        "212123", "212321", "232121", "111323", "131123", "131321", "112313", "132113", "132311", "211313",
        "231113", "231311", "112133", "112331", "132131", "113123", "113321", "133121", "313121", "211331",
        "231131", "213113", "213311", "213131", "311123", "311321", "331121", "312113", "312311", "332111",
        "314111", "221411", "431111", "111224", "111422", "121124", "121421", "141122", "141221", "112214",
        "112412", "122114", "122411", "142112", "142211", "241211", "221114", "413111", "241112", "134111",
        "111242", "121142", "121241", "114212", "124112", "124211", "411212", "421112", "421211", "212141",
        "214121", "412121", "111143", "111341", "131141", "114113", "114311", "411113", "411311", "113141",
        "114131", "311141", "411131", "211412", "211214", "211232", "2331112"
    )

    /** Filters [raw] down to printable ASCII supported by Code 128 Set B (chars 32..126). */
    fun sanitize(raw: String): String = raw.filter { it.code in 32..126 }

    /** Returns the full symbol sequence: [START, data..., checksum, STOP]. */
    fun encodeValues(text: String): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val useSetC = text.length >= 4 && text.length % 2 == 0 && text.all { it in '0'..'9' }
        val values = ArrayList<Int>(text.length + 3)
        if (useSetC) {
            values.add(START_C)
            var i = 0
            while (i < text.length) {
                values.add(text.substring(i, i + 2).toInt())
                i += 2
            }
        } else {
            values.add(START_B)
            for (ch in text) {
                values.add(ch.code - 32)
            }
        }
        var sum = values[0]
        for (i in 1 until values.size) {
            sum += i * values[i]
        }
        values.add(sum % 103)
        values.add(STOP)
        return values.toIntArray()
    }

    /** Total module width including both 10-module quiet zones. */
    fun totalModules(symbolValues: IntArray): Int {
        if (symbolValues.isEmpty()) return 0
        var modules = QUIET_ZONE_MODULES * 2
        for (code in symbolValues) {
            val pattern = PATTERNS[code]
            for (digit in pattern) {
                modules += digit - '0'
            }
        }
        return modules
    }
}

/**
 * Renders [value] as a Code 128 barcode on a solid white card with pure black
 * bars snapped to exact whole-pixel module widths (zero rounding jitter, zero
 * anti-aliasing blur) for reliable scanning on PDA hand scanners and 2D imagers.
 */
@Composable
fun Code128Barcode(
    value: String,
    modifier: Modifier = Modifier,
    maxModuleWidthDp: Float = 4.0f,
    heightDp: Float = 88f,
    showText: Boolean = true,
    onSwipeLeft: (() -> Unit)? = null,
    onSwipeRight: (() -> Unit)? = null
) {
    val cleaned = remember(value) { Code128Encoder.sanitize(value) }
    val symbolValues = remember(cleaned) { Code128Encoder.encodeValues(cleaned) }
    val totalModules = remember(symbolValues) { Code128Encoder.totalModules(symbolValues) }
    val density = LocalDensity.current

    val latestOnSwipeLeft by rememberUpdatedState(onSwipeLeft)
    val latestOnSwipeRight by rememberUpdatedState(onSwipeRight)
    var dragAccum by remember(value) { mutableStateOf(0f) }
    val swipeModifier = if (onSwipeLeft != null || onSwipeRight != null) {
        Modifier.pointerInput(value) {
            detectHorizontalDragGestures(
                onDragEnd = {
                    val threshold = 96f
                    when {
                        dragAccum <= -threshold -> latestOnSwipeLeft?.invoke()
                        dragAccum >= threshold -> latestOnSwipeRight?.invoke()
                    }
                    dragAccum = 0f
                },
                onDragCancel = { dragAccum = 0f }
            ) { change, dragAmount ->
                change.consume()
                dragAccum += dragAmount
            }
        }
    } else Modifier

    BoxWithConstraints(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (symbolValues.isEmpty() || totalModules == 0) return@BoxWithConstraints

        val availablePx = with(density) { (maxWidth - 24.dp).toPx().coerceAtLeast(0f) }
        val maxModulePx = with(density) { maxModuleWidthDp.dp.toPx() }
        // Exact integer pixel module width keeps every bar/space strictly proportional
        // with no fractional-edge jitter between adjacent modules.
        val modulePx = floor(min(maxModulePx, availablePx / totalModules)).toInt().coerceAtLeast(1)
        val contentWidthDp = with(density) { (totalModules * modulePx).toDp() }

        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color.White)
                .then(swipeModifier)
                .padding(vertical = 14.dp, horizontal = 12.dp)
        ) {
            Canvas(
                modifier = Modifier
                    .width(contentWidthDp)
                    .height(heightDp.dp)
            ) {
                var x = Code128Encoder.QUIET_ZONE_MODULES * modulePx
                val barHeight = size.height
                for (code in symbolValues) {
                    val pattern = Code128Encoder.PATTERNS[code]
                    for ((i, ch) in pattern.withIndex()) {
                        val widthPx = (ch - '0') * modulePx
                        if (i % 2 == 0) {
                            drawRect(
                                color = Color.Black,
                                topLeft = Offset(x.toFloat(), 0f),
                                size = Size(widthPx.toFloat(), barHeight)
                            )
                        }
                        x += widthPx
                    }
                }
            }
            if (showText) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = cleaned,
                    color = Color.Black,
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.width(contentWidthDp),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
