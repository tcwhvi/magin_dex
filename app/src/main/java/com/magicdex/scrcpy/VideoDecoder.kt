package com.magicdex.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch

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
    /**
     * Called when the decoder had to be rebuilt around a surface swap. The capture
     * is change-driven: on a static screen no new frame would arrive, so the viewer
     * asks the server for a fresh keyframe.
     */
    private val onNeedKeyframe: (() -> Unit)? = null,
) {
    companion object {
        private const val TAG = "VideoDecoder"

        private const val CODEC_ID_H264 = 0x68323634
        private const val FLAG_CONFIG = 1L shl 62

        private const val PTS_MASK = (1L shl 61) - 1
    }

    @Volatile
    private var surface: Surface? = null
    private val surfaceLatch = CountDownLatch(1)

    @Volatile
    private var renderEnabled = false

    @Volatile
    private var running = true

    private val codecLock = Any()

    private var codec: MediaCodec? = null

    /** Last SPS/PPS seen on the stream, replayed after a codec restart. */
    private var lastConfig: ByteArray? = null
    private var outputThread: Thread? = null

    private var videoWidth = 0
    private var videoHeight = 0
    private var needsReconfigure = false

    /**
     * The codec can die under us: when its output surface is released (presentation
     * swap, fold, screen re-arrangement) the platform decoder may transition to
     * Released on its own. Every submit then throws "Invalid to call at Released
     * state" and the video stays black forever unless the codec is rebuilt.
     */
    @Volatile
    private var codecDead = false
    private var lastRecoverAt = 0L

    /** Uptime of the last frame the drain thread pulled out of the decoder. */
    @Volatile
    private var lastFrameAt = 0L

    /** Uptime of the last packet the reader managed to queue into the decoder. */
    @Volatile
    private var lastSubmitAt = 0L

    private val readerThread = Thread({ runReader() }, "magicdex-video")

    private val watchdogThread = Thread({
        // The platform decoder can stall silently after a surface storm (fold):
        // no exceptions, no frames, black screen forever. A packet was queued after
        // the last frame came out and nothing has rendered for seconds — rebuild.
        // An idle screen sends no packets at all, so it never triggers this.
        while (running) {
            try {
                Thread.sleep(2_000L)
            } catch (e: InterruptedException) {
                return@Thread
            }
            if (!running || !renderEnabled) continue
            val s = surface
            if (s == null || !s.isValid()) continue
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastFrameAt > 2_500L && lastSubmitAt > lastFrameAt) {
                Log.w(TAG, "no frames for ${now - lastFrameAt} ms, forcing a rebuild")
                synchronized(codecLock) {
                    codecDead = true
                }
                lastRecoverAt = 0L
                recoverCodec()
                onNeedKeyframe?.invoke()
            }
        }
    }, "magicdex-video-wd")

    fun start() {
        readerThread.start()
        lastFrameAt = android.os.SystemClock.uptimeMillis()
        lastSubmitAt = lastFrameAt
        watchdogThread.start()
    }

    /** Must be called (once the viewer's surface exists) before decoding can begin. */
    fun setSurface(surface: Surface) {
        if (!surface.isValid()) {
            Log.w(TAG, "setSurface: invalid surface ignored")
            return
        }
        synchronized(codecLock) {
            this.surface = surface
            val currentCodec = codec
            var attached = false
            if (currentCodec != null && !codecDead) {
                // Viewer came back after being backgrounded: point the codec at the new surface.
                try {
                    currentCodec.setOutputSurface(surface)
                    attached = true
                } catch (e: Exception) {
                    // The decoder released itself when its old surface died; rebuild it.
                    Log.w(TAG, "Codec lost its output surface, rebuilding", e)
                    codecDead = true
                }
            }
            Log.i(
                TAG,
                "setSurface: codec=${currentCodec != null} dead=$codecDead attached=$attached config=${lastConfig != null}"
            )
            if (!attached) {
                // No usable codec (first start, surface swap, or it was torn down):
                // rebuild it here and replay the last SPS/PPS, otherwise video would wait
                // for a config packet that may never come (folding does not restart capture).
                val config = lastConfig
                if (config != null && videoWidth > 0 && videoHeight > 0) {
                    try {
                        recreateCodec()
                        if (codec != null) submit(config, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                        // The screen may be static: ask for a fresh keyframe so the
                        // re-created surface actually gets a picture.
                        onNeedKeyframe?.invoke()
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not restart the decoder", e)
                    }
                }
            }
            Unit
        }
        renderEnabled = true
        surfaceLatch.countDown()
    }

    /** The viewer's surface is going away; keep decoding but stop rendering. */
    fun clearSurface(goingAway: Surface? = null) {
        synchronized(codecLock) {
            // Two viewers briefly coexist around a fold (the old one on the sleeping
            // main display stops after the new one on the cover has already attached
            // its surface). Only the surface that is actually current may switch
            // rendering off, or the live presentation goes black for good.
            if (goingAway != null && surface !== goingAway) return
            renderEnabled = false
            // The output surface is about to be released; some platform decoders tear
            // themselves down with it, so rebuild on the next surface instead of
            // trusting the old instance.
            if (codec != null) codecDead = true
        }
    }

    fun stop() {
        running = false
        readerThread.interrupt()
        watchdogThread.interrupt()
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
                throw IOException("未知的编码器 ID 0x${Integer.toHexString(codecId)}")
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
                    throw IOException("数据包大小异常（$size）—— 码流已不同步")
                }
                val payload = ByteArray(size)
                dis.readFully(payload)

                val isConfig = (ptsAndFlags and FLAG_CONFIG) != 0L
                if (isConfig) {
                    // Config packets (SPS/PPS) open every capture session; this is the
                    // safe moment to (re)create the codec.
                    lastConfig = payload.copyOf()
                    surfaceLatch.await()
                    if (codec == null || needsReconfigure || codecDead) {
                        try {
                            recreateCodec()
                            needsReconfigure = false
                        } catch (e: Exception) {
                            // Never kill the stream over a codec hiccup; retry on the
                            // next frame via recoverCodec().
                            Log.w(TAG, "Codec creation failed, will retry", e)
                            needsReconfigure = true
                        }
                    }
                    submit(payload, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                } else {
                    if (codec == null || codecDead) recoverCodec()
                    submit(payload, ptsAndFlags and PTS_MASK, 0)
                }
            }
        } catch (e: Exception) {
            if (running) {
                Log.e(TAG, "Video stream ended", e)
                onError("视频流结束：${e.message}")
            }
        } finally {
            releaseCodec()
        }
    }

    private fun recreateCodec() {
        val target = surface
        if (target == null || !target.isValid()) {
            // The display is being re-arranged (fold/unfold): keep the frames queued and
            // retry when a live surface arrives. Configuring a released surface throws
            // "已释放状态下不能调用", which used to kill the whole session.
            needsReconfigure = true
            return
        }
        synchronized(codecLock) {
        releaseCodec()

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight)
        val newCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            newCodec.configure(format, target, null, 0)
            newCodec.start()
        } catch (e: Exception) {
            try {
                newCodec.release()
            } catch (ignored: Exception) {
                // Already unusable.
            }
            throw e
        }
        codec = newCodec
        codecDead = false
        // A live surface exists (recreateCodec returns early otherwise): render.
        renderEnabled = true

        outputThread = Thread({ drainOutput(newCodec) }, "magicdex-video-out").also { it.start() }
            Unit
        }
    }

    /**
     * The codec died under us (surface swap race): rebuild it and replay SPS/PPS.
     * Throttled so a persistently unusable surface cannot spin the reader thread.
     */
    private fun recoverCodec() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastRecoverAt < 1_000L) return
        lastRecoverAt = now
        synchronized(codecLock) {
            if (codec != null && !codecDead) return
            val config = lastConfig ?: return
            try {
                recreateCodec()
                if (codec != null) {
                    Log.i(TAG, "Decoder rebuilt after losing its surface")
                    submit(config, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Decoder rebuild failed, will retry", e)
                codecDead = true
            }
        }
    }

    private fun submit(data: ByteArray, ptsUs: Long, flags: Int): Boolean {
        val currentCodec = codec ?: return false
        try {
            while (running) {
                val index = currentCodec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val buffer = currentCodec.getInputBuffer(index) ?: continue
                    buffer.clear()
                    buffer.put(data)
                    currentCodec.queueInputBuffer(index, 0, data.size, ptsUs, flags)
                    lastSubmitAt = android.os.SystemClock.uptimeMillis()
                    return true
                }
            }
        } catch (e: IllegalStateException) {
            // The codec was reconfigured or released while this frame was in flight.
            Log.w(TAG, "Dropped a frame: ${e.message}")
            codecDead = true
        }
        return false
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var renderedFrames = 0
        try {
            while (running) {
                val index = codec.dequeueOutputBuffer(info, 50_000)
                if (index >= 0) {
                    // Render immediately: the source display is live, latency beats pacing.
                    codec.releaseOutputBuffer(index, renderEnabled)
                    lastFrameAt = android.os.SystemClock.uptimeMillis()
                    renderedFrames++
                    if (renderedFrames == 1) {
                        Log.i(TAG, "first frame after rebuild rendered (render=$renderEnabled)")
                    }
                }
            }
        } catch (e: IllegalStateException) {
            // Codec was released under us during stop/reconfigure; expected. If it is
            // still the current codec, the reader thread rebuilds it.
            if (this.codec === codec) codecDead = true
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
            oldCodec.release()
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
