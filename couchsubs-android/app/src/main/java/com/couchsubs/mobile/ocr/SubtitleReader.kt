// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.ocr

import com.couchsubs.mobile.core.CropRegion
import com.couchsubs.mobile.core.Alpha20
import com.couchsubs.mobile.core.RoiPool
import com.couchsubs.mobile.core.GrayFrame
import com.couchsubs.mobile.core.Reading
import com.couchsubs.mobile.core.TextBox
import com.couchsubs.mobile.core.TextLine
import com.couchsubs.mobile.core.TextWord
import com.couchsubs.mobile.remoteplay.VideoFrame
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit

/** Karenin altyazı bölgesinden kopyalanmış parlaklık (Y) düzlemi: yazı tanımaya bu gider, kare hemen bırakılır. */
class RegionPixels(
    val nv21: ByteArray, val width: Int, val height: Int, val signature: Long,
    /** Bölgenin yarım çözünürlüklü U ve V düzlemleri (önce U, sonra V); kare renk taşımıyorsa null. */
    val chroma: ByteArray? = null,
    /** Bölgenin karedeki sol üst köşesi (piksel). */
    val left: Int = 0, val top: Int = 0,
    val captureNanos: Long = 0,
    val sourceCaptureNanos: Long = 0,
) {
    internal var lease: RoiPool.Lease? = null
    internal fun release() { lease?.release() }

    /** Kumanda simgelerinin kesileceği gri kare (NV21'in başı parlaklık düzlemidir; kopya alınmaz). */
    val gray: GrayFrame get() = GrayFrame(nv21, width, height)

    /**
     * (x, y) noktasının rengi (0xRRGGBB; BT.601, sınırlı aralık): ekran yazısının özgün zemin ve yazı rengi için. Renk
     * yoksa null; stil gri tonla bulunur.
     */
    val color: ((Int, Int) -> Int)?
        get() {
            val uv = chroma ?: return null
            val cw = width / 2
            val plane = cw * (height / 2)
            return { x, y ->
                val luma = (nv21[y * width + x].toInt() and 0xff) - 16
                val i = (y / 2) * cw + (x / 2).coerceAtMost(cw - 1)
                val u = (uv[i].toInt() and 0xff) - 128
                val v = (uv[plane + i].toInt() and 0xff) - 128
                val c = 1.164 * luma
                fun ch(value: Double) = value.toInt().coerceIn(0, 255)
                (ch(c + 1.596 * v) shl 16) or (ch(c - 0.392 * u - 0.813 * v) shl 8) or ch(c + 2.017 * u)
            }
        }
}

/**
 * Altyazı bölgesini Google ML Kit (cihaz üstü, Latin modeli uygulamayla gelir) ile okur. Renk gerekmez: yalnız parlaklık
 * düzlemi kopyalanır, renk düzlemleri nötr (128) bırakılır; bu hem hızlıdır hem beyaz/sarı altyazıyı aynı okur.
 */
private val readCount = java.util.concurrent.atomic.AtomicLong()
private val readPixels = java.util.concurrent.atomic.AtomicLong()

class SubtitleReader(language: String = "en") : AutoCloseable {
    // Oyunun dili Japoncaysa Japonca modeli (uygulamayla gelir); diğer diller (en, de, fr, es) Latin modeliyle okunur
    // (Mac/iPhone VisionReader(language:) ile aynı seçim).
    private val recognizer = if (language == "ja")
        TextRecognition.getClient(com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions.Builder().build())
    else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    companion object {
        private val pool = RoiPool()

        /**
         * Karenin (Y düzlemi) bölgesini NV21 gri görüntüye kopyalar (en ve boy çift sayıya yuvarlanır). [reuse]: boyu
         * tutuyorsa dizileri yeniden kullanılır (artık kullanılmayan önceki kopya; bütün kare kopyası her turda yeni ~4 MB
         * ayırmasın).
         */
        fun copyRegion(frame: VideoFrame, region: CropRegion, reuse: RegionPixels? = null,
                       maxPixels: Int = Int.MAX_VALUE, lumaOnly: Boolean = false, pooled: Boolean = false): RegionPixels? {
            val started = System.nanoTime()
            val frameWidth = frame.width
            val frameHeight = frame.height
            if (frameWidth <= 0 || frameHeight <= 0 || frame.rowStride < frameWidth) return null
            val left = (region.left * frameWidth).toInt().coerceIn(0, frameWidth) and 1.inv()
            val top = (region.top * frameHeight).toInt().coerceIn(0, frameHeight) and 1.inv()
            val width = ((region.right - region.left) * frameWidth).toInt().coerceAtMost(frameWidth - left) and 1.inv()
            val height = ((region.bottom - region.top) * frameHeight).toInt().coerceAtMost(frameHeight - top) and 1.inv()
            if (width < 16 || height < 16 || width.toLong() * height > maxPixels) return null
            // Yerel taraf arabelleği her karede yeniden yazar: konum ve sınır başkasının işini bozmasın diye kopya.
            val lease = if (pooled && Alpha20.pool && lumaOnly && reuse == null)
                pool.borrow(width * height * 3 / 2) else null
            var transferred = false
            try {
                val out = lease?.data ?: reuse?.nv21?.takeIf { it.size == width * height * 3 / 2 }
                    ?: ByteArray(width * height * 3 / 2)
                val copy = frame.copyLumaRegion
                if (copy != null) {
                    if (!copy(left, top, width, height, out)) return null
                } else {
                    val buffer = frame.buffer.duplicate()
                    val rowStride = frame.rowStride
                    if ((top + height - 1).toLong() * rowStride + left + width > buffer.limit()) return null
                    for (y in 0 until height) {
                        buffer.position((top + y) * rowStride + left)
                        buffer.get(out, y * width, width)
                    }
                }
                out.fill(128.toByte(), width * height)
                var signature = 1125899906842597L
                for (y in 0 until height step 8) {
                    for (x in 0 until width step 8) signature = 31 * signature + (out[y * width + x].toInt() and 0xf0)
                }
                // Renk düzlemleri ayrı tutulur (yazı tanıma gri okur; renk yalnız stil içindir).
                val chroma = frame.chroma?.takeUnless { lumaOnly }?.let { planes ->
                    val cw = width / 2
                    val ch = height / 2
                    val result = reuse?.chroma?.takeIf { it.size == 2 * cw * ch } ?: ByteArray(2 * cw * ch)
                    val u = planes.u.duplicate()
                    val v = planes.v.duplicate()
                    val end = ((top / 2 + ch - 1) * planes.stride + left / 2 + cw).toLong()
                    if (end > u.capacity() || end > v.capacity()) null else {
                        for (y in 0 until ch) {
                            val at = (top / 2 + y) * planes.stride + left / 2
                            u.position(at); u.get(result, y * cw, cw)
                            v.position(at); v.get(result, cw * ch + y * cw, cw)
                        }
                        result
                    }
                }
                return RegionPixels(out, width, height, signature, chroma, left, top,
                    frame.captureNanos + System.nanoTime() - started, frame.captureNanos).also {
                        it.lease = lease
                        transferred = true
                    }
            } finally {
                if (!transferred) lease?.release()
            }
        }
    }

    /** Bölgeyi okur (bloklar; okuma iş parçacığında çağrılır). Satır kutuları bölgeye oranladır. */
    fun read(pixels: RegionPixels, timing: ((String, Long) -> Unit)? = null): Reading {
        readCount.incrementAndGet()
        readPixels.addAndGet(pixels.width.toLong() * pixels.height)
        val inputAt = System.nanoTime()
        val input = InputImage.fromByteArray(pixels.nv21, pixels.width, pixels.height, 0, InputImage.IMAGE_FORMAT_NV21)
        val recognizeAt = System.nanoTime()
        timing?.invoke("ocr_input", (recognizeAt - inputAt) / 1_000_000)
        val text = try {
            val task = recognizer.process(input)
            val lease = pixels.lease
            val observed = java.util.concurrent.atomic.AtomicLong()
            lease?.retainTask()
            task.addOnCompleteListener(java.util.concurrent.Executor { it.run() }) {
                observed.set(System.nanoTime())
                lease?.release()
            }
            try {
                Tasks.await(task, 5, TimeUnit.SECONDS)
            } finally {
                val returned = System.nanoTime()
                val done = observed.get()
                if (done > 0) {
                    timing?.invoke("ocr_task_observed", (done - recognizeAt) / 1_000_000)
                    timing?.invoke("ocr_await_resume", (returned - done).coerceAtLeast(0) / 1_000_000)
                }
            }
        } finally {
            timing?.invoke("ocr_recognizer", (System.nanoTime() - recognizeAt) / 1_000_000)
        }
        val mapAt = System.nanoTime()
        val lines = mutableListOf<TextLine>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox?.let {
                    TextBox(
                        it.left.toDouble() / pixels.width, it.top.toDouble() / pixels.height,
                        it.right.toDouble() / pixels.width, it.bottom.toDouble() / pixels.height,
                    )
                }
                // Sözcük yerleri yazının içindeki kumanda simgesini bulmaya yarar (ButtonIcons); yeri eksik sözcük varsa hiçbiri verilmez.
                val words = line.elements.mapNotNull { element ->
                    element.boundingBox?.let {
                        TextWord(element.text, TextBox(
                            it.left.toDouble() / pixels.width, it.top.toDouble() / pixels.height,
                            it.right.toDouble() / pixels.width, it.bottom.toDouble() / pixels.height,
                        ))
                    }
                }
                lines.add(TextLine(line.text, box, words = if (words.isNotEmpty() && words.size == line.elements.size) words else null,
                    confidence = line.confidence))
            }
        }
        // Yukarıdan aşağı (ML Kit blok sırası her zaman öyle değil).
        return Reading(lines.sortedBy { it.box?.top ?: 0.0 }).also {
            timing?.invoke("ocr_map", (System.nanoTime() - mapAt) / 1_000_000)
        }
    }

    override fun close() = recognizer.close()

    /** Görüntü iletmeyen sayaçlar (bellek dökümü, CS-ESXRNP; iPhone `VisionReader.inProcessReads`). */
    object Reads {
        /** Süreç başından beri ML Kit'e verilen okuma sayısı ve toplam megapiksel. */
        fun snapshot(): Pair<Long, Long> = readCount.get() to readPixels.get() / 1_000_000
    }
}
