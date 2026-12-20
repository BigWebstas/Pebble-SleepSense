package net.webstas.sleepsense

import android.content.Context
import androidx.core.content.edit
import java.time.Instant
import java.time.ZoneId

/**
 * What the home-screen widget shows, fed by the watchapp's phone-side JavaScript: it reports
 * whether the watch is tracking with every minute check-in (and right away when that changes), so
 * "no check-in lately" means the watch app is closed.
 */
object WidgetState {
    private const val PREFS = "widget_state"
    private const val ALIVE_MS = 150_000L      // check-ins come every 60 s
    private const val STARTING_MS = 60_000L    // how long "Starting..." is shown after a tap
    private const val LINK_LOST_SEC = 180L     // a tracking watch sends every minute

    /**
     * True while the bridge can't listen on its port because another app already does. Held in
     * memory: the service and the screens share one process, and it is false again after a restart.
     */
    @Volatile var bridgeBlocked = false

    fun note(context: Context, tracking: Boolean, since: Long, now: Long = System.currentTimeMillis()) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean("tracking", tracking)
            putLong("since", since)
            putLong("seen", now)
            if (tracking) remove("starting")
        }
    }

    /** How long the watch itself had been silent at the last check-in (seconds), as the watchapp's JS saw it. */
    fun noteHeard(context: Context, seconds: Long?) {
        prefs(context).edit { putLong("heard", seconds ?: 0) }
    }

    /** True when the watch app checks in but the watch has not been heard for minutes: the Bluetooth link is down. */
    fun watchOutOfReach(context: Context, now: Long = System.currentTimeMillis()) =
        watchAppOpen(context, now) && prefs(context).getLong("heard", 0) > LINK_LOST_SEC

    /** When the watchapp's JS last checked in (0 if never). */
    fun seen(context: Context) = prefs(context).getLong("seen", 0)

    fun markStarting(context: Context, now: Long = System.currentTimeMillis()) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putLong("starting", now) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** When the watch started tracking, as it last reported (0 if never). */
    fun since(context: Context) = prefs(context).getLong("since", 0)

    fun watchAppOpen(context: Context, now: Long = System.currentTimeMillis()) =
        now - prefs(context).getLong("seen", 0) < ALIVE_MS

    /** Whether the watch last said it was tracking, even if it has not checked in since (the watch app may be closed). */
    fun lastReportedTracking(context: Context) = prefs(context).getBoolean("tracking", false)

    fun tracking(context: Context, now: Long = System.currentTimeMillis()) =
        watchAppOpen(context, now) && prefs(context).getBoolean("tracking", false)

    /** True shortly after a start request: a check-in that still says "not tracking" means it was lost. */
    fun startRequestedRecently(context: Context, now: Long = System.currentTimeMillis()) =
        now - prefs(context).getLong("starting", 0) < 45_000L

    private fun starting(context: Context, now: Long) = now - prefs(context).getLong("starting", 0) < STARTING_MS

    private fun clock(millis: Long) =
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalTime().let { "%02d:%02d".format(it.hour, it.minute) }

    /** The two lines the widget shows. */
    fun lines(context: Context, now: Long = System.currentTimeMillis()): Pair<String, String> {
        val alarm = if (!PhoneAlarmSync.isAlarmEnabled(context)) "Alarm off"
        else PhoneAlarmSync.phoneAlarm(context)?.let { "Alarm %02d:%02d".format(it.first, it.second) } ?: "No alarm"
        val since = prefs(context).getLong("since", 0)
        return when {
            // No check-in can arrive then, which would otherwise read as "Watch app closed"
            bridgeBlocked -> "Another app uses port $ALARM_BRIDGE_PORT" to "It blocks the watch link"
            tracking(context, now) && watchOutOfReach(context, now) -> "Tracking, watch out of reach" to alarm
            tracking(context, now) -> ("Tracking sleep" + if (since > 0) " since ${clock(since)}" else "") to alarm
            starting(context, now) -> "Starting..." to alarm
            watchAppOpen(context, now) -> "Not tracking" to alarm
            else -> "Watch app closed" to alarm
        }
    }
}

/** A "start" or "stop tracking" request from the phone, handed to the watchapp's JS when it asks. */
object Commands {
    private val lock = Object()
    private var pending: String? = null
    private var syncAfter = false // an alarm sync that a newer command would otherwise have replaced
    private var breathing: Int? = null
    private var newestPoll = 0

    /** What a poll collects: a command ("none" if there is only a rate) and a breathing rate, if one is waiting. */
    class Update(val command: String, val breathing: Int?)

    fun queueStart() = queue("start")

    fun queueStop() = queue("stop")

    fun queueSync() = queue("sync")

    fun queueChestStart() = queue("chest-start")

    fun queueChestStop() = queue("chest-stop")

    /** The breathing rate (0 for none) goes to the watch next to any command; a newer one replaces an older. */
    fun queueBreathing(rate: Int) = synchronized(lock) {
        breathing = rate
        lock.notifyAll()
    }

    private fun queue(command: String) = synchronized(lock) {
        // A newer request replaces an older one, but not an alarm sync: a nap queues one and then starts tracking
        if (command == "sync") { if (pending == null) pending = command else if (pending != "sync") syncAfter = true }
        else {
            if (pending == "sync") syncAfter = true
            pending = command
        }
        lock.notifyAll()
    }

    /**
     * Holds the caller up to [timeoutMs] until a command or a breathing rate is queued and returns what is waiting
     * (command "none" if nothing). Only the newest poll can take them: an older one (its client gone, e.g. the
     * watch app closed) gives up as soon as a newer poll arrives, so it can't swallow a command.
     */
    fun await(timeoutMs: Long): Update = synchronized(lock) {
        val mine = ++newestPoll
        lock.notifyAll()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (pending == null && breathing == null) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0 || newestPoll != mine) return Update("none", null)
            lock.wait(left)
        }
        if (newestPoll != mine) return Update("none", null)
        val update = Update(pending ?: "none", breathing)
        pending = if (syncAfter && update.command != "sync") "sync" else null
        syncAfter = false
        breathing = null
        update
    }
}
