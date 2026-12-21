package net.webstas.sleepsense

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

private const val TAG = "AlarmBridgeService"
const val ALARM_BRIDGE_PORT = 8765
private const val BIND_RETRY_MS = 5_000L
private const val COMMAND_HOLD_MS = 8_000L
private const val MAX_BODY = 5 * 1024 * 1024 // a month of history is ~150 KB

/**
 * Serves the phone's next alarm to the SleepSense watchapp's phone-side JavaScript, which runs
 * inside the Pebble app and can reach 127.0.0.1 but not Android APIs. Bound to the loopback
 * address only, so nothing off the phone can connect. Kept running as a quiet foreground service.
 */
class AlarmBridgeService : Service() {
    private var server: ServerSocket? = null
    @Volatile private var stopped = false
    private val monitor by lazy { NoiseMonitor(applicationContext) }
    private val oximeter by lazy { OximeterMonitor(applicationContext) }

    // The service is always running, so it sees every change to the next alarm as it happens
    private val alarmChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            PhoneAlarmSync.noteAlarmChanged(context)
            SleepWidgetProvider.refreshAll(context)
            Log.i(TAG, "next alarm changed")
        }
    }

    // Local webhook (Pebble Index 01, Tasker, ...): /toggle starts tracking or stops the running one
    private val webhook = WebhookServer(token = { WebhookPrefs.token(this) }, handle = ::handleWebhook)
    private val webhookPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> syncWebhookServer() }

    private fun handleWebhook(method: String, path: String): WebhookServer.Response {
        // A watch app that has gone quiet still counts as tracking if that is what it last said: a toggle then
        // stops it (opening the watch app so it can hear that) instead of starting a session that already runs
        val tracking = WidgetState.tracking(this) || WidgetState.lastReportedTracking(this)
        val nowTracking = when (path) {
            "/status" -> tracking
            "/start" -> true.also { if (!tracking) TrackingControl.start(this) }
            "/stop" -> false.also { if (tracking) TrackingControl.stop(this) }
            "/toggle" -> !tracking.also { if (it) TrackingControl.stop(this) else TrackingControl.start(this) }
            else -> return WebhookServer.Response(404, """{"error":"not found"}""")
        }
        Log.i(TAG, "webhook $path: watch was tracking=$tracking, now $nowTracking")
        return WebhookServer.Response(200, """{"tracking":$nowTracking}""")
    }

    /** Runs the webhook server exactly while the setting is on; called at startup and on every change. */
    private fun syncWebhookServer() {
        if (WebhookPrefs.isEnabled(this)) webhook.start(WEBHOOK_PORT) else webhook.stop()
    }

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel("bridge", "Alarm bridge", NotificationManager.IMPORTANCE_MIN)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        ContextCompat.registerReceiver(
            this, alarmChanged, IntentFilter(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // Blood sugar from xDrip+'s web server (does nothing while the import is off)
        thread(name = "xdrip", isDaemon = true) {
            while (!stopped) {
                XdripClient.fetch(this)
                Thread.sleep(XdripClient.POLL_MS)
            }
        }

        // Reopens the watch app when it goes quiet in the middle of a night
        thread(name = "watch-watchdog", isDaemon = true) {
            while (!stopped) {
                Thread.sleep(WatchWatchdog.TICK_MS)
                runCatching { WatchWatchdog.check(this) }.onFailure { Log.w(TAG, "watchdog: $it") }
            }
        }

        HomeAssistant.start(this)
        syncWebhookServer()
        WebhookPrefs.registerListener(this, webhookPrefsListener)

        thread(name = "alarm-bridge", isDaemon = true) {
            // Another app can hold the port (the watchapp's JS would then talk to it instead): keep trying,
            // so the bridge comes up by itself once the port is free, and say so on screen meanwhile
            while (!stopped) {
                try {
                    val s = ServerSocket(ALARM_BRIDGE_PORT, 8, InetAddress.getByName("127.0.0.1"))
                    server = s
                    setBridgeBlocked(false)
                    while (!s.isClosed) {
                        val client = s.accept()
                        thread(isDaemon = true) { handle(client) }
                    }
                } catch (e: Exception) {
                    if (stopped) break
                    Log.w(TAG, "bridge stopped: $e")
                    if (e is BindException) setBridgeBlocked(true)
                }
                Thread.sleep(BIND_RETRY_MS)
            }
        }
    }

    // Plain HTTP on loopback: GET /alarm -> next alarm JSON; POST /sessions -> store the history.
    private fun handle(client: Socket) = client.use {
        client.soTimeout = 5000
        val input = client.getInputStream().buffered()
        val request = readLine(input)
        var contentLength = 0
        while (true) {
            val header = readLine(input)
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }

        val (status, body) = when {
            request.startsWith("GET /command") -> {
                WatchPresence.pollStarted(this)
                val update = try {
                    // Under 10 s: the Pebble app drops a request it has waited on that long, and the JS then waits 15 s
                    // before asking again, which left commands unheard for up to 15 s at a time
                    Commands.await(COMMAND_HOLD_MS) { hungUp(client, input) }
                } finally {
                    WatchPresence.pollEnded(this)
                }
                val breathing = update.breathing?.let { ""","breathing":$it""" } ?: ""
                "200 OK" to """{"cmd":"${update.command}"$breathing}"""
            }
            request.startsWith("GET /alarm") -> {
                PhoneAlarmSync.noteRequest(this)
                Regex("alarm=(\\d)").find(request)?.let { PhoneAlarmSync.alarmEnabledOnWatch(this, it.groupValues[1] == "1") }
                Regex("window=(\\d+)").find(request)?.groupValues?.get(1)?.toIntOrNull()?.let { PhoneAlarmSync.setSmartWindowMinutes(this, it) }
                Regex("alarm_time=(\\d+)").find(request)?.groupValues?.get(1)?.toIntOrNull()
                    ?.let { PhoneAlarmSync.alarmTimeOnWatch(this, it / 60, it % 60) }
                // The watchapp's JS checks in every minute and says whether the watch is tracking
                val tracking = Regex("tracking=(\\d)").find(request)?.groupValues?.get(1)
                if (tracking != null) {
                    val since = Regex("since=(\\d+)").find(request)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    val stage = Regex("stage=(\\d+)").find(request)?.groupValues?.get(1)?.toIntOrNull()
                    val hr = Regex("hr=(\\d+)").find(request)?.groupValues?.get(1)?.toIntOrNull()
                    noteLive(request, "vmc", LiveReadings.Stream.MOVEMENT)
                    noteLive(request, "light", LiveReadings.Stream.LIGHT)
                    noteLive(request, "sound", LiveReadings.Stream.SOUND)
                    LiveReadings.note(LiveReadings.Stream.STAGE, stage)
                    if (hr != null) LiveReadings.note(LiveReadings.Stream.HEART_RATE, hr)
                    val duration = Regex("duration=(\\d+)").find(request)?.groupValues?.get(1)?.toIntOrNull()
                    val isTracking = tracking == "1"
                    if (isTracking && ChestCapture.needsRestart(this)) Commands.queueChestStart()
                    val wasTracking = WidgetState.tracking(this)
                    val heard = Regex("heard=(\\d+)").find(request)?.groupValues?.get(1)?.toLongOrNull()
                    if (heard != null && heard > 180 && isTracking) Log.w(TAG, "watch not heard for $heard s (Bluetooth link down?)")
                    WidgetState.noteHeard(this, heard)
                    WidgetState.noteFocus(this, Regex("focus=(\\d)").find(request)?.groupValues?.get(1)?.let { it == "1" })
                    WidgetState.note(this, isTracking, since)
                    if (isTracking && !wasTracking) {
                        onTrackingStarted()
                    } else if (!isTracking && wasTracking) {
                        onTrackingStopped()
                    }
                    // Asked to start but the watch checks in still idle (e.g. its app had just been
                    // restarted and the command was lost): ask again
                    if (tracking == "0" && WidgetState.startRequestedRecently(this)) {
                        Commands.queueStart()
                    } else {
                        HomeAssistant.publishState(isTracking, stage, hr, duration)
                    }
                    SleepRecorder.onWatchUpdate(this, isTracking, stage, hr)
                    trackingSince = if (isTracking) since.takeIf { it > 0 } ?: System.currentTimeMillis() else 0L
                    trackingStage = stage
                    trackingHr = hr
                    refreshNotification()
                    if (isTracking) CoroutineScope(Dispatchers.IO).launch { SleepRecorder.flushLive(this@AlarmBridgeService) }
                    val quiet = Regex("quiet=(\\d)").find(request)?.groupValues?.get(1)?.let { it == "1" }
                    val ratingPending = Regex("rating=(\\d)").find(request)?.groupValues?.get(1)?.let { it == "1" }
                    BedtimeMode.onTracking(this, isTracking, quiet, ratingPending)
                    if (!isTracking && wasTracking) {
                        CoroutineScope(Dispatchers.IO).launch {
                            val left = SleepRecorder.flush(this@AlarmBridgeService)
                            Log.i(TAG, "Session ended; $left queued for Health Connect")
                        }
                    }
                }
                SleepWidgetProvider.refreshAll(this)
                "200 OK" to PhoneAlarmSync.json(this)
            }
            request.startsWith("GET /noise/start") -> "200 OK" to noiseStart()
            request.startsWith("GET /noise/stop") -> "200 OK" to noiseStop()
            request.startsWith("GET /noise") -> "200 OK" to noiseStatus()
            request.startsWith("POST /chest") && contentLength in 1..MAX_BODY -> {
                val hex = String(readBody(input, contentLength), Charsets.US_ASCII)
                ChestCapture.addChunk(this, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
                "200 OK" to """{"ok":true}"""
            }
            request.startsWith("POST /sessions") && contentLength in 1..MAX_BODY -> {
                val bytes = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(bytes, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                if (read == contentLength) {
                    SessionStore.save(this, String(bytes, Charsets.UTF_8))
                    SessionStore.latestRatedNight(this)?.let { BedtimeMode.onNightRated(this, it.optLong("end")) }
                    HomeAssistant.publishRating(this) // a rating given on the watch arrives with the history
                    HomeAssistant.publishSleepDuration(this) // and a night that just ended counts towards today
                    "200 OK" to """{"ok":true,"bytes":$read}"""
                } else {
                    "400 Bad Request" to "incomplete body"
                }
            }
            else -> "404 Not Found" to "not found"
        }
        Log.i(TAG, "$request -> $status")
        try {
            client.getOutputStream().write(
                ("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\n" +
                    "Connection: close\r\n\r\n$body").toByteArray(),
            )
        } catch (e: java.io.IOException) {
            // The caller went away: a command it was handed must not be lost
            if (body.contains("\"start\"")) Commands.queueStart()
            if (body.contains("\"stop\"")) Commands.queueStop()
            if (body.contains("chest-start")) Commands.queueChestStart()
            if (body.contains("chest-stop")) Commands.queueChestStop()
        }
    }

    // True once the other end has closed the connection (its watch app closed): a read then gives end of stream
    private fun hungUp(client: Socket, input: java.io.InputStream): Boolean {
        val before = client.soTimeout
        return try {
            client.soTimeout = 1
            val b = input.read()
            if (b < 0) Log.i(TAG, "command poll: end of stream")
            b < 0
        } catch (e: java.net.SocketTimeoutException) {
            false
        } catch (e: java.io.IOException) {
            Log.i(TAG, "command poll: $e")
            true
        } finally {
            runCatching { client.soTimeout = before }
        }
    }

    private fun readBody(input: java.io.InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(bytes, read, length - read)
            if (n < 0) break
            read += n
        }
        return bytes.copyOf(read)
    }

    // One header line without its CRLF (bytes read raw so a body is never swallowed by a text reader)
    private fun readLine(input: java.io.InputStream): String {
        val line = java.io.ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) line.write(c)
        }
        return line.toString(Charsets.UTF_8.name())
    }

    // What the notification says: the night being tracked, or what the service is for
    private var listening = false
    private var trackingSince = 0L // millis the tracked night began, 0 when the watch is not tracking
    private var trackingStage: Int? = null
    private var trackingHr: Int? = null

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(this, "bridge").setContentIntent(open).setOngoing(true)
        if (trackingSince > 0) {
            val stage = trackingStage?.let {
                getString(when (it) {
                    1 -> R.string.live_stage_light
                    2 -> R.string.live_stage_deep
                    3 -> R.string.live_stage_rem
                    else -> R.string.live_stage_awake
                })
            }
            val details = listOfNotNull(
                stage,
                trackingHr?.takeIf { it > 0 }?.let { getString(R.string.live_unit_bpm, it) },
                if (listening) "listening for noise" else null,
            )
            return builder.setContentTitle("Tracking sleep")
                .setContentText(details.joinToString(" · ").ifEmpty { "Waiting for the first reading" })
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setUsesChronometer(true) // the time since the night began counts up without more updates
                .setWhen(trackingSince)
                .build()
        }
        return builder
            .setContentTitle(if (listening) "SleepSense is listening for noise" else "SleepSense alarm bridge")
            .setContentText(if (listening) "Recording a clip if the room gets suddenly loud" else "Shares your next phone alarm with the watch app")
            .setSmallIcon(if (listening) android.R.drawable.ic_btn_speak_now else android.R.drawable.ic_lock_idle_alarm)
            .build()
    }

    private fun refreshNotification() =
        getSystemService(NotificationManager::class.java).notify(1, notification())

    // The microphone type is added only while listening, to the service that is already in the foreground
    private fun setListening(on: Boolean) {
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
            (if (on) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        listening = on
        startForeground(1, notification(), types)
    }

    private fun noteLive(request: String, key: String, stream: LiveReadings.Stream) {
        LiveReadings.note(stream, Regex("[?&]$key=(\\d+)").find(request)?.groupValues?.get(1)?.toIntOrNull())
    }

    private fun noiseStart(): String {
        if (!NoiseClips.isEnabled(this)) return """{"ok":false,"error":"noise monitoring is off in the app"}"""
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return """{"ok":false,"error":"microphone permission not granted"}"""
        }
        return try {
            setListening(true)
            monitor.start()
            """{"ok":true}"""
        } catch (e: Exception) {
            Log.w(TAG, "could not start listening: $e")
            setListening(false)
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    private fun noiseStop(): String {
        monitor.stop()
        setListening(false)
        return """{"ok":true}"""
    }

    private fun noiseStatus() =
        """{"listening":${monitor.listening},"db":${monitor.lastDb},"avg":${monitor.avg60},"clips":${NoiseClips.list(this).size}}"""

    private fun onTrackingStarted() {
        Backup.onTracking(this, started = true)
        ChestCapture.onTrackingStarted(this)
        if (OximeterLog.isEnabled(this)) oximeter.start()
        if (WhiteNoisePrefs.isPlayWhileTracking(this)) {
            WhiteNoisePlayer.start(this)
            monitor.resetBaseline()
        }
    }

    private fun onTrackingStopped() {
        Backup.onTracking(this, started = false)
        AutoSummary.onTrackingStopped(this)
        PhoneAlarmSync.endNap(this)
        thread { XdripClient.fetch(this) } // the end of the night, without waiting for the next poll
        oximeter.stop()
        if (WhiteNoisePlayer.isPlaying) {
            WhiteNoisePlayer.stop()
            monitor.resetBaseline()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    private fun setBridgeBlocked(blocked: Boolean) {
        if (WidgetState.bridgeBlocked == blocked) return
        WidgetState.bridgeBlocked = blocked
        SleepWidgetProvider.refreshAll(this)
    }

    override fun onDestroy() {
        stopped = true
        WidgetState.bridgeBlocked = false
        WhiteNoisePlayer.stop()
        monitor.stop()
        oximeter.stop()
        unregisterReceiver(alarmChanged)
        WebhookPrefs.unregisterListener(this, webhookPrefsListener)
        webhook.stop()
        server?.close()
        super.onDestroy()
    }
}
