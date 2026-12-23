package id.filekit.app.core.media

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.compress.Level
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The file is damaged or cannot be opened. */
class MediaUnreadable(message: String) : RuntimeException(message)

/** The file has no audio track. */
class MediaNoAudio : RuntimeException("no audio track")

/** This device has no codec for the format, or the codec cannot start. */
class MediaUnsupported(message: String) : RuntimeException(message)

/** Making a video needs a newer Android: see [MediaOps.CAN_MAKE_VIDEO]. */
class VideoNeedsAndroid : RuntimeException("making a video needs Android 8.0")

/** Naming of the two audio targets of spec/formats.json. */
enum class AudioTarget(val id: String, val ext: String) {
    AAC("aac", "m4a"),
    WAV("wav", "wav"),
}

/**
 * Audio and video work with the Android framework only: MediaExtractor reads, MediaCodec
 * decodes and encodes, MediaMuxer writes MP4/M4A. Presets follow spec/COMPRESSION.md.
 * Video goes out as H.264 + AAC in MP4; audio goes out as AAC in M4A or as PCM in WAV.
 */
object MediaOps {

    /**
     * Encoding pictures from a surface ran out of memory or ended in nothing on Android 5 and 6 (seen
     * with the software encoders of the emulator); 8.0 is the oldest that this is known to work on.
     */
    val CAN_MAKE_VIDEO = Build.VERSION.SDK_INT >= 26

    private const val TIMEOUT_US = 10_000L
    private const val STALL_MS = 20_000L

    fun audioBitrate(level: Level): Int = when (level) {
        Level.HIGH -> 256_000
        Level.MEDIUM -> 128_000
        Level.LOW -> 64_000
    }

    fun videoAudioBitrate(level: Level): Int = when (level) {
        Level.HIGH -> 160_000
        Level.MEDIUM -> 128_000
        Level.LOW -> 64_000
    }

    fun videoMaxShortSide(level: Level): Int = when (level) {
        Level.HIGH -> 1080
        Level.MEDIUM -> 720
        Level.LOW -> 480
    }

    fun videoBitsPerPixel(level: Level): Double = when (level) {
        Level.HIGH -> 0.10
        Level.MEDIUM -> 0.07
        Level.LOW -> 0.045
    }

    fun videoMaxFps(level: Level): Int = if (level == Level.LOW) 30 else 0

    /** Duration in microseconds, or 0 when the file cannot be read. */
    fun durationUs(file: File): Long = try {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.absolutePath)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.times(1000L) ?: 0L
        } finally {
            try { mmr.release() } catch (_: Exception) { }
        }
    } catch (e: Exception) {
        0L
    }

    // --- Audio -----------------------------------------------------------------

    /**
     * Decode the first audio track of [source] (an audio file or the audio of a video) and
     * write [dest] as AAC in M4A ([targetId] "aac") or PCM in WAV ("wav"). [startUs] and
     * [endUs] trim the clip; 0 for [endUs] means to the end. Output starts at time 0.
     */
    fun transcodeAudio(
        source: File,
        dest: File,
        targetId: String,
        level: Level,
        mono: Boolean = false,
        startUs: Long = 0L,
        endUs: Long = 0L,
        bitrate: Int = audioBitrate(level),
        /** Another encoder and container than AAC in MP4, such as Opus in WebM for a slideshow. */
        mime: String = MediaFormat.MIMETYPE_AUDIO_AAC,
        container: Int = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
        /** A sample rate the encoder needs (Opus: 48 kHz); 0 keeps the source's. */
        rate: Int = 0,
        check: () -> Unit,
    ) {
        val wav = if (isWav(source)) parseWav(source) else null
        val info = if (wav == null) audioTrackInfo(source) else null
        val srcRate = wav?.sampleRate ?: info?.sampleRate ?: 44_100
        val srcChannels = wav?.channels ?: info?.channels ?: 2
        val duration = wav?.let(::wavDurationUs) ?: info?.durationUs?.takeIf { it > 0 } ?: durationUs(source)
        val start = startUs.coerceAtLeast(0L)
        val end = when {
            endUs <= 0L -> if (duration > 0) duration else Long.MAX_VALUE
            duration > 0 -> min(endUs, duration)
            else -> endUs
        }
        if (end <= start) throw MediaUnreadable("empty trim range")

        if (targetId == AudioTarget.WAV.id) {
            val sink = WavSink(dest, srcRate, srcChannels)
            try {
                val pipeline = PcmPipeline(srcRate, srcChannels, srcRate, srcChannels, start, end) { s, f -> sink.write(s, f) }
                decodeAudio(source, wav, pipeline, start, end, check)
                pipeline.flush()
                sink.finish()
            } finally {
                sink.close()
            }
            return
        }

        val dstRate = when {
            rate > 0 -> rate
            level == Level.LOW && srcRate > 32_000 -> 32_000
            else -> srcRate
        }
        val dstChannels = if (mono || srcChannels == 1) 1 else 2
        val sink = AacSink(dest, dstRate, dstChannels, bitrate, check, mime, container)
        try {
            val pipeline = PcmPipeline(srcRate, srcChannels, dstRate, dstChannels, start, end) { s, f -> sink.write(s, f) }
            decodeAudio(source, wav, pipeline, start, end, check)
            pipeline.flush()
            sink.finish()
        } finally {
            sink.close()
        }
    }

    private fun decodeAudio(
        source: File, wav: WavInfo?, pipeline: PcmPipeline,
        startUs: Long, endUs: Long, check: () -> Unit,
    ) {
        if (wav != null) decodeWav(source, wav, pipeline, check)
        else decodeCodecAudio(source, pipeline, startUs, endUs, check)
    }

    private fun decodeWav(source: File, wav: WavInfo, pipeline: PcmPipeline, check: () -> Unit) {
        val bytesPerSample = wav.bits / 8
        val frameBytes = bytesPerSample * wav.channels
        if (frameBytes <= 0) throw MediaUnreadable("bad WAV file")
        RandomAccessFile(source, "r").use { raf ->
            raf.seek(wav.dataOffset)
            var remaining = wav.dataSize
            var framePos = 0L
            val chunkFrames = max(1, (64 * 1024) / frameBytes)
            val buf = ByteArray(chunkFrames * frameBytes)
            while (remaining >= frameBytes) {
                check()
                val want = min(remaining, buf.size.toLong()).toInt() / frameBytes * frameBytes
                if (want <= 0) break
                raf.readFully(buf, 0, want)
                remaining -= want
                val frames = want / frameBytes
                val shorts = ShortArray(frames * wav.channels)
                wavToPcm16(buf, want, wav, shorts)
                pipeline.push(shorts, frames, framePos * 1_000_000L / wav.sampleRate)
                framePos += frames
            }
        }
    }

    private fun decodeCodecAudio(
        source: File, pipeline: PcmPipeline, startUs: Long, endUs: Long, check: () -> Unit,
    ) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            try {
                extractor.setDataSource(source.absolutePath)
            } catch (e: Exception) {
                throw MediaUnreadable("cannot open audio: ${e.message ?: e.javaClass.simpleName}")
            }
            var track = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    track = i
                    break
                }
            }
            if (track < 0) throw MediaNoAudio()
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw MediaUnsupported("unknown audio format")
            decoder = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw MediaUnsupported("no decoder for $mime")
            }
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
            } catch (e: Exception) {
                throw MediaUnsupported("audio decoder cannot start for $mime")
            }
            extractor.selectTrack(track)
            if (startUs > 0) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var outChannels = pipeline.srcChannels
            var lastProgress = SystemClock.uptimeMillis()
            while (!outputDone) {
                check()
                var progress = false
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        progress = true
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        val time = extractor.sampleTime
                        if (size < 0 || time >= endUs) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, time, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        progress = true
                        val of = decoder.outputFormat
                        encoding = of.optInt(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        outChannels = of.optInt(MediaFormat.KEY_CHANNEL_COUNT, outChannels)
                    }
                    outIdx >= 0 -> {
                        progress = true
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size > 0) {
                            val buf = decoder.getOutputBuffer(outIdx)!!
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            buf.get(bytes)
                            pushDecoded(bytes, encoding, outChannels, info.presentationTimeUs, pipeline)
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (eos) outputDone = true
                    }
                }
                if (progress) lastProgress = SystemClock.uptimeMillis()
                else if (SystemClock.uptimeMillis() - lastProgress > STALL_MS) throw MediaUnsupported("audio decoder stalled")
            }
        } catch (e: Exception) {
            if (e is CancelledException || e is MediaUnreadable || e is MediaUnsupported || e is MediaNoAudio) throw e
            throw MediaUnreadable("audio decode failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { decoder?.stop() } catch (_: Exception) { }
            try { decoder?.release() } catch (_: Exception) { }
            try { extractor.release() } catch (_: Exception) { }
        }
    }

    private fun pushDecoded(bytes: ByteArray, encoding: Int, channels: Int, ptsUs: Long, pipeline: PcmPipeline) {
        if (channels <= 0) return
        when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                val frames = bytes.size / (2 * channels)
                if (frames <= 0) return
                val shorts = ShortArray(frames * channels)
                var j = 0
                for (i in 0 until frames * channels) {
                    val lo = bytes[j].toInt() and 0xFF
                    val hi = bytes[j + 1].toInt()
                    shorts[i] = ((hi shl 8) or lo).toShort()
                    j += 2
                }
                pipeline.push(shorts, frames, ptsUs)
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val frames = bytes.size / (4 * channels)
                if (frames <= 0) return
                val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val shorts = ShortArray(frames * channels)
                var i = 0
                while (fb.hasRemaining() && i < shorts.size) {
                    shorts[i++] = (fb.get() * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                }
                pipeline.push(shorts, frames, ptsUs)
            }
            else -> throw MediaUnsupported("unsupported PCM encoding $encoding")
        }
    }

    // --- Video -----------------------------------------------------------------

    /**
     * Re-encode the video track of [source] as H.264 (MP4) at [level] and keep the audio as
     * AAC. [startUs] and [endUs] trim the clip; 0 for [endUs] means to the end.
     */
    fun transcodeVideo(
        source: File,
        dest: File,
        level: Level,
        startUs: Long = 0L,
        endUs: Long = 0L,
        workDir: File,
        check: () -> Unit,
    ) {
        if (!CAN_MAKE_VIDEO) throw VideoNeedsAndroid()
        val extractor = MediaExtractor()
        try {
            try {
                extractor.setDataSource(source.absolutePath)
            } catch (e: Exception) {
                throw MediaUnreadable("cannot open video: ${e.message ?: e.javaClass.simpleName}")
            }
            var videoTrack = -1
            var audioTrack = -1
            var vFormat: MediaFormat? = null
            var duration = 0L
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    if (videoTrack < 0) {
                        videoTrack = i
                        vFormat = f
                    }
                    duration = max(duration, f.optLong(MediaFormat.KEY_DURATION, 0L))
                } else if (mime.startsWith("audio/") && audioTrack < 0) {
                    audioTrack = i
                }
            }
            if (videoTrack < 0 || vFormat == null) throw MediaUnreadable("no video track")
            if (duration <= 0) duration = durationUs(source)
            val srcW = vFormat.optInt(MediaFormat.KEY_WIDTH, 0)
            val srcH = vFormat.optInt(MediaFormat.KEY_HEIGHT, 0)
            if (srcW <= 0 || srcH <= 0) throw MediaUnreadable("bad video size")
            val start = startUs.coerceAtLeast(0L)
            val end = when {
                endUs <= 0L -> if (duration > 0) duration else Long.MAX_VALUE
                duration > 0 -> min(endUs, duration)
                else -> endUs
            }
            if (end <= start) throw MediaUnreadable("empty trim range")

            val cap = videoMaxShortSide(level)
            val shortSide = min(srcW, srcH).toDouble()
            val scale = if (shortSide > cap) cap / shortSide else 1.0
            val outW = even((srcW * scale).roundToInt())
            val outH = even((srcH * scale).roundToInt())
            val srcFps = vFormat.optFloat(MediaFormat.KEY_FRAME_RATE, 30f)
            val fps = max(1, srcFps.roundToInt())
            val outFps = if (videoMaxFps(level) > 0) min(fps, videoMaxFps(level)) else min(fps, 60)
            val bitrate = (outW.toDouble() * outH * outFps * videoBitsPerPixel(level))
                .toLong().coerceIn(150_000L, 25_000_000L).toInt()
            val rotation = vFormat.optInt(MediaFormat.KEY_ROTATION, 0)

            val videoTemp = File(workDir, "video-${System.nanoTime()}.mp4")
            val audioTemp = File(workDir, "audio-${System.nanoTime()}.m4a")
            try {
                val encodedFormat = encodeVideoOnly(source, videoTrack, vFormat, outW, outH, outFps, bitrate, start, end, rotation, videoTemp, check)
                var hasAudio = false
                if (audioTrack >= 0) {
                    try {
                        transcodeAudio(
                            source, audioTemp, AudioTarget.AAC.id, level, false, start, end,
                            bitrate = videoAudioBitrate(level), check = check,
                        )
                        hasAudio = true
                    } catch (e: MediaNoAudio) {
                        hasAudio = false
                    }
                }
                if (hasAudio) {
                    mergeVideoAudio(videoTemp, audioTemp, dest, rotation, encodedFormat, check)
                } else {
                    if (!videoTemp.renameTo(dest)) {
                        videoTemp.copyTo(dest, overwrite = true)
                    }
                }
            } finally {
                videoTemp.delete()
                audioTemp.delete()
            }
        } finally {
            try { extractor.release() } catch (_: Exception) { }
        }
    }

    private fun even(v: Int) = max(16, v and 1.inv())

    /**
     * Takes what the encoder made to the muxer, on a thread of its own: an encoder whose output is
     * not collected takes no more pictures, and the thread that shows them to it would wait forever.
     * Also the one that notices a cancel or a stall while that thread waits.
     */
    private class EncoderOutput(
        private val encoder: MediaCodec, private val mux: MediaMuxer,
        private val startUs: Long, private val endUs: Long, private val check: () -> Unit,
    ) : Thread("filekit-encoder") {
        @Volatile var failure: Exception? = null
            private set
        @Volatile var format: MediaFormat? = null
            private set
        @Volatile var wrote = false
            private set
        @Volatile private var quit = false
        @Volatile private var lastMove = SystemClock.uptimeMillis()

        fun moved() { lastMove = SystemClock.uptimeMillis() }

        /** Ends the thread, so that the codec and the muxer can be released. */
        fun finish() {
            quit = true
            join()
        }

        override fun run() {
            try {
                collect()
            } catch (e: Exception) {
                failure = e
                // Without its encoder, a thread that waits for a free place in the queue goes on.
                try { encoder.release() } catch (_: Exception) { }
            }
        }

        private fun collect() {
            val info = MediaCodec.BufferInfo()
            var track = -1
            while (!quit) {
                check()
                val index = encoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (SystemClock.uptimeMillis() - lastMove > STALL_MS) throw MediaUnsupported("video encoder stalled")
                    continue
                }
                moved()
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && track < 0) {
                    format = encoder.outputFormat
                    track = mux.addTrack(encoder.outputFormat)
                    mux.start()
                }
                if (index < 0) continue
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                val time = info.presentationTimeUs - startUs
                if (info.size > 0 && !config && track >= 0 && time in 0..endUs - startUs) {
                    val buf = encoder.getOutputBuffer(index)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    info.presentationTimeUs = time
                    mux.writeSampleData(track, buf, info)
                    wrote = true
                }
                encoder.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }
    }

    private fun encodeVideoOnly(
        source: File, videoTrack: Int, vFormat: MediaFormat,
        outW: Int, outH: Int, outFps: Int, bitrate: Int,
        startUs: Long, endUs: Long, rotation: Int, dest: File, check: () -> Unit,
    ): MediaFormat {
        val mime = vFormat.getString(MediaFormat.KEY_MIME) ?: throw MediaUnreadable("unknown video format")
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var surface: Surface? = null
        var muxer: MediaMuxer? = null
        var output: EncoderOutput? = null
        try {
            try {
                extractor.setDataSource(source.absolutePath)
            } catch (e: Exception) {
                throw MediaUnreadable("cannot open video: ${e.message ?: e.javaClass.simpleName}")
            }
            extractor.selectTrack(videoTrack)
            if (startUs > 0) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, outFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder = try {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            } catch (e: Exception) {
                throw MediaUnsupported("no H.264 encoder")
            }
            try {
                encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = encoder.createInputSurface()
                encoder.start()
            } catch (e: Exception) {
                throw MediaUnsupported("H.264 encoder cannot start at ${outW}x$outH: ${e.message ?: e.javaClass.simpleName}")
            }
            decoder = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw MediaUnsupported("no decoder for $mime")
            }
            try {
                decoder.configure(vFormat, surface, null, 0)
                decoder.start()
            } catch (e: Exception) {
                throw MediaUnsupported("video decoder cannot start for $mime")
            }

            val mux = try {
                MediaMuxer(dest.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                    if (rotation != 0) setOrientationHint(rotation)
                }
            } catch (e: Exception) {
                throw MediaUnreadable("cannot write video: ${e.message ?: e.javaClass.simpleName}")
            }
            muxer = mux
            val decInfo = MediaCodec.BufferInfo()
            val out = EncoderOutput(encoder, mux, startUs, endUs, check).also { output = it; it.start() }
            var inputDone = false
            var decoderDone = false
            while (!decoderDone) {
                check()
                out.failure?.let { throw it }
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        out.moved()
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        val time = extractor.sampleTime
                        if (size < 0 || time >= endUs) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, time, 0)
                            extractor.advance()
                        }
                    }
                }
                while (!decoderDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, if (inputDone) TIMEOUT_US else 0L)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    out.moved()
                    if (outIdx < 0) continue
                    val eos = decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val render = decInfo.size > 0 && decInfo.presentationTimeUs >= startUs && decInfo.presentationTimeUs < endUs
                    decoder.releaseOutputBuffer(outIdx, render) // waits while the encoder's queue is full
                    if (eos) decoderDone = true
                }
            }
            encoder.signalEndOfInputStream()
            out.join()
            out.failure?.let { throw it }
            val wroteAny = out.wrote
            val outFormat = out.format
            if (!wroteAny) throw MediaUnreadable("no video frames were written")
            try { mux.stop() } catch (e: Exception) { throw MediaUnreadable("cannot finish video: ${e.message ?: e.javaClass.simpleName}") }
            return outFormat ?: throw MediaUnreadable("no video format")
        } catch (caught: Exception) {
            // When the encoder's side failed, this side only notices that the encoder is gone.
            val e = output?.failure ?: caught
            if (e is CancelledException || e is MediaUnreadable || e is MediaUnsupported || e is MediaNoAudio) throw e
            // A codec that refuses its settings says so only when it is asked for a frame; before Android 6 with a plain one.
            if (e is IllegalStateException) {
                throw MediaUnsupported("video codec error: ${e.message ?: e.javaClass.simpleName}")
            }
            throw MediaUnreadable("video encode failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            output?.finish()
            try { decoder?.stop() } catch (_: Exception) { }
            try { decoder?.release() } catch (_: Exception) { }
            try { encoder?.stop() } catch (_: Exception) { }
            try { encoder?.release() } catch (_: Exception) { }
            try { surface?.release() } catch (_: Exception) { }
            try { muxer?.release() } catch (_: Exception) { }
            try { extractor.release() } catch (_: Exception) { }
        }
    }

    /** Put the encoded video and audio tracks of two files into one MP4 (or [container]), in time order. */
    internal fun mergeVideoAudio(
        videoFile: File, audioFile: File, dest: File, rotation: Int, videoFormat: MediaFormat, check: () -> Unit,
        container: Int = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
    ) {
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            vEx.setDataSource(videoFile.absolutePath)
            aEx.setDataSource(audioFile.absolutePath)
            var vTrack = -1
            var vFormat: MediaFormat? = null
            for (i in 0 until vEx.trackCount) {
                val f = vEx.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) {
                    vTrack = i
                    vFormat = f
                    break
                }
            }
            var aTrack = -1
            var aFormat: MediaFormat? = null
            for (i in 0 until aEx.trackCount) {
                val f = aEx.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    aTrack = i
                    aFormat = f
                    break
                }
            }
            if (vTrack < 0 || vFormat == null) throw MediaUnreadable("video track missing")
            vEx.selectTrack(vTrack)
            val mux = MediaMuxer(dest.absolutePath, container).apply {
                if (rotation != 0) setOrientationHint(rotation)
            }
            muxer = mux
            var outA = -1
            if (aTrack >= 0 && aFormat != null) {
                aEx.selectTrack(aTrack)
                outA = mux.addTrack(aFormat)
            }
            val outV = mux.addTrack(videoFormat)
            mux.start()
            val vBuf = ByteBuffer.allocateDirect(2 * 1024 * 1024)
            val aBuf = if (outA >= 0) ByteBuffer.allocateDirect(1024 * 1024) else null
            val vInfo = MediaCodec.BufferInfo()
            val aInfo = MediaCodec.BufferInfo()
            var vEos = false
            var aEos = outA < 0
            fun readV(): Boolean {
                if (vEos) return false
                vBuf.clear()
                val size = vEx.readSampleData(vBuf, 0)
                if (size < 0) {
                    vEos = true
                    return false
                }
                val flags = if (vEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                vInfo.set(0, size, vEx.sampleTime, flags)
                vEx.advance()
                return true
            }
            fun readA(): Boolean {
                val buf = aBuf ?: return false
                if (aEos) return false
                buf.clear()
                val size = aEx.readSampleData(buf, 0)
                if (size < 0) {
                    aEos = true
                    return false
                }
                aInfo.set(0, size, aEx.sampleTime, 0)
                aEx.advance()
                return true
            }
            var vPending = readV()
            var aPending = outA >= 0 && readA()
            while (vPending || aPending) {
                check()
                val takeV = vPending && (!aPending || vInfo.presentationTimeUs <= aInfo.presentationTimeUs)
                if (takeV) {
                    writeSample(mux, outV, vBuf, vInfo)
                    vPending = readV()
                } else if (aBuf != null) {
                    writeSample(mux, outA, aBuf, aInfo)
                    aPending = readA()
                } else {
                    aPending = false
                }
            }
            try { mux.stop() } catch (e: Exception) {
                throw MediaUnreadable("cannot finish MP4: ${e.message ?: e.javaClass.simpleName}")
            }
        } catch (e: Exception) {
            if (e is CancelledException || e is MediaUnreadable || e is MediaUnsupported || e is MediaNoAudio) throw e
            throw MediaUnreadable("cannot merge audio and video: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { muxer?.release() } catch (_: Exception) { }
            try { vEx.release() } catch (_: Exception) { }
            try { aEx.release() } catch (_: Exception) { }
        }
    }

    private fun writeSample(muxer: MediaMuxer, track: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (info.size <= 0) return
        buf.position(info.offset)
        buf.limit(info.offset + info.size)
        muxer.writeSampleData(track, buf, info)
    }

    // --- Track probing ---------------------------------------------------------

    private data class TrackInfo(val sampleRate: Int, val channels: Int, val durationUs: Long)

    private fun audioTrackInfo(source: File): TrackInfo {
        val ex = MediaExtractor()
        try {
            try {
                ex.setDataSource(source.absolutePath)
            } catch (e: Exception) {
                throw MediaUnreadable("cannot open audio: ${e.message ?: e.javaClass.simpleName}")
            }
            var audioTrack = -1
            var format: MediaFormat? = null
            var duration = 0L
            var videoDuration = 0L
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/") && audioTrack < 0) {
                    audioTrack = i
                    format = f
                } else if (mime.startsWith("video/")) {
                    videoDuration = max(videoDuration, f.optLong(MediaFormat.KEY_DURATION, 0L))
                }
            }
            if (audioTrack < 0 || format == null) throw MediaNoAudio()
            val af = format
            duration = af.optLong(MediaFormat.KEY_DURATION, 0L)
            if (duration <= 0) duration = videoDuration
            return TrackInfo(
                sampleRate = af.optInt(MediaFormat.KEY_SAMPLE_RATE, 44_100),
                channels = af.optInt(MediaFormat.KEY_CHANNEL_COUNT, 2),
                durationUs = duration,
            )
        } finally {
            try { ex.release() } catch (_: Exception) { }
        }
    }

    // --- WAV files -------------------------------------------------------------

    private class WavInfo(
        val formatTag: Int,
        val channels: Int,
        val sampleRate: Int,
        val bits: Int,
        val dataOffset: Long,
        val dataSize: Long,
    )

    private fun wavDurationUs(wav: WavInfo): Long {
        val frameBytes = (wav.bits / 8) * wav.channels
        if (frameBytes <= 0) return 0L
        return (wav.dataSize / frameBytes) * 1_000_000L / wav.sampleRate
    }

    private fun isWav(file: File): Boolean = try {
        file.inputStream().use { ins ->
            val head = ByteArray(12)
            if (ins.read(head) < 12) false
            else String(head, 0, 4, Charsets.US_ASCII) == "RIFF" && String(head, 8, 4, Charsets.US_ASCII) == "WAVE"
        }
    } catch (e: Exception) {
        false
    }

    private fun leShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun parseWav(file: File): WavInfo {
        try {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                if (len < 12) throw MediaUnreadable("not a WAV file")
                raf.seek(0)
                val head = ByteArray(12)
                raf.readFully(head)
                if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF" || String(head, 8, 4, Charsets.US_ASCII) != "WAVE") {
                    throw MediaUnreadable("not a WAV file")
                }
                var formatTag = 0
                var channels = 0
                var rate = 0
                var bits = 0
                var dataOff = -1L
                var dataSize = 0L
                var pos = 12L
                while (pos + 8 <= len && (formatTag == 0 || dataOff < 0)) {
                    raf.seek(pos)
                    val ch = ByteArray(8)
                    raf.readFully(ch)
                    val id = String(ch, 0, 4, Charsets.US_ASCII)
                    val size = leInt(ch, 4).toLong() and 0xFFFFFFFFL
                    val body = pos + 8
                    if (id == "fmt " && size >= 16 && body + 16 <= len) {
                        val b = ByteArray(min(size, 40L).toInt())
                        raf.readFully(b)
                        formatTag = leShort(b, 0)
                        channels = leShort(b, 2)
                        rate = leInt(b, 4)
                        bits = leShort(b, 14)
                        if (formatTag == 0xFFFE && b.size >= 26) formatTag = leShort(b, 24)
                    } else if (id == "data") {
                        dataOff = body
                        dataSize = if (size == 0L || size == 0xFFFFFFFFL || body + size > len) len - body else size
                    }
                    pos = body + size + (size and 1L)
                }
                if (formatTag == 0 || dataOff < 0 || channels <= 0 || rate <= 0) throw MediaUnreadable("bad WAV file")
                val ok = (formatTag == 1 && bits in intArrayOf(8, 16, 24, 32)) ||
                    (formatTag == 3 && bits in intArrayOf(32, 64))
                if (!ok) throw MediaUnsupported("unsupported WAV format")
                return WavInfo(formatTag, channels, rate, bits, dataOff, dataSize)
            }
        } catch (e: Exception) {
            if (e is MediaUnreadable || e is MediaUnsupported) throw e
            throw MediaUnreadable("bad WAV file: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Convert raw WAV sample bytes to PCM 16-bit shorts. */
    private fun wavToPcm16(bytes: ByteArray, length: Int, wav: WavInfo, out: ShortArray) {
        val channels = wav.channels
        val samples = length / (wav.bits / 8)
        var j = 0
        if (wav.formatTag == 3) {
            // IEEE float: 32 or 64 bit little endian.
            val bb = ByteBuffer.wrap(bytes, 0, length).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until samples) {
                val v = if (wav.bits == 32) bb.float.toDouble() else bb.double
                out[i] = (v * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
            }
            return
        }
        when (wav.bits) {
            8 -> for (i in 0 until samples) {
                val v = ((bytes[i].toInt() and 0xFF) - 128) shl 8
                out[i] = v.coerceIn(-32768, 32767).toShort()
            }
            16 -> for (i in 0 until samples) {
                out[i] = ((bytes[j].toInt() and 0xFF) or (bytes[j + 1].toInt() shl 8)).toShort()
                j += 2
            }
            24 -> for (i in 0 until samples) {
                val v = (bytes[j].toInt() and 0xFF) or ((bytes[j + 1].toInt() and 0xFF) shl 8) or (bytes[j + 2].toInt() shl 16)
                out[i] = (v shr 8).toShort()
                j += 3
            }
            32 -> for (i in 0 until samples) {
                val v = (bytes[j].toInt() and 0xFF) or ((bytes[j + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[j + 2].toInt() and 0xFF) shl 16) or (bytes[j + 3].toInt() shl 24)
                out[i] = (v shr 16).toShort()
                j += 4
            }
        }
        if (channels <= 0) return
    }

    // --- PCM pipeline: trim, channel mix, resample ---------------------------------

    /**
     * Takes decoded PCM 16-bit in [srcRate]/[srcChannels], drops samples outside
     * [startUs]..[endUs], converts to [dstChannels] and resamples to [dstRate], and hands
     * PCM 16-bit frames to [emit]. Times in [push] are relative to the source file.
     */
    private class PcmPipeline(
        val srcRate: Int,
        val srcChannels: Int,
        val dstRate: Int,
        val dstChannels: Int,
        private val startUs: Long,
        private val endUs: Long,
        private val emit: (ShortArray, Int) -> Unit,
    ) {
        private var done = false
        private val resample = srcRate != dstRate
        private val step = srcRate.toDouble() / dstRate
        private var pending = FloatArray(0)
        private var pendingFrames = 0
        private var pos = 0.0

        fun push(samples: ShortArray, frames: Int, ptsUs: Long) {
            if (done || frames <= 0) return
            val mixed = FloatArray(frames * dstChannels)
            var out = 0
            for (f in 0 until frames) {
                val t = ptsUs + f * 1_000_000L / srcRate
                if (t < startUs) continue
                if (t >= endUs) {
                    done = true
                    break
                }
                mixFrame(samples, f * srcChannels, mixed, out * dstChannels)
                out++
            }
            if (out == 0) return
            if (!resample) {
                emit(toShorts(mixed, out * dstChannels), out)
            } else {
                appendPending(mixed, out)
                emitResampled(false)
            }
        }

        fun flush() {
            if (resample) emitResampled(true)
        }

        private fun mixFrame(src: ShortArray, so: Int, dst: FloatArray, doff: Int) {
            when {
                dstChannels == srcChannels -> for (c in 0 until dstChannels) dst[doff + c] = src[so + c] / 32768f
                dstChannels == 1 -> {
                    var s = 0f
                    for (c in 0 until srcChannels) s += src[so + c] / 32768f
                    dst[doff] = s / srcChannels
                }
                dstChannels == 2 -> {
                    if (srcChannels == 1) {
                        val v = src[so] / 32768f
                        dst[doff] = v
                        dst[doff + 1] = v
                    } else {
                        var l = src[so].toFloat()
                        var r = src[so + 1].toFloat()
                        if (srcChannels > 2) {
                            val c = src[so + 2].toFloat()
                            l += 0.707f * c
                            r += 0.707f * c
                            if (srcChannels > 4) l += 0.707f * src[so + 4]
                            if (srcChannels > 5) r += 0.707f * src[so + 5]
                        }
                        dst[doff] = l / 32768f
                        dst[doff + 1] = r / 32768f
                    }
                }
                else -> for (c in 0 until dstChannels) {
                    dst[doff + c] = if (c < srcChannels) src[so + c] / 32768f else 0f
                }
            }
        }

        private fun appendPending(mixed: FloatArray, frames: Int) {
            val add = frames * dstChannels
            val have = pendingFrames * dstChannels
            if (have + add > pending.size) {
                var cap = max(pending.size, dstChannels * 1024)
                while (cap < have + add) cap *= 2
                pending = pending.copyOf(cap)
            }
            System.arraycopy(mixed, 0, pending, have, add)
            pendingFrames += frames
        }

        private fun emitResampled(final: Boolean) {
            val avail = pendingFrames
            if (avail <= 0) return
            val bound = max(0, ((avail - pos) / step).toInt() + 4)
            if (bound <= 0) return
            val out = ShortArray(bound * dstChannels)
            var produced = 0
            while (produced < bound) {
                val i = floor(pos).toInt()
                if (i >= avail) break
                if (i + 1 < avail) {
                    val f = (pos - i).toFloat()
                    for (c in 0 until dstChannels) {
                        val v = pending[i * dstChannels + c] * (1f - f) + pending[(i + 1) * dstChannels + c] * f
                        out[produced * dstChannels + c] = (v * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                    }
                    produced++
                    pos += step
                } else if (final) {
                    for (c in 0 until dstChannels) {
                        out[produced * dstChannels + c] = (pending[i * dstChannels + c] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                    }
                    produced++
                    pos += step
                } else {
                    break
                }
            }
            if (!final) {
                val drop = floor(pos).toInt().coerceIn(0, max(0, avail - 1))
                if (drop > 0) {
                    val remain = avail - drop
                    if (remain > 0) System.arraycopy(pending, drop * dstChannels, pending, 0, remain * dstChannels)
                    pendingFrames = remain
                    pos -= drop
                }
            } else {
                pendingFrames = 0
                pos = 0.0
            }
            if (produced > 0) emit(out, produced)
        }

        private fun toShorts(floats: FloatArray, count: Int): ShortArray {
            val out = ShortArray(count)
            for (i in 0 until count) {
                out[i] = (floats[i] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            }
            return out
        }
    }

    // --- Sinks -----------------------------------------------------------------

    /** Writes PCM 16-bit into a RIFF/WAVE file. */
    private class WavSink(dest: File, private val sampleRate: Int, private val channels: Int) {
        private val raf = RandomAccessFile(dest, "rw")
        private var dataBytes = 0L

        init {
            raf.setLength(0)
            raf.write(ByteArray(44))
        }

        fun write(samples: ShortArray, frames: Int) {
            val n = frames * channels
            if (n <= 0) return
            val bytes = ByteArray(n * 2)
            var j = 0
            for (i in 0 until n) {
                val v = samples[i].toInt()
                bytes[j++] = (v and 0xFF).toByte()
                bytes[j++] = ((v shr 8) and 0xFF).toByte()
            }
            raf.write(bytes)
            dataBytes += bytes.size
        }

        fun finish() {
            raf.seek(0)
            val dataLen = dataBytes.coerceAtMost(0x7FFFFFFFL).toInt()
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray(Charsets.US_ASCII))
            h.putInt(36 + dataLen)
            h.put("WAVE".toByteArray(Charsets.US_ASCII))
            h.put("fmt ".toByteArray(Charsets.US_ASCII))
            h.putInt(16)
            h.putShort(1)
            h.putShort(channels.toShort())
            h.putInt(sampleRate)
            h.putInt(sampleRate * channels * 2)
            h.putShort((channels * 2).toShort())
            h.putShort(16)
            h.put("data".toByteArray(Charsets.US_ASCII))
            h.putInt(dataLen)
            raf.write(h.array())
        }

        fun close() {
            try { raf.close() } catch (_: Exception) { }
        }
    }

    /**
     * Feeds PCM 16-bit to the AAC encoder and muxes the encoded frames into an M4A file.
     * Time zero is the first frame fed.
     */
    private class AacSink(
        dest: File,
        val sampleRate: Int,
        val channels: Int,
        bitrate: Int,
        private val check: () -> Unit,
        private val mime: String = MediaFormat.MIMETYPE_AUDIO_AAC,
        container: Int = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
    ) {
        private val codec: MediaCodec
        private val muxer: MediaMuxer
        private val frameBytes = channels * 2
        private var track = -1
        private var started = false
        private var inputDone = false
        private var outputDone = false
        private var finishRequested = false
        private var framesFed = 0L
        private var queue = ShortArray(16 * 1024)
        private var qStart = 0
        private var qEnd = 0
        private val info = MediaCodec.BufferInfo()
        private var lastProgress = SystemClock.uptimeMillis()

        init {
            var c: MediaCodec? = null
            var m: MediaMuxer? = null
            try {
                c = MediaCodec.createEncoderByType(mime)
                val format = MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
                    if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32 * 1024)
                }
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                c.start()
                m = MediaMuxer(dest.absolutePath, container)
                codec = c
                muxer = m
            } catch (e: Exception) {
                try { c?.release() } catch (_: Exception) { }
                try { m?.release() } catch (_: Exception) { }
                throw MediaUnsupported("${mime.substringAfter('/')} encoder cannot start: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        fun write(samples: ShortArray, frames: Int) {
            append(samples, frames)
            while (qEnd > qStart) {
                check()
                pumpOnce(TIMEOUT_US)
            }
        }

        fun finish() {
            finishRequested = true
            while (!outputDone) {
                check()
                pumpOnce(TIMEOUT_US)
            }
        }

        fun close() {
            try { codec.stop() } catch (_: Exception) { }
            if (started) {
                try { muxer.stop() } catch (_: Exception) { }
            }
            try { muxer.release() } catch (_: Exception) { }
            try { codec.release() } catch (_: Exception) { }
        }

        private fun append(samples: ShortArray, frames: Int) {
            val n = frames * channels
            if (n <= 0) return
            if (qStart > 0 && qEnd + n > queue.size) {
                System.arraycopy(queue, qStart, queue, 0, qEnd - qStart)
                qEnd -= qStart
                qStart = 0
            }
            if (qEnd + n > queue.size) {
                var cap = queue.size
                while (cap < qEnd + n) cap *= 2
                queue = queue.copyOf(cap)
            }
            System.arraycopy(samples, 0, queue, qEnd, n)
            qEnd += n
        }

        /** Feed one input buffer when there is data (or at finish), then drain ready outputs. */
        private fun pumpOnce(timeoutUs: Long): Boolean {
            if (inputDone && outputDone) return false
            var did = false
            if (!inputDone && (qEnd > qStart || finishRequested)) {
                val inIdx = codec.dequeueInputBuffer(timeoutUs)
                if (inIdx >= 0) {
                    did = true
                    val buf = codec.getInputBuffer(inIdx)!!
                    buf.clear()
                    var cap = buf.capacity()
                    cap -= cap % frameBytes
                    val avail = (qEnd - qStart) * 2
                    val take = min(cap, avail)
                    if (take > 0) {
                        val shorts = take / 2
                        buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(queue, qStart, shorts)
                        qStart += shorts
                        val frames = shorts / channels
                        val pts = framesFed * 1_000_000L / sampleRate
                        framesFed += frames
                        codec.queueInputBuffer(inIdx, 0, take, pts, 0)
                    } else {
                        val pts = framesFed * 1_000_000L / sampleRate
                        codec.queueInputBuffer(inIdx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    }
                }
            }
            val wait = if (did) 0L else timeoutUs
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, wait)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        did = true
                        if (!started) {
                            track = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            started = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    outIdx >= 0 -> {
                        did = true
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (info.size > 0 && !config && started) {
                            val buf = codec.getOutputBuffer(outIdx)!!
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buf, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (eos) {
                            outputDone = true
                            return true
                        }
                    }
                }
                if (!did) break
                // When this call started with a blocking wait, loop until TRY_AGAIN_LATER.
            }
            if (did) lastProgress = SystemClock.uptimeMillis()
            else if (SystemClock.uptimeMillis() - lastProgress > STALL_MS) throw MediaUnsupported("AAC encoder stalled")
            return did
        }
    }
}

// MediaFormat lookups that do not throw when a key is missing or has another type.
private fun MediaFormat.optInt(key: String, def: Int): Int =
    if (containsKey(key)) try { getInteger(key) } catch (e: Exception) { def } else def

private fun MediaFormat.optLong(key: String, def: Long): Long =
    if (containsKey(key)) try { getLong(key) } catch (e: Exception) { def } else def

private fun MediaFormat.optFloat(key: String, def: Float): Float =
    if (containsKey(key)) try {
        getFloat(key)
    } catch (e: Exception) {
        try { getInteger(key).toFloat() } catch (e: Exception) { def }
    } else def
