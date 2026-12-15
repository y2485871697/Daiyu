package app.daiyu.android

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import app.daiyu.android.voice.PreviewWaveform
import app.daiyu.android.voice.SpeechEnvelope
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.*

/** Read only the already downloaded preview. No microphone, global mix, second playback or network. */
internal class PreviewAudioMeter(private val output: PreviewWaveform) {
    private var job: Job? = null

    fun start(scope: CoroutineScope, audio: File, player: MediaPlayer) {
        output.begin(this)
        job = scope.launch(Dispatchers.Main.immediate) {
            val envelope = SpeechEnvelope()
            val decode = launch(Dispatchers.Default) {
                try { withTimeout(60_000L) { decodePreview(audio, envelope) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* A device codec failure must not stop playback. */ }
            }
            try {
                var previous: FloatArray? = null
                while (isActive) {
                    val position = try { player.currentPosition } catch (_: IllegalStateException) { break }
                    envelope.frame(position, previous)?.let { frame ->
                        previous = frame
                        output.publish(this@PreviewAudioMeter, frame)
                    }
                    delay(32)
                }
            } finally {
                decode.cancel()
                output.end(this@PreviewAudioMeter)
            }
        }
    }

    fun stop() {
        job?.cancel(); job = null
        output.end(this)
    }
}

private suspend fun decodePreview(audio: File, envelope: SpeechEnvelope) {
    val extractor = MediaExtractor()
    try {
        FileInputStream(audio).use { extractor.setDataSource(it.fd) }
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return
        if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
            val block = ByteBuffer.allocateDirect(128 * 1024)
            while (!envelope.full) {
                currentCoroutineContext().ensureActive()
                block.clear()
                val size = extractor.readSampleData(block, 0)
                if (size < 0) break
                block.position(0); block.limit(size)
                envelope.readPcm(block, format)
                if (!extractor.advance()) break
            }
        } else {
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputEnded = false
                var pcm = format
                while (!envelope.full) {
                    currentCoroutineContext().ensureActive()
                    if (!inputEnded) {
                        val index = codec.dequeueInputBuffer(3_000)
                        if (index >= 0) {
                            val input = checkNotNull(codec.getInputBuffer(index))
                            input.clear()
                            val size = extractor.readSampleData(input, 0)
                            if (size < 0) {
                                inputEnded = true
                                codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            } else {
                                codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val index = codec.dequeueOutputBuffer(info, 3_000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) pcm = codec.outputFormat
                    if (index >= 0) {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val data = checkNotNull(codec.getOutputBuffer(index))
                                data.position(info.offset); data.limit(info.offset + info.size)
                                envelope.readPcm(data, pcm)
                            }
                        } finally { codec.releaseOutputBuffer(index, false) }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            } finally { codec.release() }
        }
        envelope.flush()
    } finally { extractor.release() }
}

private fun SpeechEnvelope.readPcm(data: ByteBuffer, format: MediaFormat) {
    val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        else AudioFormat.ENCODING_PCM_16BIT
    require(encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_PCM_FLOAT)
    append(data, format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
        encoding == AudioFormat.ENCODING_PCM_FLOAT)
}
