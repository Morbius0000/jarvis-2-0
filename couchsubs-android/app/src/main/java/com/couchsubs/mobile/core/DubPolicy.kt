// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** Independent build switches for the test branch. */
internal object Alpha20 {
    const val dialogue = true
    const val retryLocal = true
    const val timing = true
    const val preload = true
    const val continuous = true
    const val prime = true
    const val pool = true
    const val distinguishEmpty = true
    const val events = true
}

internal object DubPolicy {
    private val speaker = ThreadLocal<String>()
    private val safe = Regex("[^\\p{L}\\p{N} .'-]")

    fun <T> dialogue(name: String?, action: () -> T): T {
        if (!Alpha20.dialogue) return action()
        val old = speaker.get()
        speaker.set(name.orEmpty().replace(safe, "").take(48).ifBlank { "?" })
        return try { action() } finally {
            if (old == null) speaker.remove() else speaker.set(old)
        }
    }

    fun instruction(original: String?, cadence: Long?, debt: Long): String? {
        val character = speaker.get() ?: return original
        val budget = cadence?.let { ((it - debt).coerceIn(500, 10000) / 250) * 250 }
        val target = budget?.let { "Yaklaşık $it ms konuşma süresini hedefle." }
            ?: "Süre belirsiz. Gereksiz uzatma."
        val policy = "TR-DUB-v1 • Konuşmacı etiketi «$character». $target " +
            "Doğal, akıcı oyun Türkçesi kullan. Kısa sözleri gereksiz değiştirme. " +
            "Süreye sığmasa da anlamı, duyguyu, karakteri, hitabı, isimleri, sayıları, " +
            "olumsuzluğu ve olayları koru. Cümle atlama. Etiketi yanıta ekleme."
        return listOfNotNull(policy, original).joinToString("\n")
    }

    fun speed(request: Float, manual: Int, adaptive: Boolean): Float =
        if (Alpha20.timing && adaptive) minOf(request, maxOf(1.08f, manual / 100f)) else request

    fun remaining(totalMs: Long, playedFrames: Long, rate: Int, speed: Float): Long =
        ((totalMs - playedFrames * 1000L / rate).coerceAtLeast(0) / speed).toLong()
}
