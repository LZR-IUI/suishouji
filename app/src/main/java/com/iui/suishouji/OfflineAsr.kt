package com.iui.suishouji

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * 本地离线识别：把已经录好的音频文件（webm/opus、m4a 都行）解成 16k 单声道 PCM，
 * 再丢给 Vosk 的中文小模型出文字。全程不碰麦克风、不往外放声音，也不联网。
 */
object OfflineAsr {

    private const val TARGET_RATE = 16000
    private var model: Model? = null

    @Synchronized
    private fun model(ctx: Context): Model? {
        model?.let { return it }
        return try {
            /* 先把 assets/model 整棵拷到私有目录，Vosk 只认文件路径 */
            val dir = unpack(ctx)
            if (dir == null) return null
            val m = Model(dir.absolutePath)
            model = m
            m
        } catch (e: Throwable) {
            null
        }
    }

    /** assets/model -> files/vosk_model，拷过一次就不再拷 */
    private fun unpack(ctx: Context): File? {
        val dir = File(ctx.filesDir, "vosk_model")
        if (File(dir, "am/final.mdl").exists()) return dir
        try {
            val am = ctx.assets
            val stack = ArrayDeque<String>()
            stack.add("model")
            while (stack.isNotEmpty()) {
                val path = stack.removeLast()
                val children = am.list(path) ?: continue
                if (children.isEmpty()) {
                    val target = File(dir, path.removePrefix("model"))
                    target.parentFile?.mkdirs()
                    am.open(path).use { input -> target.outputStream().use { out -> input.copyTo(out) } }
                } else {
                    for (c in children) stack.add("$path/$c")
                }
            }
            return if (File(dir, "am/final.mdl").exists()) dir else null
        } catch (e: Throwable) {
            return null
        }
    }

    /** 返回识别出来的文字；认不出来返回空串；引擎或解码出问题返回 null */
    fun transcribe(ctx: Context, dataUrl: String): String? {
        val bytes = bytesOf(dataUrl) ?: return null
        val pcm = decodeToPcm(ctx, bytes) ?: return null
        if (pcm.first.isEmpty()) return null
        val mono16k = resample(pcm.first, pcm.second, TARGET_RATE)
        if (mono16k.isEmpty()) return null
        val m = model(ctx) ?: return null
        return try {
            val rec = Recognizer(m, TARGET_RATE.toFloat())
            try {
                rec.setWords(false)
                var i = 0
                val step = 32000
                while (i < mono16k.size) {
                    val n = minOf(step, mono16k.size - i)
                    rec.acceptWaveForm(mono16k.copyOfRange(i, i + n), n)
                    i += n
                }
                val json = rec.finalResult ?: return ""
                try {
                    JSONObject(json).optString("text", "").trim()
                } catch (e: Exception) {
                    ""
                }
            } finally {
                try { rec.close() } catch (e: Exception) {
                }
            }
        } catch (e: Throwable) {
            null
        }
    }

    private fun bytesOf(dataUrl: String): ByteArray? {
        return try {
            val s = if (dataUrl.startsWith("data:")) {
                val c = dataUrl.indexOf(',')
                if (c < 0) return null
                dataUrl.substring(c + 1)
            } else dataUrl
            android.util.Base64.decode(s, android.util.Base64.DEFAULT)
        } catch (e: Throwable) {
            null
        }
    }

    /** 音频文件 -> (单声道短整型 PCM, 采样率) */
    private fun decodeToPcm(ctx: Context, bytes: ByteArray): Pair<ShortArray, Int>? {
        val tmp = File(ctx.cacheDir, "asr_${System.currentTimeMillis()}.bin")
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        return try {
            tmp.writeBytes(bytes)
            val ex = MediaExtractor()
            extractor = ex
            ex.setDataSource(tmp.absolutePath)
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i; fmt = f; break
                }
            }
            if (track < 0 || fmt == null) return null
            ex.selectTrack(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return null
            var rate = try { fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) } catch (e: Exception) { 48000 }
            var ch = try { fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) } catch (e: Exception) { 1 }
            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(fmt, null, null, 0)
            dec.start()
            val info = MediaCodec.BufferInfo()
            var all = ShortArray(1 shl 16)
            var len = 0
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val idx = dec.dequeueInputBuffer(10000)
                    if (idx >= 0) {
                        val buf = dec.getInputBuffer(idx)
                        if (buf == null) {
                            dec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val size = ex.readSampleData(buf, 0)
                            if (size < 0) {
                                dec.queueInputBuffer(
                                    idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(idx, 0, size, ex.sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                }
                val outIdx = dec.dequeueOutputBuffer(info, 10000)
                if (outIdx >= 0) {
                    val buf = dec.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val sb = buf.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val n = sb.remaining()
                        if (len + n > all.size) all = all.copyOf(maxOf(all.size * 2, len + n))
                        sb.get(all, len, n)
                        len += n
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = dec.outputFormat
                    rate = try { of.getInteger(MediaFormat.KEY_SAMPLE_RATE) } catch (e: Exception) { rate }
                    ch = try { of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) } catch (e: Exception) { ch }
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                    outputDone = true
                }
            }
            if (len <= 0) return null
            var mono = all.copyOf(len)
            if (ch > 1) {
                val frames = len / ch
                val m2 = ShortArray(frames)
                for (i in 0 until frames) {
                    var sum = 0
                    for (c in 0 until ch) sum += mono[i * ch + c].toInt()
                    m2[i] = (sum / ch).toShort()
                }
                mono = m2
            }
            Pair(mono, rate)
        } catch (e: Throwable) {
            null
        } finally {
            try { codec?.stop() } catch (e: Exception) {
            }
            try { codec?.release() } catch (e: Exception) {
            }
            try { extractor?.release() } catch (e: Exception) {
            }
            try { tmp.delete() } catch (e: Exception) {
            }
        }
    }

    /** 线性插值重采样，够用就行 */
    private fun resample(src: ShortArray, from: Int, to: Int): ShortArray {
        if (from <= 0 || src.isEmpty()) return ShortArray(0)
        if (from == to) return src
        val outLen = (src.size.toLong() * to / from).toInt()
        if (outLen <= 0) return ShortArray(0)
        val out = ShortArray(outLen)
        val ratio = from.toDouble() / to
        for (i in 0 until outLen) {
            val pos = i * ratio
            val i0 = pos.toInt()
            val i1 = minOf(i0 + 1, src.size - 1)
            val frac = pos - i0
            val v = src[i0] * (1 - frac) + src[i1] * frac
            out[i] = v.roundToInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }
}
