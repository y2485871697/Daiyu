package app.daiyu.android.voice.duplex

internal const val DUPLEX_PLAYBACK_BUFFER_LIMIT_REASON = "playback_buffer_limit"
internal class DuplexPlaybackBufferLimit : IllegalStateException(DUPLEX_PLAYBACK_BUFFER_LIMIT_REASON)

/** FIFO owned by the Android audio lock. Allocates on demand and never waits for the player. */
internal class DuplexPlaybackQueue {
    data class Packet(val bytes: ByteArray, val epoch: Long, val onDrained: (() -> Unit)? = null)

    private val packets = ArrayDeque<Packet>()
    private var pendingBytes = 0

    fun enqueue(pcm: ByteArray, epoch: Long) {
        require(pcm.size % PCM_BYTES_PER_SAMPLE == 0)
        if (pcm.isEmpty()) return
        if (pcm.size > MAX_PENDING_BYTES - pendingBytes || packets.size >= MAX_PACKETS) {
            throw DuplexPlaybackBufferLimit()
        }
        packets.addLast(Packet(pcm.copyOf(), epoch))
        pendingBytes += pcm.size
    }

    fun finishPlayback(epoch: Long, onDrained: () -> Unit) {
        // Tail markers consume no PCM bytes, but still count toward the metadata bound.
        if (packets.size >= MAX_PACKETS) throw DuplexPlaybackBufferLimit()
        packets.addLast(Packet(ByteArray(0), epoch, onDrained))
    }

    fun removeFirstOrNull(): Packet? = packets.removeFirstOrNull()?.also { pendingBytes -= it.bytes.size }

    fun clear() {
        packets.clear()
        pendingBytes = 0
    }

    companion object {
        private const val PCM_BYTES_PER_SAMPLE = 2
        // Server audio can arrive far faster than playback: hold four minutes of pending mono PCM,
        // without preallocating it, slowing capture, or blocking interruption/hangup on the player.
        internal const val MAX_PENDING_BYTES = DoubaoDuplexProtocol.OUTPUT_RATE * PCM_BYTES_PER_SAMPLE * 240
        internal const val MAX_PACKETS = 32_768
    }
}
