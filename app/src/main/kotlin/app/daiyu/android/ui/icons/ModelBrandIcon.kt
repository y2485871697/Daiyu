package app.daiyu.android.ui.icons

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.app.LocalAppearanceDark

internal val ModelBrandIdentity = SemanticsPropertyKey<String>("ModelBrandIdentity")

@Composable
internal fun ModelBrandIcon(modelId: String, modifier: Modifier = Modifier,
    displayName: String = modelId, tint: Color, providerName: String = "") {
    val mark = remember(modelId, displayName, providerName) { modelMark(modelId, displayName, providerName) }
    when (mark) {
        is ModelBrand -> VectorMark(mark, modifier, tint)
        is BitmapBrand -> {
            val tagged = modifier.semantics { this[ModelBrandIdentity] = mark.name }
            val plate = !mark.monochrome && LocalAppearanceDark.current
            Icon(painterResource(mark.drawable), null,
                if (plate) tagged.background(Color(0xfff0eef6), RoundedCornerShape(24)).padding(1.dp) else tagged,
                tint = if (mark.monochrome) tint else Color.Unspecified)
        }
        null -> CustomModelMark(modelId.ifBlank { displayName }, modifier, tint)
    }
}

@Composable
private fun VectorMark(brand: ModelBrand, modifier: Modifier, tint: Color) {
    val vector = when (brand) {
        ModelBrand.OPENAI -> ModelBrandVectors.OPENAI
        ModelBrand.CLAUDE -> ModelBrandVectors.CLAUDE
        ModelBrand.GEMINI -> ModelBrandVectors.GEMINI
        ModelBrand.DEEPSEEK -> ModelBrandVectors.DEEPSEEK
        ModelBrand.QWEN -> ModelBrandVectors.QWEN
        ModelBrand.KIMI -> ModelBrandVectors.KIMI
        ModelBrand.GROK -> ModelBrandVectors.GROK
        ModelBrand.ZHIPU -> ModelBrandVectors.ZHIPU
        ModelBrand.DOUBAO -> ModelBrandVectors.DOUBAO
        ModelBrand.MINIMAX -> ModelBrandVectors.MINIMAX
    }
    Icon(vector, null, modifier.semantics { this[ModelBrandIdentity] = brand.name },
        tint = if (brand.monochrome) tint else Color.Unspecified)
}

/** No provider guess for private IDs: draw a stable, symmetric glyph at the caller's icon size. */
@Composable
private fun CustomModelMark(id: String, modifier: Modifier, tint: Color) {
    val pattern = remember(id) {
        val hash = id.fold(17) { value, ch -> (value xor ch.code) * 16777619 }
        (hash xor (hash ushr 16)) or 0x1110
    }
    Canvas(modifier.semantics { this[ModelBrandIdentity] = "GENERIC" }) {
        val side = size.minDimension
        val pitch = side / 6.5f
        drawRoundRect(tint.copy(alpha = tint.alpha * .14f), cornerRadius = CornerRadius(side * .27f))
        for (row in 0..4) for (col in 0..4) {
            val bit = row * 3 + minOf(col, 4 - col)
            if (pattern and (1 shl bit) != 0) {
                drawRoundRect(tint, Offset((col + .8f) * pitch, (row + .8f) * pitch),
                    Size(pitch * .9f, pitch * .9f), CornerRadius(pitch * .22f))
            }
        }
    }
}
