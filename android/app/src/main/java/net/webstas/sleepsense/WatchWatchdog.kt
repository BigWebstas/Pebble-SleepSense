package net.webstas.sleepsense

import android.content.Context
import android.util.Log

private const val TAG = "WatchWatchdog"

/**
 * Brings the watch app back when it goes quiet in the middle of a night. The watch relaunches its own app a few
 * minutes after it closes, but that does not help when the Pebble app has stopped the watchapp's JavaScript,
 * which is what checks in here. So once the last word was "tracking" and nothing has come for a while, the
 * Pebble app is asked to open SleepSense on the watch, then again less and less often, until it checks in.
 */
object WatchWatchdog {
    const val TICK_MS = 60_000L
    private const val FIRST_MS = 5 * 60_000L      // the watch's own relaunch comes 2 to 5 minutes after the app closes
    private const val MAX_GAP_MS = 30 * 60_000L
    private const val GIVE_UP_MS = 12 * 3600_000L // a night long gone: the last report was stale, not a dropout

    private var quietSince = 0L // the check-in this round of retries is about
    private var nextAt = 0L
    private var gap = FIRST_MS

    @Synchronized
    fun check(context: Context, now: Long = System.currentTimeMillis()) {
        val seen = WidgetState.seen(context)
        val quiet = now - seen
        if (!WidgetState.lastReportedTracking(context) || quiet < FIRST_MS || quiet > GIVE_UP_MS) return
        if (seen != quietSince) {
            quietSince = seen
            gap = FIRST_MS
            nextAt = 0
        }
        if (now < nextAt) return
        Log.i(TAG, "watch app quiet for ${quiet / 60_000} min while tracking, asking the Pebble app to open it")
        TrackingControl.openWatchApp(context) {}
        nextAt = now + gap
        gap = minOf(gap * 2, MAX_GAP_MS)
    }
}
