package net.webstas.sleepsense

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection

/**
 * Blood sugar readings from xDrip+, read from its local web server (Inter-app settings, "xDrip Web Service"),
 * the same source the PebbleXDrip watch app uses. They are kept, tracking or not, to be laid next to the
 * nights in History. Values are in mg/dL, as xDrip+ serves them.
 */
object GlucoseLog {
    private const val PREFS = "glucose"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PRUNED = "pruned"
    private const val KEEP_MS = 40L * 24 * 3600 * 1000 // the watch keeps 35 days of nights
    private const val DAY_MS = 24L * 3600 * 1000

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context) = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, on: Boolean) = prefs(context).edit { putBoolean(KEY_ENABLED, on) }

    private fun file(context: Context) = File(context.filesDir, "glucose.csv")

    /**
     * Adds the readings (stored as "<millis>,<mg/dL>" per line) not already held: every fetch brings back
     * the last day, so most are known. Implausible, future or too old ones are dropped.
     */
    @Synchronized
    fun addAll(context: Context, readings: List<Pair<Long, Int>>, now: Long = System.currentTimeMillis()) {
        val f = file(context)
        val lines = if (f.exists()) f.readLines() else emptyList()
        val known = lines.mapTo(HashSet()) { it.substringBefore(',') }
        val fresh = readings.filter { (at, mgdl) ->
            mgdl in 20..600 && at <= now + 5 * 60_000 && at >= now - KEEP_MS && known.add(at.toString())
        }
        if (fresh.isEmpty()) return
        f.appendText(fresh.joinToString("") { (at, mgdl) -> "$at,$mgdl\n" })
        if (now - prefs(context).getLong(KEY_PRUNED, 0) > DAY_MS) {
            val kept = f.readLines().filter { (it.substringBefore(',').toLongOrNull() ?: 0) >= now - KEEP_MS }
            f.writeText(kept.joinToString("") { it + "\n" })
            prefs(context).edit { putLong(KEY_PRUNED, now) }
        }
    }

    /** The readings between [start] and [end] as (time in millis, mg/dL), oldest first. */
    @Synchronized
    fun readings(context: Context, start: Long, end: Long): List<Pair<Long, Int>> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return f.readLines().mapNotNull { line ->
            val p = line.split(',')
            val at = p.getOrNull(0)?.toLongOrNull()
            val mgdl = p.getOrNull(1)?.toIntOrNull()
            if (p.size == 2 && at != null && mgdl != null && at in start..end) at to mgdl else null
        }.sortedBy { it.first }
    }

    /** The newest reading as (time in millis, mg/dL), or null if none has arrived. */
    @Synchronized
    fun latest(context: Context): Pair<Long, Int>? =
        file(context).takeIf { it.exists() }?.readLines()?.mapNotNull { line ->
            val p = line.split(',')
            (p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null) to (p.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null)
        }?.maxByOrNull { it.first }
}

/**
 * Asks xDrip+'s web server for its readings of the last day, so any missed while the phone slept or xDrip+
 * was away are filled in. What went wrong the last time is kept for the settings card.
 */
object XdripClient {
    private const val URL = "http://127.0.0.1:17580/sgv.json?count=288" // a day of 5-minute readings
    const val POLL_MS = 5 * 60_000L

    /** Why the last fetch brought nothing, or null if it worked. */
    @Volatile
    var problem: String? = null
        private set

    /** The (time in millis, mg/dL) pairs in a sgv.json reply, oldest first; entries without both are skipped. */
    fun parse(body: String): List<Pair<Long, Int>> {
        val rows = JSONArray(body)
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val at = row.optLong("date")
            val mgdl = row.optInt("sgv")
            if (at > 0 && mgdl > 0) at to mgdl else null
        }.sortedBy { it.first }
    }

    /** One fetch, if the import is on. Blocks on the network: not for the main thread. */
    @Synchronized
    fun fetch(context: Context) {
        if (!GlucoseLog.isEnabled(context)) return
        problem = try {
            val connection = java.net.URL(URL).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 5000
                connection.readTimeout = 8000
                if (connection.responseCode != 200) "it answered HTTP ${connection.responseCode}"
                else {
                    val readings = parse(connection.inputStream.bufferedReader().readText())
                    GlucoseLog.addAll(context, readings)
                    if (readings.isEmpty()) "it has no readings" else null
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Log.w("XdripClient", "fetch failed: $e")
            "could not reach it"
        }
    }
}
