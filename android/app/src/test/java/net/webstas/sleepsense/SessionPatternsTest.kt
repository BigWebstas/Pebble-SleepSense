package net.webstas.sleepsense

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPatternsTest {
    // Six hours, one sample a minute: every 40 minutes a noise spike, then two minutes awake with a higher heart rate
    private fun night(): JSONObject {
        val start = 1_800_000_000_000L
        val samples = JSONArray()
        for (i in 0 until 360) {
            val spike = i % 40 in 0..4
            val awake = i % 40 in 3..8
            samples.put(JSONObject().put("t", start + i * 60_000L).put("s", if (awake) 0 else if (i % 90 < 30) 2 else 1)
                .put("hr", if (awake) 72 else 54).put("m", if (awake) 40 else 2).put("n", if (spike) 52 else 33))
        }
        return JSONObject().put("start", start).put("end", start + 360 * 60_000L).put("samples", samples)
    }

    @Test fun findsTheLinks() {
        val links = SessionPatterns.links(night())
        println(links.joinToString("\n"))
        assertTrue(links.any { it.startsWith("heart rate vs being awake") && it.contains("strong") })
        assertTrue(links.any { it.contains("noise spikes") && it.contains("after 9 of them") })
    }

    @Test fun timelineHasRows() {
        val rows = SessionPatterns.timeline(night())
        println(rows.take(3).joinToString("\n"))
        assertTrue(rows.size == 24)
    }
}
