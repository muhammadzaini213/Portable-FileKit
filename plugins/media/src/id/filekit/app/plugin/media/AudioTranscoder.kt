package id.filekit.app.plugin.media

import android.content.ContentResolver
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Audio of any file Android can decode → Opus (in OGG, Android 10+) or FLAC, with Android's
 * own codecs. PCM is downmixed to at most two channels; Opus also needs 48 kHz (or one of
 * its lower rates), so other rates are resampled.
 */
class AudioTranscoder(
    private val resolver: ContentResolver,
    private val input: Uri,
    private val output: Uri,
    private val target: String,
    private val isCancelled: () -> Boolean,
    private val onProgress: (Float) -> Unit,
) {

    fun run() {
        if (target == "opus" && Build.VERSION.SDK_INT < 29) throw Unsupported("Opus needs Android 10 or newer")
        val inFd = resolver.openFileDescriptor(input, "r") ?: throw Unreadable("cannot open input")
        val outFd = resolver.openFileDescriptor(output, "rw") ?: throw Unreadable("cannot open output")
        inFd.use { inPfd ->
            outFd.use { outPfd ->
                val extractor = MediaExtractor()
                try {
                    try {
                        extractor.setDataSource(inPfd.fileDescriptor)
                    } catch (e: Exception) {
                        throw Unreadable(e.message ?: "unreadable")
                    }
                    val track = (0 until extractor.trackCount).firstOrNull {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    } ?: throw Unsupported("no audio track")
                    extractor.selectTrack(track)
                    transcode(extractor, extractor.getTrackFormat(track), outPfd)
                } finally {
                    extractor.release()
                }
            }
        }
    }

    private fun transcode(extractor: MediaExtractor, trackFormat: MediaFormat, outPfd: ParcelFileDescriptor) {
        val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) trackFormat.getLong(MediaFormat.KEY_DURATION) else 0L
        val decoder = try {
            MediaCodec.createDecoderByType(trackFormat.getString(MediaFormat.KEY_MIME)!!)
        } catch (e: Exception) {
            throw Unsupported("no decoder for ${trackFormat.getString(MediaFormat.KEY_MIME)}")
        }
        decoder.configure(trackFormat, null, null, 0)
        decoder.start()

        var encoder: MediaCodec? = null
        var sink: Sink? = null
        var resampler: Resampler? = null
        var inChannels = 0
        var outChannels = 0
        var outRate = 0
        var floatPcm = false
        val pending = ShortQueue()
        var framesQueued = 0L
        var extractorDone = false
        var decoderDone = false
        var encoderInputDone = false
        var encoderDone = false
        val info = MediaCodec.BufferInfo()

        fun setUp(pcm: MediaFormat) {
            inChannels = pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val inRate = pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            floatPcm = pcm.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                pcm.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            outChannels = inChannels.coerceIn(1, 2)
            outRate = if (target == "opus" && inRate !in OPUS_RATES) 48000 else inRate
            if (outRate != inRate) resampler = Resampler(inRate, outRate, outChannels)
            val mime = if (target == "opus") MediaFormat.MIMETYPE_AUDIO_OPUS else MediaFormat.MIMETYPE_AUDIO_FLAC
            val format = MediaFormat.createAudioFormat(mime, outRate, outChannels).apply {
                if (target == "opus") setInteger(MediaFormat.KEY_BIT_RATE, if (outChannels == 2) 128_000 else 96_000)
                else setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, 5)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            encoder = try {
                MediaCodec.createEncoderByType(mime).apply { configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start() }
            } catch (e: Exception) {
                throw Unsupported("this device has no ${target.uppercase()} encoder")
            }
            sink = if (target == "opus") OggSink(outPfd) else FlacSink(outPfd)
        }

        try {
            while (!encoderDone) {
                if (isCancelled()) throw Cancelled()

                // 1. Compressed samples → decoder.
                if (!extractorDone) {
                    val idx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (idx >= 0) {
                        val n = extractor.readSampleData(decoder.getInputBuffer(idx)!!, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            extractorDone = true
                        } else {
                            decoder.queueInputBuffer(idx, 0, n, extractor.sampleTime, 0)
                            if (durationUs > 0) onProgress((extractor.sampleTime.toFloat() / durationUs).coerceIn(0f, 0.99f))
                            extractor.advance()
                        }
                    }
                }

                // 2. Decoder → PCM queue (downmixed, resampled).
                if (!decoderDone && pending.size < MAX_PENDING) {
                    val idx = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> if (encoder == null) setUp(decoder.outputFormat)
                        idx >= 0 -> {
                            if (encoder == null) setUp(decoder.outputFormat)
                            val buf = decoder.getOutputBuffer(idx)!!
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            var pcm = toShorts(buf.order(ByteOrder.nativeOrder()), floatPcm)
                            pcm = downmix(pcm, inChannels, outChannels)
                            pcm = resampler?.process(pcm) ?: pcm
                            pending.add(pcm)
                            decoder.releaseOutputBuffer(idx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                resampler?.flush()?.let(pending::add)
                                decoderDone = true
                            }
                        }
                    }
                }

                val enc = encoder ?: continue

                // 3. PCM queue → encoder.
                if (!encoderInputDone) {
                    val idx = enc.dequeueInputBuffer(if (decoderDone || pending.size >= MAX_PENDING) TIMEOUT_US else 0)
                    if (idx >= 0) {
                        val buf = enc.getInputBuffer(idx)!!.order(ByteOrder.nativeOrder())
                        val frames = minOf(pending.size / outChannels, buf.capacity() / (2 * outChannels))
                        if (frames == 0 && decoderDone) {
                            enc.queueInputBuffer(idx, 0, 0, ptsUs(framesQueued, outRate), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            encoderInputDone = true
                        } else if (frames > 0) {
                            buf.clear()
                            pending.take(frames * outChannels, buf)
                            enc.queueInputBuffer(idx, 0, frames * outChannels * 2, ptsUs(framesQueued, outRate), 0)
                            framesQueued += frames
                        } else {
                            enc.queueInputBuffer(idx, 0, 0, ptsUs(framesQueued, outRate), 0)
                        }
                    }
                }

                // 4. Encoder → file.
                while (true) {
                    val idx = enc.dequeueOutputBuffer(info, 0)
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { sink!!.format(enc.outputFormat); continue }
                    if (idx < 0) break
                    val buf = enc.getOutputBuffer(idx)!!
                    buf.position(info.offset); buf.limit(info.offset + info.size)
                    sink!!.write(buf, info)
                    enc.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { encoderDone = true; break }
                }
            }
            sink?.finish(framesQueued)
            onProgress(1f)
        } finally {
            runCatching { decoder.stop() }; decoder.release()
            encoder?.let { runCatching { it.stop() }; it.release() }
            sink?.close()
        }
    }

    private fun ptsUs(frames: Long, rate: Int) = frames * 1_000_000L / rate

    private fun toShorts(buf: ByteBuffer, float: Boolean): ShortArray = if (float) {
        val f = buf.asFloatBuffer()
        ShortArray(f.remaining()) { (f.get().coerceIn(-1f, 1f) * 32767f).toInt().toShort() }
    } else {
        val s = buf.asShortBuffer()
        ShortArray(s.remaining()).also { s.get(it) }
    }

    /** Keeps mono/stereo; folds more channels into stereo (left = even, right = odd channels). */
    private fun downmix(pcm: ShortArray, inCh: Int, outCh: Int): ShortArray {
        if (inCh == outCh) return pcm
        val frames = pcm.size / inCh
        val out = ShortArray(frames * outCh)
        for (f in 0 until frames) {
            if (outCh == 1) {
                var sum = 0
                for (c in 0 until inCh) sum += pcm[f * inCh + c]
                out[f] = (sum / inCh).toShort()
            } else {
                var l = 0; var r = 0; var nl = 0; var nr = 0
                for (c in 0 until inCh) { val v = pcm[f * inCh + c].toInt(); if (c % 2 == 0) { l += v; nl++ } else { r += v; nr++ } }
                out[f * 2] = (l / maxOf(1, nl)).toShort()
                out[f * 2 + 1] = (r / maxOf(1, nr)).toShort()
            }
        }
        return out
    }

    private interface Sink : AutoCloseable {
        fun format(format: MediaFormat)
        fun write(buf: ByteBuffer, info: MediaCodec.BufferInfo)
        /** [frames]: PCM frames per channel that went into the encoder. */
        fun finish(frames: Long)
    }

    /** Opus packets in an OGG container (MediaMuxer, Android 10+). */
    private class OggSink(pfd: ParcelFileDescriptor) : Sink {
        private val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
        private var track = -1
        private var started = false
        override fun format(format: MediaFormat) {
            track = muxer.addTrack(format); muxer.start(); started = true
        }
        override fun write(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 || info.size == 0 || !started) return
            muxer.writeSampleData(track, buf, info)
        }
        override fun finish(frames: Long) { if (started) { muxer.stop(); started = false } }
        override fun close() { runCatching { finish(0) }; muxer.release() }
    }

    /**
     * Native FLAC: "fLaC" + metadata, then frames. The encoder sends the header as codec config
     * (possibly again at the end with the final sample count); a header of the same size that
     * arrives later replaces the first one.
     */
    private class FlacSink(pfd: ParcelFileDescriptor) : Sink {
        private val out = FileOutputStream(pfd.fileDescriptor)
        private val channel = out.channel.apply { truncate(0); position(0) }
        private var headerSize = -1
        private var header = ByteArray(0)
        override fun format(format: MediaFormat) {
            // Some encoders put the header only in csd-0.
            val csd = format.getByteBuffer("csd-0") ?: return
            if (headerSize < 0) writeHeader(csd.duplicate())
        }
        override fun write(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (info.size == 0) return
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                if (headerSize < 0) writeHeader(buf)
                else if (buf.remaining() == headerSize) {
                    val fixed = fixLast(buf)
                    header = ByteArray(headerSize).also { fixed.duplicate().get(it) }
                    channel.write(fixed, 0)
                }
                return
            }
            if (headerSize < 0) writeHeader(ByteBuffer.wrap(MINIMAL_MARKER))
            while (buf.hasRemaining()) channel.write(buf)
        }
        private fun writeHeader(buf: ByteBuffer) {
            val fixed = fixLast(buf)
            headerSize = fixed.remaining()
            header = ByteArray(headerSize).also { fixed.duplicate().get(it) }
            channel.position(0)
            while (fixed.hasRemaining()) channel.write(fixed)
        }
        /** Makes sure the last metadata block carries the "last" flag, as players require. */
        private fun fixLast(buf: ByteBuffer): ByteBuffer {
            val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
            if (bytes.size >= 8 && String(bytes, 0, 4, Charsets.US_ASCII) == "fLaC") {
                var pos = 4
                while (pos + 4 <= bytes.size) {
                    val len = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
                    val next = pos + 4 + len
                    if (next >= bytes.size) { bytes[pos] = (bytes[pos].toInt() or 0x80).toByte(); break }
                    bytes[pos] = (bytes[pos].toInt() and 0x7F).toByte()
                    pos = next
                }
            }
            return ByteBuffer.wrap(bytes)
        }
        /** Fills STREAMINFO's 36-bit total-samples field so players know the duration. */
        override fun finish(frames: Long) {
            if (headerSize >= 8 + 34) {
                val at = 8 + 13 // "fLaC" + block header, then byte 13 of STREAMINFO
                val first = (header[at].toInt() and 0xF0) or ((frames ushr 32).toInt() and 0x0F)
                val bytes = byteArrayOf(first.toByte(), (frames ushr 24).toByte(), (frames ushr 16).toByte(), (frames ushr 8).toByte(), frames.toByte())
                channel.write(ByteBuffer.wrap(bytes), at.toLong())
            }
            out.flush()
        }
        // The ParcelFileDescriptor owns the descriptor and closes it.
        override fun close() { runCatching { out.flush() } }

        companion object { private val MINIMAL_MARKER = "fLaC".toByteArray() }
    }

    /** Growable interleaved PCM queue. */
    private class ShortQueue {
        private var data = ShortArray(1 shl 16)
        private var start = 0
        private var end = 0
        val size get() = end - start
        fun add(pcm: ShortArray) {
            if (end + pcm.size > data.size) {
                val n = size
                val bigger = if (n + pcm.size > data.size) ShortArray(maxOf(data.size * 2, n + pcm.size)) else data
                System.arraycopy(data, start, bigger, 0, n)
                data = bigger; start = 0; end = n
            }
            System.arraycopy(pcm, 0, data, end, pcm.size)
            end += pcm.size
        }
        fun take(count: Int, into: ByteBuffer) {
            for (i in 0 until count) into.putShort(data[start + i])
            start += count
        }
    }

    /** Streaming linear-interpolation resampler for interleaved 16-bit PCM. */
    private class Resampler(inRate: Int, outRate: Int, private val ch: Int) {
        private val step = inRate.toDouble() / outRate
        private var pos = 0.0
        private var prev = ShortArray(ch)
        private var hasPrev = false
        fun process(pcm: ShortArray): ShortArray {
            val frames = pcm.size / ch
            if (frames == 0) return pcm
            // Frame -1 is the last frame of the previous chunk.
            fun sample(f: Int, c: Int): Int = if (f < 0) prev[c].toInt() else pcm[f * ch + c].toInt()
            if (!hasPrev) { pos = 0.0; hasPrev = true; prev = ShortArray(ch) { pcm[it] } }
            val out = ShortArray(((frames + 2) / step + 2).toInt() * ch)
            var n = 0
            while (pos < frames - 1) {
                val i = kotlin.math.floor(pos).toInt()
                val t = pos - i
                for (c in 0 until ch) {
                    val a = sample(i, c); val b = sample(i + 1, c)
                    out[n++] = (a + (b - a) * t).toInt().toShort()
                }
                pos += step
            }
            pos -= frames
            for (c in 0 until ch) prev[c] = pcm[(frames - 1) * ch + c]
            return out.copyOf(n)
        }
        fun flush(): ShortArray = ShortArray(0)
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
        private const val MAX_PENDING = 48_000 * 2 * 4
        private val OPUS_RATES = setOf(8000, 12000, 16000, 24000, 48000)
    }
}
