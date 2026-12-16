package net.webstas.sleepsense

import android.app.AutomaticZenRule
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.service.notification.Condition
import android.util.Log
import androidx.core.content.edit
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.TransmissionResult
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "BedtimeMode"
private const val PREFS = "bedtime_mode"
private const val REOPEN_DELAY_MS = 3_000L
/** The watch's built-in Quiet Time Toggle app. */
private val QUIET_TIME_TOGGLE_UUID: UUID = UUID.fromString("2220d805-cf9a-4e12-92b9-5ca778aff6bb")
private const val KEY_ENABLED = "enabled"
private const val KEY_ACTIVE = "active"
private const val KEY_WATCH_QUIET = "watch_quiet" // Quiet Time is on because of us
private const val KEY_DND_OFF_DUE = "dnd_off_due" // the night ended and Do Not Disturb has yet to go off
private const val KEY_AWAITING_SINCE = "awaiting_rating_since" // when the night ended, 0 = not waiting
/** How long Quiet Time stays on after the night ends, waiting for the star rating. */
private const val RATING_WAIT_MS = 10 * 60_000L
/** A rated night counts as the one just ended if it finished this close to when tracking stopped. */
private const val NIGHT_END_SLACK_MS = 5 * 60_000L
/** Switching Quiet Time off is tried again this often, this many times, while the watch is out of reach. */
private const val FLIP_RETRY_MS = 30_000L
private const val FLIP_ATTEMPTS = 20
private const val KEY_RULE_ID = "rule_id"
private const val KEY_PREVIOUS_FILTER = "previous_filter"

/**
 * Turns on the phone's Bedtime mode and the watch's Quiet Time while the watch tracks sleep, and
 * off again when tracking stops. Bedtime mode needs "Do Not Disturb access". Only undoes what it
 * did itself, so a Quiet Time or Do Not Disturb the user set up another way is left alone.
 * The watch's Quiet Time stays on until the night is rated (or [RATING_WAIT_MS] pass), because
 * switching it replaces the rating screen on the watch.
 */
object BedtimeMode {

    /** The watch's Quiet Time as it last reported it. */
    @Volatile private var lastQuietTime: Boolean? = null

    /** Quiet Time is being switched off right now. */
    @Volatile private var releasing = false

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_ENABLED, enabled) }
    }

    fun hasAccess(context: Context): Boolean = manager(context).isNotificationPolicyAccessGranted

    /**
     * Follows the watch: called with every status update. [quietTime] is the watch's own Quiet Time state, or null
     * if it didn't say. [ratingPending] is whether the end of the night is waiting for a rating on the watch, or
     * null if it didn't say. Switching off is checked on every idle update, so one that failed is made up for.
     */
    @Synchronized
    fun onTracking(context: Context, tracking: Boolean, quietTime: Boolean?, ratingPending: Boolean? = null) {
        val prefs = prefs(context)
        if (quietTime != null) lastQuietTime = quietTime
        if (tracking != prefs.getBoolean(KEY_ACTIVE, false)) {
            prefs.edit { putBoolean(KEY_ACTIVE, tracking) }
            if (tracking) onStarted(context, quietTime) else onEnded(context)
        }
        if (!tracking) switchOff(context, quietTime, ratingPending)
    }

    private fun onStarted(context: Context, quietTime: Boolean?) {
        val prefs = prefs(context)
        // A new night: whatever was still to be switched off stays on
        prefs.edit { putLong(KEY_AWAITING_SINCE, 0); putBoolean(KEY_DND_OFF_DUE, false) }
        if (!isEnabled(context)) return
        if (hasAccess(context)) applySafely(context, true)
        // The watch can only flip Quiet Time, so only flip it when it isn't already on
        if (quietTime == false) {
            prefs.edit { putBoolean(KEY_WATCH_QUIET, true) }
            val app = context.applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                if (flipWatchQuietTime(app, reopenSleepSense = true) == Flip.DONE) lastQuietTime = null
            }
        }
    }

    private fun onEnded(context: Context) {
        val prefs = prefs(context)
        prefs.edit { putBoolean(KEY_DND_OFF_DUE, true) }
        if (!prefs.getBoolean(KEY_WATCH_QUIET, false)) return
        val since = System.currentTimeMillis()
        prefs.edit { putLong(KEY_AWAITING_SINCE, since) }
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            delay(RATING_WAIT_MS)
            if (prefs(app).getLong(KEY_AWAITING_SINCE, 0) == since) {
                Log.i(TAG, "no rating after ${RATING_WAIT_MS / 60_000} min, quiet time off")
                release(app)
            }
        }
    }

    /** Not tracking: switches off what is due and still on. */
    private fun switchOff(context: Context, quietTime: Boolean?, ratingPending: Boolean?) {
        val prefs = prefs(context)
        if (prefs.getBoolean(KEY_DND_OFF_DUE, false) && (!hasAccess(context) || applySafely(context, false))) {
            prefs.edit { putBoolean(KEY_DND_OFF_DUE, false) }
        }
        if (!prefs.getBoolean(KEY_WATCH_QUIET, false) || releasing) return
        val since = prefs.getLong(KEY_AWAITING_SINCE, 0)
        when {
            // Released before, but the watch may not have taken it: go by what it says now
            since == 0L -> if (quietTime != null) release(context)
            // Rated, left unrated, or stopped from the phone: there is no rating screen to protect
            ratingPending == false -> {
                Log.i(TAG, "no rating to wait for, quiet time off")
                release(context)
            }
            System.currentTimeMillis() - since >= RATING_WAIT_MS -> release(context)
        }
    }

    /**
     * A rated night has reached the phone. It only counts when it is the one that just ended: the
     * newest finished night can also be an earlier, already rated one.
     */
    @Synchronized
    fun onNightRated(context: Context, nightEnd: Long) {
        val since = prefs(context).getLong(KEY_AWAITING_SINCE, 0)
        if (since == 0L || nightEnd < since - NIGHT_END_SLACK_MS) return
        Log.i(TAG, "night rated, quiet time off")
        release(context)
    }

    /**
     * Quiet Time can go off. It is remembered as ours until the watch has taken the flip: forgotten sooner, a
     * failed one would leave it on for good, as the next night would take it for the user's own.
     */
    @Synchronized
    private fun release(context: Context) {
        if (releasing) return
        val app = context.applicationContext
        val prefs = prefs(app)
        prefs.edit { putLong(KEY_AWAITING_SINCE, 0) }
        if (lastQuietTime == false) {
            prefs.edit { putBoolean(KEY_WATCH_QUIET, false) }
            return
        }
        releasing = true
        CoroutineScope(Dispatchers.IO).launch {
            try {
                for (attempt in 1..FLIP_ATTEMPTS) {
                    if (prefs.getBoolean(KEY_ACTIVE, false)) break // a new night began: it stays on
                    val flip = flipWatchQuietTime(app, reopenSleepSense = false)
                    if (flip == Flip.DONE) {
                        lastQuietTime = null
                        prefs.edit { putBoolean(KEY_WATCH_QUIET, false) }
                    }
                    // Unsure: another flip could turn it back on, so wait for the watch's next update
                    if (flip != Flip.NOT_REACHED) break
                    delay(FLIP_RETRY_MS)
                }
            } finally {
                releasing = false
            }
        }
    }

    private enum class Flip { DONE, NOT_REACHED, UNSURE }

    /**
     * There is no way to set Quiet Time, only to flip it by launching the built-in Quiet Time
     * Toggle app. That replaces SleepSense on the watch, so while tracking it is opened again
     * (it resumes the running night).
     */
    private suspend fun flipWatchQuietTime(context: Context, reopenSleepSense: Boolean): Flip {
        var sender: DefaultPebbleSender? = null
        try {
            sender = DefaultPebbleSender(context)
            val results = sender.startAppOnTheWatch(QUIET_TIME_TOGGLE_UUID, null)
            Log.i(TAG, "toggle quiet time -> $results")
            if (reopenSleepSense) {
                delay(REOPEN_DELAY_MS)
                sender.startAppOnTheWatch(WatchProtocol.APP_UUID, null)
            }
            val outcomes = results?.values.orEmpty()
            return when {
                outcomes.any { it == TransmissionResult.Success } -> Flip.DONE
                outcomes.all { it == TransmissionResult.FailedWatchNotConnected } -> Flip.NOT_REACHED // or no watch at all
                else -> Flip.UNSURE
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not toggle quiet time: $e")
            return Flip.UNSURE
        } finally {
            runCatching { sender?.close() }
        }
    }

    /** Never lets a Do Not Disturb failure take the bridge service down. Returns whether it worked. */
    private fun applySafely(context: Context, on: Boolean): Boolean = try {
        apply(context, on)
        Log.i(TAG, "bedtime mode ${if (on) "on" else "off"}")
        true
    } catch (e: Exception) {
        Log.w(TAG, "could not turn bedtime mode ${if (on) "on" else "off"}: $e")
        false
    }

    private fun apply(context: Context, on: Boolean) {
        val nm = manager(context)
        val prefs = prefs(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val id = prefs.getString(KEY_RULE_ID, null)?.takeIf { nm.getAutomaticZenRule(it) != null }
                ?: nm.addAutomaticZenRule(bedtimeRule(context)).also { prefs.edit { putString(KEY_RULE_ID, it) } }
            val state = if (on) Condition.STATE_TRUE else Condition.STATE_FALSE
            nm.setAutomaticZenRuleState(id, Condition(RULE_CONDITION, "", state))
        } else if (on) {
            prefs.edit { putInt(KEY_PREVIOUS_FILTER, nm.currentInterruptionFilter) }
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        } else {
            nm.setInterruptionFilter(
                prefs.getInt(KEY_PREVIOUS_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL),
            )
        }
    }

    // Android reserves its own TYPE_BEDTIME rule for the Wellbeing app, so this is a rule of our own
    // (alarms only, like Bedtime mode) that shows up in Do Not Disturb as "SleepSense"
    private fun bedtimeRule(context: Context) = AutomaticZenRule(
        context.getString(R.string.app_name),
        null,
        ComponentName(context, MainActivity::class.java),
        RULE_CONDITION,
        null,
        NotificationManager.INTERRUPTION_FILTER_ALARMS,
        true,
    )

    private val RULE_CONDITION: Uri = Uri.parse("sleepsense://bedtime")

    private fun manager(context: Context) =
        context.getSystemService(NotificationManager::class.java)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
