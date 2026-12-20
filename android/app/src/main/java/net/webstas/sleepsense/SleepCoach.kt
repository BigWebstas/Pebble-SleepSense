package net.webstas.sleepsense

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.launch

private const val CLAUDE_MODEL = "claude-opus-5-5"
private const val GEMINI_MODEL = "gemini-2.5-flash"
private const val NIGHTS = 14
private const val LINK_NIGHTS = 3 // recent nights that also get the links between their graphs
private const val MAX_HOLD_MS = 10L * 60_000 // a gap in the samples is unknown time, as in report-core.js

enum class CoachProvider(val id: String, val titleRes: Int) {
    CLAUDE("claude", R.string.coach_provider_claude),
    GEMINI("gemini", R.string.coach_provider_gemini),
}

/** The optional AI sleep summary: whether it is on, the provider and its API key, and the last answer. Off until the user switches it on. */
object CoachPrefs {
    private const val PREFS = "ai_coach" // not part of backups: it holds the key
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_AUTO = "auto_summary"
    private const val KEY_LAST = "last"
    private const val KEY_LAST_AT = "last_at"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context) = prefs(context).getBoolean(KEY_ENABLED, false)
    fun setEnabled(context: Context, on: Boolean) = prefs(context).edit { putBoolean(KEY_ENABLED, on) }

    fun autoSummary(context: Context) = prefs(context).getBoolean(KEY_AUTO, false)
    fun setAutoSummary(context: Context, on: Boolean) = prefs(context).edit { putBoolean(KEY_AUTO, on) }

    fun provider(context: Context): CoachProvider =
        CoachProvider.entries.firstOrNull { it.id == prefs(context).getString(KEY_PROVIDER, null) } ?: CoachProvider.CLAUDE

    fun setProvider(context: Context, provider: CoachProvider) = prefs(context).edit { putString(KEY_PROVIDER, provider.id) }

    // One key per provider, so switching back and forth does not ask again
    fun apiKey(context: Context, provider: CoachProvider = provider(context)): String? =
        prefs(context).getString("api_key_${provider.id}", null)?.takeIf { it.isNotBlank() }

    fun setApiKey(context: Context, provider: CoachProvider, key: String) =
        prefs(context).edit { putString("api_key_${provider.id}", key.trim()) }

    fun last(context: Context): Pair<Long, CoachAdvice>? {
        val json = prefs(context).getString(KEY_LAST, null) ?: return null
        return runCatching { prefs(context).getLong(KEY_LAST_AT, 0) to CoachAdvice.parse(json) }.getOrNull()
    }

    fun setLast(context: Context, json: String, at: Long) = prefs(context).edit {
        putString(KEY_LAST, json)
        putLong(KEY_LAST_AT, at)
    }
}

class NextAlarm(val label: String, val time: String, val reason: String)

/** What the model answers: a summary, advice, and the settings it suggests. */
class CoachAdvice(
    val summary: String,
    val recommendations: List<String>,
    val sleepMinutes: Int?,
    val bedtime: String?,
    val alarm: String?,
    val smartWindow: Int?,
    val nextAlarms: List<NextAlarm>,
) {
    /** The suggested alarm as (hour, minute), if it is a valid time. */
    fun alarmTime(): Pair<Int, Int>? = alarm?.let { t ->
        runCatching { LocalTime.parse(t) }.getOrNull()?.let { it.hour to it.minute }
    }

    companion object {
        fun parse(text: String): CoachAdvice {
            // Tolerates a code fence or a sentence around the object
            val json = JSONObject(text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1))
            fun strings(key: String) = json.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
            return CoachAdvice(
                summary = json.optString("summary"),
                recommendations = strings("recommendations"),
                sleepMinutes = json.optInt("sleep_minutes").takeIf { it in 60..960 },
                bedtime = json.optString("bedtime").takeIf { it.matches(Regex("\\d{1,2}:\\d{2}")) },
                alarm = json.optString("alarm").takeIf { it.matches(Regex("\\d{1,2}:\\d{2}")) }?.padStart(5, '0'),
                smartWindow = json.optInt("smart_window_min").takeIf { it in listOf(15, 30, 45) },
                nextAlarms = json.optJSONArray("next_alarms")?.let { a ->
                    (0 until a.length()).map { i ->
                        a.getJSONObject(i).let { NextAlarm(it.optString("label"), it.optString("time"), it.optString("reason")) }
                    }
                } ?: emptyList(),
            )
        }
    }
}

object SleepCoach {
    private val SYSTEM = """
        You are a sleep coach inside a sleep-tracking app. The user wears a smartwatch that tracks sleep stages, heart rate and
        movement; some nights also have blood oxygen, room noise, breathing rate, blood sugar (mg/dL) and a 1-5 star rating they
        gave. You get a compact summary of their latest sessions (sessions under about 2 hours are naps) and their current alarm
        settings. Be concrete and honest about what the data does and does not show; it is a consumer wearable, not a medical
        device, so do not diagnose, and suggest seeing a doctor only for something that clearly warrants it (for example repeated
        low blood oxygen). Base every suggestion on the numbers you were given.

        Recent nights also come with "links": correlations worked out between their graphs in 5-minute slots (r from -1 to 1,
        only |r| of 0.3 or more is listed) and whether noise spikes were followed by waking. Look for links that repeat across
        nights, and for patterns across nights in the per-night numbers (for example noisier nights with less deep sleep, or a
        higher heart rate on nights rated lower). Mention the meaningful ones in the summary and build recommendations on them.
        A correlation is not proof of cause, one night is not a pattern, and say so when a link is weak or seen only once.

        Reply with only one JSON object, no other text, in this shape:
        {"summary": "3-5 sentences on how they have been sleeping and any trend",
         "recommendations": ["up to 5 short, specific suggestions"],
         "sleep_minutes": suggested time asleep per night, as whole minutes,
         "bedtime": "HH:MM, 24-hour",
         "alarm": "HH:MM, 24-hour, the alarm time to use",
         "smart_window_min": 15 or 30 or 45 (how long before the alarm time the watch may wake them in light sleep),
         "next_alarms": [{"label": "e.g. Tonight / Weekday / Weekend", "time": "HH:MM", "reason": "short"}]}
        next_alarms lists up to 3 upcoming alarms worth setting, soonest first.
    """.trimIndent()

    private val SESSION_SYSTEM = """
        You are a sleep coach inside a sleep-tracking app. You get the facts of the session the user just finished (from a consumer
        smartwatch, sometimes with blood oxygen, room noise, breathing rate, blood sugar in mg/dL and a star rating) and, for
        comparison, the sessions before it. A session under about 2 hours is a nap. Write 3 to 5 plain sentences, no headings, lists
        or markdown: how the session went, how it compares with the earlier ones, and one practical tip. Be concrete and use the
        numbers; say so when the data is too thin to tell. It is a consumer wearable, not a medical device: do not diagnose.
        You also get "links" for this session (correlations between its graphs in 5-minute slots, r from -1 to 1, and whether
        noise spikes were followed by waking) and a 15-minute timeline (hr heart rate, m movement, n noise dB, o2 SpO2 %,
        br breaths/min, hrv ms, g blood sugar mg/dL). Look for how the graphs relate, such as noise or a rising heart rate
        before waking, or SpO2 dips during deep sleep, and say what stands out. A correlation is not proof of cause; say when a
        link is weak.
    """.trimIndent()

    /** Finished sessions, oldest first, with the oximeter and imported blood sugar laid into their samples. */
    fun finishedSessions(context: Context): List<JSONObject> {
        val all = JSONArray(SessionStore.loadWithOximeter(context))
        return (0 until all.length()).map { all.getJSONObject(it) }.filter { !it.optBoolean("open") && it.optLong("end") > it.optLong("start") }
    }

    /** The facts of one session as one line of text. */
    private fun line(s: JSONObject): String {
        val zone = ZoneId.systemDefault()
        val start = s.optLong("start")
        val end = s.optLong("end")
        val samples = s.optJSONArray("samples") ?: JSONArray()
        val minutes = LongArray(4)
        var hrSum = 0; var hrN = 0; var o2Min = 101; var noiseSum = 0; var noiseN = 0; var brSum = 0; var brN = 0
        var gSum = 0; var gN = 0
        for (i in 0 until samples.length()) {
            val p = samples.getJSONObject(i)
            val to = if (i + 1 < samples.length()) samples.getJSONObject(i + 1).optLong("t") else end
            minutes[p.optInt("s").coerceIn(0, 3)] += (to - p.optLong("t")).coerceIn(0, MAX_HOLD_MS) / 60_000
            p.optInt("hr").takeIf { it > 0 }?.let { hrSum += it; hrN++ }
            p.optInt("o2").takeIf { it in 1..100 }?.let { o2Min = minOf(o2Min, it) }
            p.optInt("n").takeIf { it > 0 }?.let { noiseSum += it; noiseN++ }
            p.optInt("br").takeIf { it > 0 }?.let { brSum += it; brN++ }
            p.optInt("g").takeIf { it > 0 }?.let { gSum += it; gN++ }
        }
        val from = Instant.ofEpochMilli(start).atZone(zone)
        val until = Instant.ofEpochMilli(end).atZone(zone)
        return buildString {
            append("${from.toLocalDate()} ${from.toLocalTime().withSecond(0).withNano(0)}-${until.toLocalTime().withSecond(0).withNano(0)}")
            append(" in bed ${(end - start) / 60_000} min, asleep ${SessionStore.asleepMinutes(s)} min")
            append(" (awake ${minutes[0]}, light ${minutes[1]}, deep ${minutes[2]}, REM ${minutes[3]} min)")
            if (hrN > 0) append(", avg HR ${hrSum / hrN}")
            if (o2Min <= 100) append(", lowest SpO2 $o2Min%")
            if (brN > 0) append(", breathing ${brSum / brN}/min")
            if (noiseN > 0) append(", noise ${noiseSum / noiseN} dB")
            if (gN > 0) append(", blood sugar avg ${gSum / gN} mg/dL")
            s.optInt("snoozes").takeIf { it > 0 }?.let { append(", $it snoozes (${s.optLong("snoozeSec") / 60} min)") }
            s.optInt("rating").takeIf { it in 1..5 }?.let { append(", rated $it/5") }
        }
    }

    /** One line of facts per session, newest last, so the request stays small. */
    fun digest(context: Context, now: Long = System.currentTimeMillis()): String {
        val zone = ZoneId.systemDefault()
        val finished = finishedSessions(context)
        val recent = finished.takeLast(NIGHTS)
        val lines = recent.mapIndexed { i, s ->
            // Links for the last few nights only, so the request stays small
            val links = if (i >= recent.size - LINK_NIGHTS) SessionPatterns.links(s) else emptyList()
            line(s) + if (links.isEmpty()) "" else "\n  links: " + links.joinToString("; ")
        }
        val alarm = PhoneAlarmSync.phoneAlarm(context)?.let { "%02d:%02d".format(it.first, it.second) } ?: "none"
        val window = PhoneAlarmSync.smartWindowMinutes(context)?.let { "$it min" } ?: "unknown"
        val snooze = PhoneAlarmSync.snoozeMinutes(context)?.let { if (it == 0) "off" else "$it min" } ?: "unknown"
        val today = Instant.ofEpochMilli(now).atZone(zone)
        return buildString {
            appendLine("Now: ${today.toLocalDate()} (${today.dayOfWeek}) ${today.toLocalTime().withSecond(0).withNano(0)}")
            appendLine("Current alarm: $alarm, smart wake window: $window, snooze: $snooze")
            appendLine(if (lines.isEmpty()) "No finished sessions yet." else "Latest sessions, oldest first:")
            lines.forEach { appendLine(it) }
        }
    }

    /** Asks the chosen provider for [CoachAdvice], blocking; run it off the main thread. Throws [CoachException] with a message for the user. */
    fun ask(context: Context): Pair<String, CoachAdvice> {
        val digest = digest(context)
        if (digest.contains("No finished sessions yet.")) throw CoachException(context.getString(R.string.coach_no_data))
        val text = complete(context, SYSTEM, digest, json = true)
        return text to (runCatching { CoachAdvice.parse(text) }.getOrNull() ?: throw CoachException(context.getString(R.string.coach_unreadable)))
    }

    /** A short written summary of one finished session, set against the nights before it. */
    fun summarizeSession(context: Context, session: JSONObject): String {
        val earlier = finishedSessions(context).filter { it.optLong("start") < session.optLong("start") }.takeLast(7)
        val user = buildString {
            appendLine("This session:")
            appendLine(line(session))
            val links = SessionPatterns.links(session)
            appendLine()
            appendLine(if (links.isEmpty()) "Links: too little data to tell." else "Links between its graphs:")
            links.forEach { appendLine("- $it") }
            appendLine()
            appendLine("Timeline (15 min):")
            SessionPatterns.timeline(session).forEach { appendLine(it) }
            if (earlier.isNotEmpty()) {
                appendLine()
                appendLine("The sessions before it, oldest first:")
                earlier.forEach { appendLine(line(it)) }
            }
        }
        return complete(context, SESSION_SYSTEM, user, json = false).trim()
    }

    private fun complete(context: Context, system: String, user: String, json: Boolean): String {
        val provider = CoachPrefs.provider(context)
        val key = CoachPrefs.apiKey(context, provider) ?: throw CoachException(context.getString(R.string.coach_no_key))
        val text = when (provider) {
            CoachProvider.CLAUDE -> askClaude(context, key, system, user)
            CoachProvider.GEMINI -> askGemini(context, key, system, user, json)
        }
        if (text.isBlank()) throw CoachException(context.getString(R.string.coach_empty))
        return text
    }

    // Both providers are one POST each, so the app carries no SDK for either
    private class HttpReply(val code: Int, val body: String)

    private fun postJson(context: Context, url: String, headers: Map<String, String>, body: JSONObject): HttpReply {
        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 120_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = connection.responseCode
            val reply = (if (code in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return HttpReply(code, reply)
        } catch (e: java.io.IOException) {
            throw CoachException(context.getString(R.string.coach_failed, e.message ?: e.javaClass.simpleName))
        } finally {
            connection.disconnect()
        }
    }

    /** The message a provider's error body carries ({"error": {"message": ...}}), or the HTTP code. */
    private fun errorText(reply: HttpReply) =
        runCatching { JSONObject(reply.body).getJSONObject("error").getString("message") }.getOrDefault("HTTP ${reply.code}")

    private fun askClaude(context: Context, key: String, system: String, digest: String): String {
        val body = JSONObject()
            .put("model", CLAUDE_MODEL)
            .put("max_tokens", 8000) // the model's own thinking counts against this
            .put("system", system)
            .put("output_config", JSONObject().put("effort", "medium"))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", digest)))
        val reply = postJson(context, "https://api.anthropic.com/v1/messages", mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01"), body)
        when {
            reply.code == 401 || reply.code == 403 -> throw CoachException(context.getString(R.string.coach_bad_key))
            reply.code == 429 -> throw CoachException(context.getString(R.string.coach_rate_limited))
            reply.code !in 200..299 -> throw CoachException(context.getString(R.string.coach_failed, errorText(reply)))
        }
        val json = JSONObject(reply.body)
        if (json.optString("stop_reason") == "refusal") throw CoachException(context.getString(R.string.coach_failed, "declined"))
        val blocks = json.optJSONArray("content") ?: return ""
        return (0 until blocks.length()).map { blocks.getJSONObject(it) }.filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
    }

    // Gemini answers JSON when asked to
    private fun askGemini(context: Context, key: String, system: String, digest: String, json: Boolean): String {
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", digest)))))
            .put("generationConfig", JSONObject().apply { if (json) put("responseMimeType", "application/json"); put("maxOutputTokens", 8000) })
        val reply = postJson(context, "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_MODEL:generateContent", mapOf("x-goog-api-key" to key), body)
        when {
            reply.code == 429 -> throw CoachException(context.getString(R.string.coach_rate_limited))
            reply.code == 401 || reply.code == 403 || (reply.code == 400 && reply.body.contains("API key")) ->
                throw CoachException(context.getString(R.string.coach_bad_key))
            reply.code !in 200..299 -> throw CoachException(context.getString(R.string.coach_failed, errorText(reply)))
        }
        val parts = JSONObject(reply.body).optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
        return parts?.let { p -> (0 until p.length()).joinToString("") { p.getJSONObject(it).optString("text") } } ?: ""
    }
}

/** The written summary of each session, kept by the session's start time. */
object SessionSummaries {
    private const val MAX = 60

    private fun file(context: Context) = java.io.File(context.filesDir, "coach_summaries.json")

    @Synchronized
    private fun all(context: Context): JSONObject =
        runCatching { JSONObject(file(context).readText()) }.getOrDefault(JSONObject())

    /** The summary of the session that started at [start] as (text, when it was written), or null. */
    fun get(context: Context, start: Long): Pair<String, Long>? =
        all(context).optJSONObject(start.toString())?.let { it.optString("text") to it.optLong("at") }

    @Synchronized
    fun put(context: Context, start: Long, text: String, at: Long = System.currentTimeMillis()) {
        val json = all(context)
        json.put(start.toString(), JSONObject().put("text", text).put("at", at))
        // Only the newest are kept
        json.keys().asSequence().map { it.toLong() }.sortedDescending().drop(MAX).forEach { json.remove(it.toString()) }
        val tmp = java.io.File(context.filesDir, "coach_summaries.json.tmp")
        tmp.writeText(json.toString())
        tmp.renameTo(file(context))
    }
}

object AutoSummary {
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Whether finished sessions are summarized on their own: switched on, with a key for the chosen provider. */
    fun active(context: Context) = CoachPrefs.isEnabled(context) && CoachPrefs.autoSummary(context) && CoachPrefs.apiKey(context) != null

    /**
     * Tracking just stopped: once the watch has pushed the finished session (it can take a few minutes),
     * summarize it, unless it has a summary already. Gives up quietly after a few tries.
     */
    fun onTrackingStopped(context: Context, stoppedAt: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        if (!active(app) || !busy.compareAndSet(false, true)) return
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                for (wait in listOf(45_000L, 90_000L, 180_000L)) {
                    kotlinx.coroutines.delay(wait)
                    val session = SleepCoach.finishedSessions(app).lastOrNull { it.optLong("end") >= stoppedAt - 10 * 60_000 } ?: continue
                    if (SessionSummaries.get(app, session.optLong("start")) == null) summarize(app, session)
                    return@launch
                }
            } finally {
                busy.set(false)
            }
        }
    }

    /** Summarizes [session] and keeps the text; false (and a log line) if it could not. */
    fun summarize(context: Context, session: JSONObject): Boolean = try {
        SessionSummaries.put(context, session.optLong("start"), SleepCoach.summarizeSession(context, session))
        true
    } catch (e: Exception) {
        android.util.Log.w("AutoSummary", "no summary: ${e.message}")
        false
    }
}

class CoachException(message: String) : Exception(message)
