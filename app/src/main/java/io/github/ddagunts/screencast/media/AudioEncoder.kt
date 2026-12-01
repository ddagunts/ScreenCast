package io.github.ddagunts.screencast.media

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import io.github.ddagunts.screencast.util.logE
import io.github.ddagunts.screencast.util.logI
import io.github.ddagunts.screencast.util.logW
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * AAC-LC encoder. If a MediaProjection is supplied (API 29+) and RECORD_AUDIO is granted,
 * captures device playback audio via AudioPlaybackCaptureConfiguration. Otherwise feeds
 * silence — Chromecast's ExoPlayer requires an audio track in the HLS stream regardless.
 */
class AudioEncoder(
    val sampleRate: Int = 44100,
    val channelCount: Int = 2,
    private val bitrate: Int = 128_000,
) {
    interface Sink {
        fun onAacFrame(data: ByteArray, ptsUs: Long)
    }

    private lateinit var codec: MediaCodec
    @Volatile private var running = false
    private var sink: Sink? = null
    private var audioRecord: AudioRecord? = null
    private var pumpThread: Thread? = null
    // Wall-clock origin of ptsUs = 0; used to pace the silence fallback.
    private var startNs: Long = 0
    private val samplesPerFrame = 1024   // AAC-LC canonical
    private val frameDurationUs: Long = 1_000_000L * samplesPerFrame / sampleRate
    private val frameBytes = samplesPerFrame * channelCount * 2
    private var ptsUs: Long = 0

    fun start(sink: Sink, projection: MediaProjection? = null) {
        this.sink = sink
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameBytes)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        setupPlaybackCapture(projection)
        audioRecord?.startRecording()
        running = true
        startNs = System.nanoTime()
        pumpThread = thread(name = "audio-encoder", isDaemon = true) { pump() }
        logI("audio encoder started ${sampleRate}Hz ch=${channelCount} capture=${audioRecord != null}")
    }

    fun stop() {
        running = false
        // Stopping the recorder unblocks a pending read(); then wait for the
        // pump to exit before releasing anything it uses. Releasing the codec
        // under a running pump threw IllegalStateException on that thread,
        // which is uncaught and takes the whole process down.
        runCatching { audioRecord?.stop() }
        runCatching { pumpThread?.join(1_000) }
        pumpThread = null
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    // Playback capture piggy-backs on the existing MediaProjection grant — the user
    // is not prompted twice. RECORD_AUDIO is still required because AudioRecord.Builder
    // checks it unconditionally, even though we never touch the microphone.
    @SuppressLint("MissingPermission")
    private fun setupPlaybackCapture(projection: MediaProjection?) {
        if (projection == null) { logI("audio: no projection — streaming silence"); return }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) { logI("audio: API<29 — streaming silence"); return }
        try {
            // USAGE_UNKNOWN would scoop up any app that doesn't tag its stream —
            // including notification tones and voice-message previews — which is a
            // privacy surprise for a screen-casting app. Keep it to media + game.
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
            val channelMask = if (channelCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            val bufSize = maxOf(minBuf, frameBytes * 4)
            audioRecord = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufSize)
                .setAudioPlaybackCaptureConfig(config)
                .build()
            logI("audio: playback capture ready (bufSize=$bufSize min=$minBuf)")
        } catch (e: SecurityException) {
            logW("audio: RECORD_AUDIO not granted — streaming silence")
        } catch (e: Throwable) {
            logE("audio: playback capture setup failed — streaming silence", e)
        }
    }

    private fun pump() {
        try {
            pumpLoop()
        } catch (e: IllegalStateException) {
            // Codec torn down underneath us (stop() timed out on the join).
            if (running) logE("audio pump failed", e)
        }
    }

    private fun pumpLoop() {
        val silence = ByteArray(frameBytes)
        val info = MediaCodec.BufferInfo()
        val rec = audioRecord
        while (running) {
            val inIdx = codec.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val inBuf: ByteBuffer? = codec.getInputBuffer(inIdx)
                if (inBuf == null) { logW("audio input buffer null at idx=$inIdx"); continue }
                inBuf.clear()
                var queued = if (rec != null) readFull(rec, inBuf, frameBytes) else 0
                if (queued <= 0) {
                    if (!running) break
                    // No captured PCM: no RECORD_AUDIO, API < 29, or the
                    // recorder failed. Feed silence, paced to real time. The
                    // encoder accepts input far faster than real time, and
                    // the segmenter only consumes audio up to the current
                    // video PTS, so unpaced silence piled up in memory
                    // without bound and kept a core busy.
                    inBuf.clear()
                    inBuf.put(silence)
                    queued = frameBytes
                    paceTo(ptsUs)
                }
                codec.queueInputBuffer(inIdx, 0, queued, ptsUs, 0)
                ptsUs += frameDurationUs
            }
            // Drain output
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, 0)
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (outIdx < 0) break
                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    val buf = codec.getOutputBuffer(outIdx)
                    if (buf != null) {
                        val raw = ByteArray(info.size)
                        buf.position(info.offset); buf.limit(info.offset + info.size); buf.get(raw)
                        sink?.onAacFrame(raw, info.presentationTimeUs)
                    }
                }
                codec.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    // Sleep until the wall clock reaches the media time `ptsUs`.
    private fun paceTo(ptsUs: Long) {
        val aheadNs = startNs + ptsUs * 1_000 - System.nanoTime()
        if (aheadNs <= 0) return
        try {
            Thread.sleep(aheadNs / 1_000_000, (aheadNs % 1_000_000).toInt())
        } catch (_: InterruptedException) {
        }
    }

    private fun readFull(rec: AudioRecord, inBuf: ByteBuffer, want: Int): Int {
        var total = 0
        while (total < want && running) {
            // read(ByteBuffer) writes at the buffer's position but doesn't
            // advance it, so move it ourselves or a short read gets
            // overwritten by the next one.
            inBuf.position(total)
            val n = rec.read(inBuf, want - total)
            if (n <= 0) break
            total += n
        }
        return total
    }
}
