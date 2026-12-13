package app.pillion.android.aa

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import app.pillion.core.Logger

/**
 * Decodes Android Auto's H.264 straight onto [surface] (the SDL remote display's view, or the preview).
 * Input is fed from the session's reader thread; a small output thread renders decoded frames.
 *
 * The last SPS/PPS is remembered so the decoder can be rebuilt after an error without waiting for the
 * phone to resend it; [onNeedKeyframe] asks the session to make the phone send a fresh IDR.
 */
class AaVideoDecoder(
    private val surface: Surface,
    private val width: Int,
    private val height: Int,
    private val onNeedKeyframe: () -> Unit,
) {
    private var codec: MediaCodec? = null
    private var output: Thread? = null
    @Volatile private var running = false
    private var codecConfig: ByteArray? = null
    private var ptsUs = 0L
    private var dropped = 0
    @Volatile var renderedFrames = 0L
        private set

    @Synchronized
    fun start() {
        if (codec != null) return
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(format, surface, null, 0)
        c.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
        c.start()
        codec = c
        running = true
        output = Thread({ drain(c) }, "aa-video-out").also { it.start() }
        Logger.d("aa video: decoder ${c.name} started ${width}x$height")
        codecConfig?.let { queue(c, it, 0, it.size, MediaCodec.BUFFER_FLAG_CODEC_CONFIG) }
    }

    /** Feed one access unit. Codec config (SPS/PPS) is remembered and flagged. */
    @Synchronized
    fun feed(data: ByteArray, offset: Int, length: Int, isConfig: Boolean) {
        // Only the CODEC_CONFIG message is flagged: a data frame may carry in-band SPS/PPS + an IDR
        // slice together, and flagging that as config would drop the picture.
        val config = isConfig
        if (config) codecConfig = data.copyOfRange(offset, offset + length)
        val c = codec ?: return
        try {
            queue(c, data, offset, length, if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
        } catch (e: MediaCodec.CodecException) {
            Logger.e("aa video: codec error (recoverable=${e.isRecoverable}, transient=${e.isTransient}) — restarting", e)
            restart()
        } catch (e: IllegalStateException) {
            Logger.e("aa video: decoder in bad state — restarting", e)
            restart()
        }
    }

    private fun queue(c: MediaCodec, data: ByteArray, offset: Int, length: Int, flags: Int) {
        val idx = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (idx < 0) {
            // Decoder is backed up; dropping a P-frame corrupts the picture until the next IDR.
            if (++dropped % 30 == 1) Logger.d("aa video: decoder busy — dropped frame ($dropped so far)")
            onNeedKeyframe()
            return
        }
        val buf = c.getInputBuffer(idx) ?: return
        buf.clear()
        if (length > buf.capacity()) {
            Logger.d("aa video: frame of $length B exceeds input buffer ${buf.capacity()} — dropped")
            c.queueInputBuffer(idx, 0, 0, ptsUs, 0)
            onNeedKeyframe()
            return
        }
        buf.put(data, offset, length)
        ptsUs += 33_333
        c.queueInputBuffer(idx, 0, length, ptsUs, flags)
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                val idx = c.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
                if (idx >= 0) {
                    c.releaseOutputBuffer(idx, info.size > 0)
                    if (info.size > 0 && ++renderedFrames == 1L) Logger.d("aa video: first frame rendered")
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Logger.d("aa video: output format ${c.outputFormat}")
                }
            } catch (e: IllegalStateException) {
                if (running) Logger.d("aa video: output loop stopped (${e.message})")
                return
            }
        }
    }

    @Synchronized
    private fun restart() {
        stopCodec()
        runCatching { start() }.onFailure { Logger.e("aa video: decoder restart failed", it) }
        onNeedKeyframe()
    }

    private fun stopCodec() {
        running = false
        output?.let { if (it != Thread.currentThread()) runCatching { it.join(300) } }
        output = null
        codec?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        codec = null
    }

    @Synchronized
    fun release() {
        stopCodec()
        Logger.d("aa video: decoder released ($renderedFrames frames rendered)")
    }

    private companion object {
        const val INPUT_TIMEOUT_US = 50_000L
        const val OUTPUT_TIMEOUT_US = 20_000L
    }
}
