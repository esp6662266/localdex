package com.localdex.scrcpy

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

/** Plays scrcpy's raw 48 kHz stereo PCM stream through the phone audio output. */
class AudioPlayer(
    private val input: InputStream,
    private val onUnavailable: (String) -> Unit,
) {
    companion object {
        private const val TAG = "AudioPlayer"
        private const val CODEC_ID_RAW = 0x00726177 // "raw"
        private const val SAMPLE_RATE = 48_000
        private const val MAX_PACKET_SIZE = 1024 * 1024
    }

    @Volatile
    private var running = true

    private var track: AudioTrack? = null
    private val thread = Thread({ runPlayer() }, "localdex-audio")

    fun start() = thread.start()

    fun stop() {
        running = false
        thread.interrupt()
        try {
            input.close()
        } catch (_: IOException) {
            // Closing the stream is how the blocking reader is released.
        }
    }

    private fun runPlayer() {
        try {
            val stream = DataInputStream(input)
            when (val codecId = stream.readInt()) {
                0 -> {
                    onUnavailable("기기에서 오디오 캡처를 지원하지 않습니다.")
                    return
                }
                1 -> {
                    onUnavailable("오디오 캡처 설정 오류가 발생했습니다.")
                    return
                }
                CODEC_ID_RAW -> Unit
                else -> {
                    onUnavailable("지원하지 않는 오디오 코덱: 0x${codecId.toString(16)}")
                    return
                }
            }

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                // Exclude LocalDex's own playback from capture to prevent a feedback loop.
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                .build()
            val minBuffer = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(16 * 1024)
            val player = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuffer * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            track = player
            player.play()
            Log.i(TAG, "Raw audio playback started (48 kHz stereo)")

            val header = ByteArray(12)
            while (running) {
                stream.readFully(header)
                val size = readInt(header, 8)
                if (size <= 0 || size > MAX_PACKET_SIZE) {
                    throw IOException("Invalid audio packet size $size")
                }
                val payload = ByteArray(size)
                stream.readFully(payload)
                var offset = 0
                while (running && offset < payload.size) {
                    val written = player.write(
                        payload,
                        offset,
                        payload.size - offset,
                        AudioTrack.WRITE_BLOCKING
                    )
                    if (written < 0) throw IOException("AudioTrack write failed: $written")
                    offset += written
                }
            }
        } catch (e: Exception) {
            if (running) {
                Log.w(TAG, "Audio stream ended", e)
                onUnavailable(e.message ?: e.javaClass.simpleName)
            }
        } finally {
            track?.let { player ->
                try {
                    player.pause()
                    player.flush()
                    player.release()
                } catch (_: IllegalStateException) {
                    // Already released by the platform.
                }
            }
            track = null
        }
    }

    private fun readInt(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xff) shl 24) or
            ((data[offset + 1].toInt() and 0xff) shl 16) or
            ((data[offset + 2].toInt() and 0xff) shl 8) or
            (data[offset + 3].toInt() and 0xff)
    }
}
