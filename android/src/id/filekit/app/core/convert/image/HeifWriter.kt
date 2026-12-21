package id.filekit.app.core.convert.image

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.io.IOException

/**
 * Writes HEIC (Android 9+) and AVIF (Android 14+) with the phone's own HEVC or AV1 encoder
 * and MediaMuxer. The picture is cut into 512 px tiles, each a key frame, stored as a grid:
 * phone encoders have a size limit that photos exceed. No transparency (white, like JPEG).
 */
object HeifWriter {

    private const val TILE = 512
    /** Some encoders stop answering instead of failing. */
    private const val STALL_MS = 20_000L

    private class Kind(val minApi: Int, val codecMime: String, val trackMime: String)

    private val KINDS = mapOf(
        "heic" to Kind(Build.VERSION_CODES.P, MediaFormat.MIMETYPE_VIDEO_HEVC, "image/vnd.android.heic"),
        "avif" to Kind(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, MediaFormat.MIMETYPE_VIDEO_AV1, "image/avif"),
    )

    /** True when [formatId] is one of ours and this phone has an encoder for it. */
    fun canWrite(formatId: String): Boolean {
        val kind = KINDS[formatId] ?: return false
        return Build.VERSION.SDK_INT >= kind.minApi && runCatching { encoders(kind).isNotEmpty() }.getOrDefault(false)
    }

    fun isHeif(formatId: String) = formatId in KINDS

    /** Encoders that take [TILE] sized flexible YUV frames; the hardware one comes first. */
    private fun encoders(kind: Kind): List<MediaCodecInfo> = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
        info.isEncoder && info.supportedTypes.any { it.equals(kind.codecMime, true) } &&
            info.getCapabilitiesForType(kind.codecMime).let { caps ->
                caps.videoCapabilities.isSizeSupported(TILE, TILE) &&
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible in caps.colorFormats
            }
    }

    fun write(bitmap: Bitmap, formatId: String, quality: Int, output: File, checkCancelled: () -> Unit = {}) {
        val kind = KINDS[formatId] ?: throw IOException("no encoder for $formatId")
        val flat = ImageCodec.flatten(bitmap)
        var last: Exception? = null
        for (encoder in encoders(kind)) {
            try {
                return encode(flat, kind, encoder, quality.coerceIn(1, 100), output, checkCancelled)
            } catch (e: IllegalStateException) { // includes MediaCodec.CodecException
                last = e
            } catch (e: IllegalArgumentException) {
                last = e
            } catch (e: IOException) {
                last = e
            }
        }
        throw IOException("this phone could not encode the picture", last)
    }

    private fun encode(bitmap: Bitmap, kind: Kind, info: MediaCodecInfo, quality: Int, output: File, checkCancelled: () -> Unit) {
        // The standard wants even sides for a 4:2:0 grid (Chrome refuses others): an odd side
        // grows by one pixel, a copy of the last one.
        val width = bitmap.width + bitmap.width % 2
        val height = bitmap.height + bitmap.height % 2
        val cols = (width + TILE - 1) / TILE
        val rows = (height + TILE - 1) / TILE
        val tiles = cols * rows
        val format = MediaFormat.createVideoFormat(kind.codecMime, TILE, TILE).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0) // every tile stands alone
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            // BT.709 has the colours of sRGB; browsers would shift BT.601 ones.
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            val caps = info.getCapabilitiesForType(kind.codecMime)
            val enc = caps.encoderCapabilities
            if (enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ) && Build.VERSION.SDK_INT >= 28) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)
                val r = enc.qualityRange
                setInteger(MediaFormat.KEY_QUALITY, r.lower + (r.upper - r.lower) * quality / 100)
            } else {
                // About 3 bits per pixel at 100, 1.5 at 70, 0.75 at 50.
                val bitsPerPixel = 3.0 * quality * quality / 10_000
                setInteger(MediaFormat.KEY_BIT_RATE, caps.videoCapabilities.bitrateRange.clamp((TILE * TILE * 30 * bitsPerPixel).toInt()))
            }
        }
        val codec = MediaCodec.createByCodecName(info.name)
        var muxer: MediaMuxer? = null
        var muxing = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_HEIF)
            val pixels = IntArray(TILE * TILE)
            val buffer = MediaCodec.BufferInfo()
            var track = -1
            var sent = 0
            var written = 0
            var progress = System.currentTimeMillis()
            while (written < tiles) {
                checkCancelled()
                if (sent <= tiles) {
                    val i = codec.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val time = sent * 1_000_000L / 30
                        if (sent < tiles) {
                            readTile(bitmap, sent % cols * TILE, sent / cols * TILE, pixels)
                            fill(codec.getInputImage(i) ?: throw IOException("encoder without input image"), pixels)
                            codec.queueInputBuffer(i, 0, TILE * TILE * 3 / 2, time, 0)
                        } else codec.queueInputBuffer(i, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sent++
                        progress = System.currentTimeMillis()
                    }
                }
                val o = codec.dequeueOutputBuffer(buffer, 5_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && track < 0) {
                    val out = codec.outputFormat
                    out.setString(MediaFormat.KEY_MIME, kind.trackMime)
                    out.setInteger(MediaFormat.KEY_WIDTH, width)
                    out.setInteger(MediaFormat.KEY_HEIGHT, height)
                    out.setInteger(MediaFormat.KEY_TILE_WIDTH, TILE)
                    out.setInteger(MediaFormat.KEY_TILE_HEIGHT, TILE)
                    out.setInteger(MediaFormat.KEY_GRID_ROWS, rows)
                    out.setInteger(MediaFormat.KEY_GRID_COLUMNS, cols)
                    track = muxer.addTrack(out)
                    muxer.start()
                    muxing = true
                } else if (o >= 0) {
                    val config = buffer.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && buffer.size > 0) {
                        if (track < 0) throw IOException("encoder gave no format")
                        val data = codec.getOutputBuffer(o) ?: throw IOException("encoder gave no data")
                        data.position(buffer.offset).limit(buffer.offset + buffer.size)
                        muxer.writeSampleData(track, data, buffer)
                        written++
                        progress = System.currentTimeMillis()
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (buffer.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 && written < tiles) throw IOException("encoder dropped a tile")
                }
                if (System.currentTimeMillis() - progress > STALL_MS) throw IOException("encoder stopped answering")
            }
            muxing = false
            muxer.stop() // writes the index; a failure here means a broken file
        } finally {
            if (muxing) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { codec.stop() }
            codec.release()
        }
    }

    /** One tile; past the right and bottom edge the last pixel repeats, so no dark line bleeds in. */
    private fun readTile(bitmap: Bitmap, x: Int, y: Int, out: IntArray) {
        val w = minOf(TILE, bitmap.width - x)
        val h = minOf(TILE, bitmap.height - y)
        bitmap.getPixels(out, 0, TILE, x, y, w, h)
        for (r in 0 until h) if (w < TILE) out.fill(out[r * TILE + w - 1], r * TILE + w, (r + 1) * TILE)
        for (r in h until TILE) out.copyInto(out, r * TILE, (h - 1) * TILE, h * TILE)
    }

    /** RGB to full-range BT.709 YUV 4:2:0, chroma averaged over 2 × 2 pixels. */
    private fun fill(image: Image, px: IntArray) {
        val (yp, up, vp) = image.planes
        val line = ByteArray(TILE)
        for (r in 0 until TILE) {
            for (c in 0 until TILE) {
                val p = px[r * TILE + c]
                line[c] = ((13933 * (p shr 16 and 255) + 46871 * (p shr 8 and 255) + 4732 * (p and 255) + 32768) shr 16).toByte()
            }
            if (yp.pixelStride == 1) {
                yp.buffer.position(r * yp.rowStride)
                yp.buffer.put(line)
            } else for (c in 0 until TILE) yp.buffer.put(r * yp.rowStride + c * yp.pixelStride, line[c])
        }
        for (r in 0 until TILE / 2) for (c in 0 until TILE / 2) {
            val i = r * 2 * TILE + c * 2
            val a = px[i]; val b = px[i + 1]; val d = px[i + TILE]; val e = px[i + TILE + 1]
            val red = (a shr 16 and 255) + (b shr 16 and 255) + (d shr 16 and 255) + (e shr 16 and 255)
            val green = (a shr 8 and 255) + (b shr 8 and 255) + (d shr 8 and 255) + (e shr 8 and 255)
            val blue = (a and 255) + (b and 255) + (d and 255) + (e and 255)
            val u = (-7509 * red - 25259 * green + 32768 * blue + (128 shl 18) + (1 shl 17)) shr 18
            val v = (32768 * red - 29763 * green - 3005 * blue + (128 shl 18) + (1 shl 17)) shr 18
            up.buffer.put(r * up.rowStride + c * up.pixelStride, u.coerceIn(0, 255).toByte())
            vp.buffer.put(r * vp.rowStride + c * vp.pixelStride, v.coerceIn(0, 255).toByte())
        }
    }
}
