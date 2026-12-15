package app.daiyu.android.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Per-studio, main-thread publisher. A late release cannot clear a newer player's bars. */
internal class PreviewWaveform {
    private var owner: Any? = null
    private val frames = MutableStateFlow<FloatArray?>(null)
    val bars = frames.asStateFlow()
    fun begin(token: Any) { owner = token; frames.value = null }
    fun publish(token: Any, frame: FloatArray) { if (owner === token) frames.value = frame }
    fun end(token: Any) { if (owner === token) { owner = null; frames.value = null } }
}

/** Single decoder writer, one UI reader. Only completed 20 ms RMS bins are visible. */
internal class SpeechEnvelope {
    private val bins = FloatArray(10 * 60 * 50)
    @Volatile private var count = 0
    private var energy = 0.0
    private var samples = 0
    val full get() = count == bins.size

    fun append(pcm: ByteBuffer, rate: Int, channels: Int, floating: Boolean) {
        require(rate in 8000..192000 && channels in 1..8)
        pcm.order(ByteOrder.nativeOrder())
        val window = rate / 50 * channels
        val size = if (floating) 4 else 2
        while (!full && pcm.remaining() >= size) {
            val value = if (floating) pcm.float else pcm.short / 32768f
            if (value.isFinite()) energy += value.toDouble() * value
            if (++samples >= window) flush()
        }
    }

    fun flush() {
        if (samples == 0 || full) return
        val rms = sqrt(energy / samples)
        val db = 20 * log10(rms.coerceAtLeast(.00001))
        bins[count] = ((db + 54) / 46).toFloat().coerceIn(0f, 1f)
        energy = 0.0; samples = 0
        count++
    }

    fun frame(positionMs: Int, previous: FloatArray?): FloatArray? {
        val limit = count
        if (limit == 0 || positionMs < 0) return null
        fun level(ms: Int): Float {
            if (ms < 0) return 0f
            val index = ms / 20
            if (index >= limit) return 0f
            val a = bins[index]
            val b = if (index + 1 < limit) bins[index + 1] else a
            return a + (b - a) * (ms % 20 / 20f)
        }
        // Propagate the recent syllables from the centre, with a quick attack and softer release.
        val now = level(positionMs)
        return FloatArray(26) { i ->
            val distance = kotlin.math.abs(i - 12.5f) / 12.5f
            val recent = level(positionMs - (distance * 240).toInt())
            val target = (.36f * now + .64f * recent) * (1f - .69f * distance * distance)
            val old = previous?.getOrNull(i) ?: 0f
            old + (target - old) * (if (target > old) .85f else .44f)
        }
    }
}
