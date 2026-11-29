package org.ed22.text22.core

/**
 * Pure decision logic for the on-device image filter.
 *
 * Model: GantMan nsfw_model MobileNetV2 (224x224), 5 softmax outputs in the
 * order: drawings, hentai, neutral, porn, sexy.
 */
object ImageFilter {
    val CLASSES = listOf("drawings", "hentai", "neutral", "porn", "sexy")

    enum class Action { NONE, REPORT, BLUR }

    data class Thresholds(
        val blur: Double = 0.80,      // explicit (porn + hentai) at or above this: blurred on screen + reported
        val report: Double = 0.50,    // explicit at or above this: reported as questionable
        val suggestive: Double = 0.85 // "sexy" alone at or above this: reported as questionable
    )

    data class Verdict(val action: Action, val explicit: Double, val suggestive: Double, val scores: Map<String, Double>)

    fun decide(probs: FloatArray, t: Thresholds = Thresholds()): Verdict {
        require(probs.size == CLASSES.size) { "Expected ${CLASSES.size} outputs" }
        val scores = CLASSES.indices.associate { CLASSES[it] to Math.round(probs[it] * 1000) / 1000.0 }
        val explicit = (probs[1] + probs[3]).toDouble()
        val suggestive = probs[4].toDouble()
        val action = when {
            explicit >= t.blur -> Action.BLUR
            explicit >= t.report || suggestive >= t.suggestive -> Action.REPORT
            else -> Action.NONE
        }
        return Verdict(action, explicit, suggestive, scores)
    }

    /**
     * 64-bit difference hash from a 9x8 grayscale thumbnail (row-major, 72 values 0..255).
     * Used for de-duplication and so Ed22 can match repeat images without receiving pixels.
     */
    fun dHash(gray9x8: IntArray): String {
        require(gray9x8.size == 72)
        var bits = 0UL
        for (y in 0 until 8) for (x in 0 until 8) {
            bits = bits shl 1
            if (gray9x8[y * 9 + x] > gray9x8[y * 9 + x + 1]) bits = bits or 1UL
        }
        return bits.toString(16).padStart(16, '0')
    }

}

/** Limits how many filter reports a device sends, and suppresses duplicates. */
class FilterRateLimiter(private val maxPerHour: Int = 30, private val now: () -> Long = { System.currentTimeMillis() }) {
    private val sentTimes = ArrayDeque<Long>()
    private val seen = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 2000
    }

    @Synchronized
    fun allow(key: String): Boolean {
        val t = now()
        seen[key]?.let { if (t - it < SecureLog.DAY_MS) return false }
        while (sentTimes.isNotEmpty() && t - sentTimes.first() > 3_600_000) sentTimes.removeFirst()
        if (sentTimes.size >= maxPerHour) return false
        sentTimes.addLast(t); seen[key] = t
        return true
    }
}
