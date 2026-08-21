package com.localdex.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Reads the scrcpy v4.1 video stream and decodes it onto a [Surface].
 *
 * Stream layout (send_dummy_byte=false, send_device_meta=false, defaults otherwise):
 *   [4B codec id ("h264")]
 *   then packets, each starting with a 12-byte header:
 *     - session packet (MSB of first byte set): [4B flags][4B width][4B height], no payload
 *     - frame packet: [8B pts+flags][4B size][size bytes of H.264]
 *       flags: bit62 = codec config (SPS/PPS), bit61 = key frame
 */
class VideoDecoder(
    private val input: InputStream,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    companion object {
        private const val TAG = "VideoDecoder"

        private const val CODEC_ID_H264 = 0x68323634
        private const val FLAG_CONFIG = 1L shl 62
        private const val FLAG_KEY_FRAME = 1L shl 61
        private const val MAX_PENDING_GOP_BYTES = 32 * 1024 * 1024

        private const val PTS_MASK = (1L shl 61) - 1
    }

    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var renderEnabled = false

    @Volatile
    private var running = true

    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null

    private var videoWidth = 0
    private var videoHeight = 0
    private var needsReconfigure = false
    private var latestCodecConfig: ByteArray? = null
    private val pendingGop = ArrayDeque<EncodedFrame>()
    private var pendingGopBytes = 0

    private data class EncodedFrame(val data: ByteArray, val ptsUs: Long)

    private val readerThread = Thread({ runReader() }, "localdex-video")

    fun start() {
        readerThread.start()
    }

    /** Must be called (once the viewer's surface exists) before decoding can begin. */
    fun setSurface(surface: Surface) {
        if (!surface.isValid) {
            Log.i(TAG, "Ignoring an invalid viewer Surface")
            return
        }
        Log.i(TAG, "Viewer Surface attached")
        this.surface = surface
        renderEnabled = true
        // Only the reader thread creates/releases codecs. Reconfiguration on its next
        // packet avoids racing MediaCodec with Surface callbacks on the UI thread.
        needsReconfigure = true
    }

    /** The viewer's surface is going away; keep decoding but stop rendering. */
    fun clearSurface() {
        Log.i(TAG, "Viewer Surface detached; buffering from the next key frame")
        renderEnabled = false
        surface = null
        needsReconfigure = true
    }

    fun stop() {
        running = false
        readerThread.interrupt()
        try {
            input.close()
        } catch (e: IOException) {
            // Closing is what unblocks the reader; nothing to do.
        }
    }

    private fun runReader() {
        try {
            val dis = DataInputStream(input)

            val codecId = dis.readInt()
            if (codecId != CODEC_ID_H264) {
                throw IOException("Unexpected codec id 0x${Integer.toHexString(codecId)}")
            }

            val header = ByteArray(12)
            while (running) {
                dis.readFully(header)

                if ((header[0].toInt() and 0x80) != 0) {
                    // Session packet: capture (re)started, possibly with a new size.
                    val width = readInt(header, 4)
                    val height = readInt(header, 8)
                    Log.i(TAG, "Video session: ${width}x$height")
                    if (videoWidth != 0 && (width != videoWidth || height != videoHeight)) {
                        needsReconfigure = true
                    }
                    videoWidth = width
                    videoHeight = height
                    onVideoSize(width, height)
                    continue
                }

                val ptsAndFlags = readLong(header, 0)
                val size = readInt(header, 8)
                if (size <= 0 || size > 16 * 1024 * 1024) {
                    throw IOException("Implausible packet size $size — stream out of sync")
                }
                val payload = ByteArray(size)
                dis.readFully(payload)

                val isConfig = (ptsAndFlags and FLAG_CONFIG) != 0L
                if (isConfig) {
                    // Keep the most recent SPS/PPS. If the physical screen goes off,
                    // the viewer Surface is destroyed but the network stream continues;
                    // this cached config lets a newly created Surface resume decoding.
                    latestCodecConfig = payload
                    if (surface != null && (codec == null || needsReconfigure)) {
                        if (recreateCodec()) needsReconfigure = false
                    }
                    if (codec != null) {
                        submit(payload, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                    }
                } else {
                    if (surface == null) {
                        if (codec != null) releaseCodec()
                        bufferWhileSurfaceIsUnavailable(payload, ptsAndFlags)
                        continue
                    }
                    if (codec == null || needsReconfigure) {
                        val config = latestCodecConfig ?: continue
                        if (!recreateCodec()) continue
                        needsReconfigure = false
                        if (!submit(config, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) continue
                        // Rebuild decoder references from the most recent key frame;
                        // otherwise waking in the middle of a GOP can remain black.
                        pendingGop.forEach { frame ->
                            if (!submit(frame.data, frame.ptsUs, 0)) return@forEach
                        }
                        Log.i(TAG, "Replayed ${pendingGop.size} buffered video frames")
                        pendingGop.clear()
                        pendingGopBytes = 0
                    }
                    submit(payload, ptsAndFlags and PTS_MASK, 0)
                }
            }
        } catch (e: Exception) {
            if (running) {
                Log.e(TAG, "Video stream ended", e)
                onError("DeX 영상 연결이 종료됐습니다: ${e.message}")
            }
        } finally {
            releaseCodec()
        }
    }

    private fun bufferWhileSurfaceIsUnavailable(payload: ByteArray, ptsAndFlags: Long) {
        if ((ptsAndFlags and FLAG_KEY_FRAME) != 0L) {
            pendingGop.clear()
            pendingGopBytes = 0
        }
        // Frames are useful only when the chain begins at a key frame.
        if (pendingGop.isEmpty() && (ptsAndFlags and FLAG_KEY_FRAME) == 0L) return
        if (pendingGopBytes + payload.size > MAX_PENDING_GOP_BYTES) {
            pendingGop.clear()
            pendingGopBytes = 0
            return
        }
        pendingGop.addLast(EncodedFrame(payload, ptsAndFlags and PTS_MASK))
        pendingGopBytes += payload.size
    }

    private fun recreateCodec(): Boolean {
        releaseCodec()
        val outputSurface = surface ?: return false

        return try {
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                videoWidth,
                videoHeight
            )
            val newCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            newCodec.configure(format, outputSurface, null, 0)
            newCodec.start()
            codec = newCodec

            outputThread = Thread(
                { drainOutput(newCodec) },
                "localdex-video-out"
            ).also { it.start() }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not create decoder for the current Surface", e)
            releaseCodec()
            false
        }
    }

    private fun submit(data: ByteArray, ptsUs: Long, flags: Int): Boolean {
        val currentCodec = codec ?: return false
        return try {
            while (running && codec === currentCodec) {
                val index = currentCodec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val buffer = currentCodec.getInputBuffer(index) ?: continue
                    buffer.clear()
                    buffer.put(data)
                    currentCodec.queueInputBuffer(index, 0, data.size, ptsUs, flags)
                    return true
                }
            }
            false
        } catch (e: IllegalStateException) {
            // A Surface can disappear between the callback and this packet. Treat it as
            // a temporary viewer loss, not a fatal DeX-session/network failure.
            Log.i(TAG, "Decoder Surface changed; waiting for a new Surface")
            if (codec === currentCodec) releaseCodec()
            needsReconfigure = true
            false
        }
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running && this.codec === codec) {
                val index = codec.dequeueOutputBuffer(info, 50_000)
                if (index >= 0) {
                    // Render immediately: the source display is live, latency beats pacing.
                    codec.releaseOutputBuffer(index, renderEnabled)
                }
            }
        } catch (e: IllegalStateException) {
            // Codec was released under us during stop/reconfigure; expected.
        }
    }

    private fun releaseCodec() {
        val oldCodec = codec
        codec = null
        outputThread?.interrupt()
        outputThread = null
        if (oldCodec != null) {
            try {
                oldCodec.stop()
            } catch (e: IllegalStateException) {
                // Already stopped.
            }
            try {
                oldCodec.release()
            } catch (e: IllegalStateException) {
                // Already released by the platform after its Surface disappeared.
            }
        }
    }

    private fun readInt(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xff) shl 24) or
            ((data[offset + 1].toInt() and 0xff) shl 16) or
            ((data[offset + 2].toInt() and 0xff) shl 8) or
            (data[offset + 3].toInt() and 0xff)
    }

    private fun readLong(data: ByteArray, offset: Int): Long {
        return (readInt(data, offset).toLong() shl 32) or
            (readInt(data, offset + 4).toLong() and 0xffffffffL)
    }
}
