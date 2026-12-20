package net.webstas.sleepsense

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * How the graphs of one night move together, worked out here so the sleep coach gets the links as numbers
 * instead of having to spot them in a long series: correlations between the readings in 5-minute slots, whether
 * noise spikes were followed by waking, and a short timeline of the night.
 */
object SessionPatterns {
    private const val SLOT_MS = 5 * 60_000L
    private const val MIN_SLOTS = 12   // an hour of overlap before a correlation is worth reporting
    private const val MIN_R = 0.3

    private val SERIES = linkedMapOf(
        "hr" to "heart rate", "m" to "movement", "n" to "noise", "o2" to "SpO2",
        "br" to "breathing", "hrv" to "HRV", "g" to "blood sugar", "l" to "light",
    )

    private class Slot(val t: Long) {
        val sums = HashMap<String, Double>()
        val counts = HashMap<String, Int>()
        val stages = IntArray(4)
        fun add(key: String, v: Double) { sums[key] = (sums[key] ?: 0.0) + v; counts[key] = (counts[key] ?: 0) + 1 }
        fun avg(key: String): Double? = counts[key]?.let { sums.getValue(key) / it }
        val stage get() = stages.indices.maxByOrNull { stages[it] }?.takeIf { stages[it] > 0 }
    }

    private fun slots(s: JSONObject): List<Slot> {
        val start = s.optLong("start")
        val samples = s.optJSONArray("samples") ?: JSONArray()
        val byIndex = sortedMapOf<Long, Slot>()
        for (i in 0 until samples.length()) {
            val p = samples.getJSONObject(i)
            val idx = (p.optLong("t") - start) / SLOT_MS
            val slot = byIndex.getOrPut(idx) { Slot(start + idx * SLOT_MS) }
            if (p.has("s")) slot.stages[p.optInt("s").coerceIn(0, 3)]++
            for (key in SERIES.keys) {
                if (!p.has(key)) continue
                val v = p.optDouble(key)
                // Zero means "no reading" for all but movement (and light 0 is unknown)
                if (v.isNaN() || (v <= 0 && key != "m")) continue
                slot.add(key, v)
            }
        }
        return byIndex.values.toList()
    }

    private fun pearson(pairs: List<Pair<Double, Double>>): Double? {
        if (pairs.size < MIN_SLOTS) return null
        val mx = pairs.sumOf { it.first } / pairs.size
        val my = pairs.sumOf { it.second } / pairs.size
        var sxy = 0.0; var sxx = 0.0; var syy = 0.0
        for ((x, y) in pairs) { sxy += (x - mx) * (y - my); sxx += (x - mx) * (x - mx); syy += (y - my) * (y - my) }
        if (sxx == 0.0 || syy == 0.0) return null
        return sxy / sqrt(sxx * syy)
    }

    private fun strength(r: Double) = when { abs(r) >= 0.7 -> "strong"; abs(r) >= 0.5 -> "moderate"; else -> "weak" }

    /** Correlations and event links for one night, one item per line; empty when there is too little data. */
    fun links(s: JSONObject): List<String> {
        val slots = slots(s)
        val out = mutableListOf<Pair<Double, String>>()
        // Each reading against being awake and being in deep sleep, and the readings against each other
        val derived = mapOf(
            "awake" to { sl: Slot -> sl.stage?.let { if (it == 0) 1.0 else 0.0 } },
            "deep" to { sl: Slot -> sl.stage?.let { if (it == 2) 1.0 else 0.0 } },
        )
        val keys = SERIES.keys.toList()
        for ((i, a) in keys.withIndex()) {
            for (b in keys.drop(i + 1)) {
                val r = pearson(slots.mapNotNull { sl -> sl.avg(a)?.let { x -> sl.avg(b)?.let { y -> x to y } } }) ?: continue
                if (abs(r) >= MIN_R) out += abs(r) to "${SERIES[a]} and ${SERIES[b]}: r=%.2f (%s, %s)".format(r, strength(r), if (r > 0) "rise together" else "one rises as the other falls")
            }
            for ((name, f) in derived) {
                val r = pearson(slots.mapNotNull { sl -> sl.avg(a)?.let { x -> f(sl)?.let { y -> x to y } } }) ?: continue
                if (abs(r) >= MIN_R) out += abs(r) to "${SERIES[a]} vs being $name: r=%.2f (%s, %s while $name)".format(r, strength(r), if (r > 0) "higher" else "lower")
            }
        }
        // The same slot or the next: does a reading lead waking? (noise and heart rate are the usual suspects)
        for (a in listOf("n", "hr", "m")) {
            val pairs = slots.zipWithNext().mapNotNull { (x, y) -> x.avg(a)?.let { v -> y.stage?.let { st -> v to if (st == 0) 1.0 else 0.0 } } }
            val r = pearson(pairs) ?: continue
            if (r >= MIN_R) out += r to "${SERIES[a]} 5 min before being awake: r=%.2f (%s, it tends to lead waking)".format(r, strength(r))
        }
        val lines = out.sortedByDescending { it.first }.take(8).map { it.second }.toMutableList()
        noiseSpikes(slots)?.let { lines += it }
        return lines
    }

    // Noise well above the night's usual level, and how often waking followed within 10 minutes
    private fun noiseSpikes(slots: List<Slot>): String? {
        val levels = slots.mapNotNull { it.avg("n") }.sorted()
        if (levels.size < MIN_SLOTS) return null
        val usual = levels[levels.size / 2]
        val spikes = slots.indices.filter { i -> slots[i].avg("n")?.let { it >= usual + 10 } == true }
        if (spikes.isEmpty()) return "no noise spikes (10 dB over the usual ${usual.toInt()} dB)"
        val woke = spikes.count { i -> (i..minOf(i + 2, slots.lastIndex)).any { slots[it].stage == 0 } }
        val awakeShare = slots.count { it.stage == 0 } * 100 / slots.size.coerceAtLeast(1)
        return "${spikes.size} noise spikes (10 dB over the usual ${usual.toInt()} dB); awake within 10 min after $woke of them (awake $awakeShare% of the night overall)"
    }

    /** The night in 15-minute rows: time, main stage, then the averages of whatever was measured. */
    fun timeline(s: JSONObject): List<String> {
        val zone = ZoneId.systemDefault()
        val names = arrayOf("awake", "light", "deep", "REM")
        return slots(s).groupBy { (it.t - s.optLong("start")) / (3 * SLOT_MS) }.values.map { group ->
            val stages = IntArray(4).also { arr -> group.forEach { g -> g.stages.forEachIndexed { i, n -> arr[i] += n } } }
            val stage = stages.indices.maxByOrNull { stages[it] }?.takeIf { stages[it] > 0 }?.let { names[it] } ?: "-"
            val time = Instant.ofEpochMilli(group.first().t).atZone(zone).toLocalTime().withSecond(0).withNano(0)
            val values = SERIES.keys.filter { it != "l" }.mapNotNull { key ->
                val vs = group.mapNotNull { it.avg(key) }
                if (vs.isEmpty()) null else "$key ${vs.average().toInt()}"
            }
            "$time $stage " + values.joinToString(" ")
        }
    }
}
