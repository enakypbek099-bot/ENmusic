package com.enmusic.app.player

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Сетка ударов трека (порт mxGrid из HTML).
 * bpm/per: темп и длина удара в секундах; intro/outro: ритмическое начало и конец;
 * gIn/gOut: позиции ударов у начала и у конца; dIn/dOut + cIn/cOut: сильная доля такта и уверенность (меньше 1.15 = неизвестно);
 * beat0: сдвиг сетки; chroma: гармонический отпечаток для проверки тональности.
 */
class BeatGrid(
    val bpm: Double,
    val per: Double,
    val intro: Double,
    val outro: Double,
    val audStart: Double,
    val gIn: Double,
    val gOut: Double,
    val dIn: Int,
    val cIn: Double,
    val dOut: Int,
    val cOut: Double,
    val beat0: Double,
    val chroma: DoubleArray,
    val dur: Double
)

/** Фоновый анализ треков: одна очередь, результат кэшируется по id трека. */
object BeatAnalyzer {
    private const val SR = 22050
    private const val LIMIT = SR * 60 * 12

    private val grids = ConcurrentHashMap<String, BeatGrid>()
    private val busy = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "beat-grid").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
        }
    }

    fun get(id: String): BeatGrid? = grids[id]

    fun request(ctx: Context, id: String, uri: String) {
        if (grids.containsKey(id) || failed.contains(id) || !busy.add(id)) return
        val app = ctx.applicationContext
        pool.execute {
            try {
                val pcm = decode(app, uri)
                if (pcm == null) failed.add(id) else grids[id] = grid(pcm, SR)
            } catch (t: Throwable) {
                failed.add(id)
            } finally {
                busy.remove(id)
            }
        }
    }

    private class Sink(val ratio: Double) {
        var buf = FloatArray(SR * 60)
        var n = 0
        var over = false
        private var frame = 0L
        private var cur = 0
        private var acc = 0.0
        private var cnt = 0
        private var last = 0f

        private fun put(v: Float) {
            if (n >= buf.size) {
                if (buf.size >= LIMIT) {
                    over = true
                    return
                }
                buf = buf.copyOf(min(buf.size * 2, LIMIT))
            }
            buf[n++] = v
        }

        fun add(s: Float) {
            val b = (frame * ratio).toInt()
            if (b != cur) {
                val v = if (cnt > 0) (acc / cnt).toFloat() else last
                last = v
                while (cur < b && !over) {
                    put(v)
                    cur++
                }
                acc = 0.0
                cnt = 0
            }
            acc += s
            cnt++
            frame++
        }

        fun done(): FloatArray? {
            if (cnt > 0) put((acc / cnt).toFloat())
            return if (over || n < SR * 5) null else buf.copyOf(n)
        }
    }

    /** Декодирует трек в моно (левый канал) 22050 Гц, как OfflineAudioContext в HTML. */
    private fun decode(ctx: Context, uri: String): FloatArray? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(ctx, Uri.parse(uri), null)
            var track = -1
            var found: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    track = i
                    found = f
                    break
                }
            }
            val fmt = found ?: return null
            if (track < 0) return null
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return null
            ex.selectTrack(track)
            val dc = MediaCodec.createDecoderByType(mime)
            codec = dc
            dc.configure(fmt, null, null, 0)
            dc.start()

            var srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var chn = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var enc = AudioFormat.ENCODING_PCM_16BIT
            var sink: Sink? = null
            val info = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            var idle = 0

            while (!outDone) {
                if (!inDone) {
                    val ii = dc.dequeueInputBuffer(5000)
                    if (ii >= 0) {
                        val ib = dc.getInputBuffer(ii)
                        val n = if (ib != null) ex.readSampleData(ib, 0) else -1
                        if (n < 0) {
                            dc.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            dc.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = dc.dequeueOutputBuffer(info, 5000)
                if (oi >= 0) {
                    idle = 0
                    val ob = dc.getOutputBuffer(oi)
                    if (ob != null && info.size > 0) {
                        val sk = sink ?: Sink(SR.toDouble() / srcRate).also { sink = it }
                        ob.order(ByteOrder.nativeOrder())
                        val isF = enc == AudioFormat.ENCODING_PCM_FLOAT
                        val bps = if (isF) 4 else 2
                        val frames = info.size / (bps * chn)
                        for (f in 0 until frames) {
                            val p = info.offset + f * chn * bps
                            val s = if (isF) ob.getFloat(p) else ob.getShort(p) / 32768f
                            sk.add(s)
                        }
                        if (sk.over) outDone = true
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    dc.releaseOutputBuffer(oi, false)
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = dc.outputFormat
                    srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    chn = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    enc = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    else AudioFormat.ENCODING_PCM_16BIT
                } else if (inDone && ++idle > 200) {
                    outDone = true
                }
            }
            return sink?.done()
        } finally {
            try {
                codec?.stop()
            } catch (t: Throwable) {
            }
            try {
                codec?.release()
            } catch (t: Throwable) {
            }
            ex.release()
        }
    }

    /** Порт mxChroma: 12 нот, октавы 48..71 по MIDI. */
    private fun chroma(d: FloatArray, sr: Int): DoubleArray {
        val s0 = min(d.size - 1, floor(d.size * 0.25).toInt())
        val win = min(d.size - s0, sr * 18)
        val step = max(1, win / 16384)
        val ch = DoubleArray(12)
        val nn = min(win / step, 4096)
        for (m in 48 until 72) {
            val f = 440.0 * 2.0.pow((m - 69) / 12.0)
            val w = 2 * PI * f / (sr.toDouble() / step)
            var re = 0.0
            var im = 0.0
            for (k in 0 until nn) {
                val x = d[s0 + k * step]
                re += x * cos(w * k)
                im -= x * sin(w * k)
            }
            ch[m % 12] += sqrt(re * re + im * im)
        }
        var norm = 0.0
        for (m in 0 until 12) norm += ch[m] * ch[m]
        norm = sqrt(norm)
        if (norm == 0.0) norm = 1.0
        for (m in 0 until 12) ch[m] /= norm
        return ch
    }

    /** Порт mxGrid: темп, фаза ударов, ритмические начало и конец, сильная доля такта. */
    internal fun grid(d: FloatArray, sr: Int): BeatGrid {
        val hop = max(1, (sr * 0.005).roundToInt())
        val fs = sr.toDouble() / hop
        val nf = d.size / hop
        val dur = d.size.toDouble() / sr
        val lo = FloatArray(nf)
        val hi = FloatArray(nf)
        val env = FloatArray(nf)
        val a1 = exp(-2 * PI * 140 / sr)
        val ah = exp(-2 * PI * 2500 / sr)
        var l1 = 0.0
        var l2 = 0.0
        var h1 = 0.0
        var px = 0.0
        for (i in 0 until nf) {
            var s1 = 0.0
            var s2 = 0.0
            var s3 = 0.0
            for (j in 0 until hop) {
                val x = d[i * hop + j].toDouble()
                l1 = a1 * l1 + (1 - a1) * x
                l2 = a1 * l2 + (1 - a1) * l1
                h1 = ah * (h1 + x - px)
                px = x
                s1 += l2 * l2
                s2 += h1 * h1
                s3 += x * x
            }
            lo[i] = sqrt(s1 / hop).toFloat()
            hi[i] = sqrt(s2 / hop).toFloat()
            env[i] = sqrt(s3 / hop).toFloat()
        }
        var mL = 0.0
        var mH = 0.0
        for (i in 0 until nf) {
            mL += lo[i]
            mH += hi[i]
        }
        mL = mL / nf + 1e-9
        mH = mH / nf + 1e-9
        val ll = FloatArray(nf)
        val lh = FloatArray(nf)
        for (i in 0 until nf) {
            ll[i] = ln(1 + 8 * lo[i] / mL).toFloat()
            lh[i] = ln(1 + 8 * hi[i] / mH).toFloat()
        }
        val onlo = FloatArray(nf)
        val on0 = FloatArray(nf)
        val on = FloatArray(nf)
        for (i in 2 until nf) {
            val v = ll[i] - ll[i - 2]
            onlo[i] = if (v > 0f) v else 0f
            val w2 = lh[i] - lh[i - 2]
            on0[i] = (if (v > 0f) v else 0f) + 0.5f * (if (w2 > 0f) w2 else 0f)
        }
        for (i in 1 until nf - 1) on[i] = 0.25f * on0[i - 1] + 0.5f * on0[i] + 0.25f * on0[i + 1]

        // 1. общий темп: сворачиваем кривую атак по периоду, берём самую острую гистограмму
        fun fold(bpm: Double, nb: Int): Double {
            val p = fs * 60.0 / bpm
            val h = DoubleArray(nb)
            var ph = 0.0
            val inc = 1.0 / p
            for (n in 0 until nf) {
                val b = min(nb - 1, (ph * nb).toInt())
                h[b] += on[n].toDouble()
                ph += inc
                if (ph >= 1.0) ph -= 1.0
            }
            var sum = 0.0
            var q = 0.0
            for (b in 0 until nb) {
                sum += h[b]
                q += h[b] * h[b]
            }
            return if (sum > 0) (q / (sum * sum)) * nb - 1 else 0.0
        }

        fun prior(b: Double): Double {
            val z = ln(b / 128.0) / ln(2.0) / 0.5
            return 0.6 + 0.4 * exp(-0.5 * z * z)
        }

        var bB = 120.0
        var bS = -1.0
        for (k in 0..360) {
            val bp = 82.0 + k * 0.25
            val sc = fold(bp, 32) * prior(bp)
            if (sc > bS) {
                bS = sc
                bB = bp
            }
        }
        val b0 = bB
        bS = -1.0
        for (k in 0..100) {
            val bf = b0 - 0.5 + k * 0.01
            val sc = fold(bf, 48)
            if (sc > bS) {
                bS = sc
                bB = bf
            }
        }
        val bpm = bB
        val per = 60.0 / bpm
        val pf = per * fs

        // 2. фаза ударов внутри участка
        fun phaseAt(t0: Double, t1: Double): Double {
            val i0 = max(0, floor(t0 * fs).toInt())
            val i1 = min(nf - 3, floor(t1 * fs).toInt())
            val n = floor((i1 - i0) / pf).toInt() - 1
            if (n < 4) return t0
            var best = -1.0
            var bp2 = 0.0
            var ph = 0.0
            while (ph < pf) {
                var s = 0.0
                for (k2 in 0 until n) {
                    val f = i0 + ph + k2 * pf
                    val fi = f.toInt()
                    val fr = f - fi
                    s += on[fi] * (1 - fr) + on[fi + 1] * fr
                }
                if (s > best) {
                    best = s
                    bp2 = ph
                }
                ph += 0.25
            }
            return (i0 + bp2) / fs
        }

        // 3. ритмические начало и конец (окна по 2 с) и слышимый конец
        val pre = DoubleArray(nf + 1)
        for (i in 0 until nf) pre[i + 1] = pre[i] + on[i]
        val hw = fs.roundToInt()
        fun rs(i2: Int): Double {
            val a = max(0, i2 - hw)
            val b = min(nf, i2 + hw)
            return (pre[b] - pre[a]) / (b - a)
        }

        val smp = ArrayList<Double>()
        val smpE = ArrayList<Double>()
        val st2 = max(1, (fs / 2).roundToInt())
        var si = floor(nf * 0.22).toInt()
        val sEnd = floor(nf * 0.78).toInt()
        while (si < sEnd) {
            smp.add(rs(si))
            smpE.add(env[si].toDouble())
            si += st2
        }
        smp.sort()
        smpE.sort()
        var medR = if (smp.isNotEmpty()) smp[smp.size shr 1] else 0.05
        val medE = if (smpE.isNotEmpty()) smpE[smpE.size shr 1] else 0.05
        if (!(medR > 0)) medR = 0.05

        var intro = 0.0
        var rEnd = dur
        var aEnd = dur
        val st10 = max(1, (fs / 10).roundToInt())
        var i = 0
        val lim40 = min(nf, floor(40 * fs).toInt())
        while (i < lim40) {
            if (rs(i) > medR * 0.5) {
                intro = i / fs
                break
            }
            i += st10
        }
        i = nf - 1
        while (i > nf * 0.5) {
            if (rs(i) > medR * 0.35) {
                rEnd = min(dur, i / fs + 0.5)
                break
            }
            i -= st10
        }
        i = nf - 1
        while (i > nf * 0.5) {
            if (env[i] > medE * 0.03) {
                aEnd = min(dur, i / fs + 0.1)
                break
            }
            i--
        }
        val outro = max(min(rEnd + 1.5, aEnd), min(dur, 20.0))

        // 4. якоря сетки: первый удар после вступления и удар в зоне конца
        val gI = phaseAt(intro, min(dur, intro + 24))
        val gIn = gI + ceil((intro - 0.1 * per - gI) / per) * per
        val gOut = phaseAt(max(0.0, outro - 26), max(2.0, outro - 1))

        // 5. сильная доля: слот такта на 4 удара с самой сильной низкой атакой
        fun down(g: Double, t0: Double, t1: Double): Pair<Int, Double> {
            val sm = DoubleArray(4)
            val ct = IntArray(4)
            val n0 = ceil((t0 - g) / per).toInt()
            val n1 = floor((t1 - g) / per).toInt()
            for (n in n0..n1) {
                val t = g + n * per
                val fi = (t * fs).roundToInt()
                if (fi < 4 || fi >= nf - 4) continue
                var mx = 0f
                for (m in -4..4) if (onlo[fi + m] > mx) mx = onlo[fi + m]
                val r = ((n % 4) + 4) % 4
                sm[r] += mx.toDouble()
                ct[r]++
            }
            val av = DoubleArray(4)
            var bi = 0
            var bs = -1.0
            for (r in 0 until 4) {
                av[r] = if (ct[r] > 0) sm[r] / ct[r] else 0.0
                if (av[r] > bs) {
                    bs = av[r]
                    bi = r
                }
            }
            var o = 0.0
            var oc = 0
            for (r in 0 until 4) if (r != bi) {
                o += av[r]
                oc++
            }
            o = o / oc + 1e-9
            return Pair(bi, bs / o)
        }

        val dI = down(gIn, intro, min(dur, intro + 34))
        val dO = down(gOut, max(0.0, outro - 36), outro - 1)
        var audStart = 0.0
        for (k in 0 until lim40) {
            if (env[k] > medE * 0.03) {
                audStart = k / fs
                break
            }
        }
        val b0p = ((gIn % per) + per) % per
        return BeatGrid(
            bpm = bpm, per = per, intro = intro, outro = outro, audStart = audStart,
            gIn = gIn, gOut = gOut, dIn = dI.first, cIn = dI.second,
            dOut = dO.first, cOut = dO.second, beat0 = b0p,
            chroma = chroma(d, sr), dur = dur
        )
    }
}
