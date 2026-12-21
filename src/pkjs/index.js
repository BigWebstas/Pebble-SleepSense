// PebbleKit JS Companion for SleepSense
var sleepHistory = require("./lib/history");
var configPage = require("./lib/config-page");
var phoneAlarm = require("./lib/phone-alarm");
var sessionPush = require("./lib/session-push");
var noiseBridge = require("./lib/noise-bridge");

var APP_VERSION = "1.0.0"; // keep in step with package.json

// Messages to the watch go through one queue: the watch takes one at a time, so two sent together
// (e.g. the startup settings and a "start tracking" command right after the app launches) would
// collide and one would be lost. A failed message is tried again, less often each time. Readings that a
// newer one soon replaces (room noise, breathing rate) give up after a few tries; anything else (commands,
// settings) is kept for up to 10 minutes, so it gets through once the watch is back in reach. Any
// message from the watch means it is reachable again, so the queue is tried at once.
var outbox = [];
var outboxBusy = false;
var outboxTimer = null;
var OUTBOX_KEEP_MS = 10 * 60000;
var lastHeardFromWatch = 0; // when the watch last sent anything (ms)
var watchFocused = true; // the watch app is in front (false: a notification or menu covers it)

function shortLived(dict) {
  return dict.PHONE_SOUND_SAMPLE !== undefined || dict.BREATHING_RATE !== undefined;
}

function sendToWatch(dict, onOk, onFail) {
  outbox.push({ dict: dict, onOk: onOk, onFail: onFail, tries: 0, queued: Date.now() });
  pumpOutbox();
}

function pumpOutbox() {
  if (outboxTimer) {
    clearTimeout(outboxTimer);
    outboxTimer = null;
  }
  if (outboxBusy || !outbox.length) return;
  outboxBusy = true;
  var item = outbox[0];
  Pebble.sendAppMessage(item.dict, function() {
    outbox.shift();
    outboxBusy = false;
    if (item.onOk) item.onOk();
    pumpOutbox();
  }, function(err) {
    outboxBusy = false;
    item.tries++;
    var expired = shortLived(item.dict) || Date.now() - item.queued > OUTBOX_KEEP_MS;
    if (item.tries >= 5 && expired) {
      outbox.shift();
      if (item.onFail) item.onFail(err);
      outboxTimer = setTimeout(pumpOutbox, 1500);
      return;
    }
    outboxTimer = setTimeout(pumpOutbox, Math.min(1500 * Math.pow(2, item.tries - 1), 30000));
  });
}

// Drops queued (not in-flight) messages that `match`, e.g. a command a newer one overrides
function dropQueued(match) {
  outbox = outbox.filter(function(item, i) {
    return (i === 0 && outboxBusy) || !match(item.dict);
  });
}

function isTrackingCommand(dict) {
  return dict.COMMAND_START_TRACKING !== undefined || dict.COMMAND_STOP_TRACKING !== undefined;
}

// Minutes the watch sends late, after a dropout: session start and end (s), then 11 bytes a minute
function readBackfill(bytes) {
  function u32(i) { return ((bytes[i] & 0xff) | ((bytes[i + 1] & 0xff) << 8) | ((bytes[i + 2] & 0xff) << 16)) + (bytes[i + 3] & 0xff) * 16777216; }
  var minutes = [];
  for (var i = 8; i + 11 <= bytes.length; i += 11) {
    minutes.push({
      t: u32(i) * 1000,
      s: bytes[i + 4] & 0xff,
      l: bytes[i + 5] & 0xff,
      hr: bytes[i + 6] & 0xff,
      br: bytes[i + 7] & 0xff,
      m: (bytes[i + 8] & 0xff) | ((bytes[i + 9] & 0xff) << 8),
      n: bytes[i + 10] & 0xff
    });
  }
  return { start: u32(0), end: u32(4), minutes: minutes };
}

// The catch-up comes in several messages: push the history once, shortly after the last
var backfillPushTimer = null;
function pushAfterBackfill() {
  if (backfillPushTimer) clearTimeout(backfillPushTimer);
  backfillPushTimer = setTimeout(function() {
    backfillPushTimer = null;
    lastPush = 0;
    pushHistory(true);
  }, 5000);
}

var soundInterval = null;
var isTracking = false;
var currentStage = null;
var currentHr = null;
var breathingRate = 0; // the chest rate last sent to the watch, and when: kept in the night's history while it is fresh
var breathingAt = 0;
var currentVmc = null;   // movement, light and sound: shown live in the Android app
var currentLight = null;
var currentSound = null;
var watchQuietTime = null; // the watch's Quiet Time, as last reported
var watchRatingPending = null; // whether the end of the night is waiting for a rating on the watch
var currentDuration = 0;

function getDictValue(dict, strKey, numKey) {
  if (dict[strKey] !== undefined) return dict[strKey];
  if (numKey !== undefined && dict[numKey] !== undefined) return dict[numKey];
  return undefined;
}

// Sensor toggles (default on); stored as "true"/"false" strings
function sensorEnabled(name) {
  return localStorage.getItem(name) !== "false";
}

function snoozeMinutes() {
  var saved = localStorage.getItem("snooze_min");
  var minutes = saved === null ? 10 : parseInt(saved, 10);
  return minutes === 9 ? 10 : minutes; // 9 minutes is no longer offered
}

function sensorDict() {
  return {
    SENSOR_LIGHT_ENABLED: sensorEnabled("light_en") ? 1 : 0,
    SENSOR_MIC_ENABLED: sensorEnabled("mic_en") ? 1 : 0,
    SENSOR_HR_ENABLED: sensorEnabled("hr_en") ? 1 : 0
  };
}

var stageNames = ["AWAKE", "LIGHT", "DEEP", "REM"];
var lightNames = ["Unknown", "Very Dark", "Dark", "Light", "Very Light"];

// While tracking, the Android app listens through the phone microphone (and saves a clip on
// a loud spike). Once a minute its average level goes to the watch as the room noise.
// Without the app, or with noise monitoring switched off there, no level is sent.
function startSoundMonitoring() {
  if (soundInterval) return;
  console.log("SleepSense PKJS: Starting phone noise monitoring");
  noiseBridge.start(function(r) {
    console.log("SleepSense PKJS: Noise monitor: " + JSON.stringify(r));
  });

  soundInterval = setInterval(function() {
    if (!isTracking || !sensorEnabled("mic_en")) {
      stopSoundMonitoring();
      return;
    }
    noiseBridge.status(function(n) {
      if (!n || !n.listening || !n.avg) return;
      sendToWatch({ PHONE_SOUND_SAMPLE: n.avg }, function() {
        console.log("SleepSense PKJS: Room noise " + n.avg + " dB sent");
      }, function(e) {
        console.log("SleepSense PKJS: Error sending noise level: " + JSON.stringify(e));
      });
    });
  }, 60000);
}

function stopSoundMonitoring() {
  if (soundInterval) {
    clearInterval(soundInterval);
    soundInterval = null;
    noiseBridge.stop();
    console.log("SleepSense PKJS: Stopped phone sound monitoring");
  }
}

// ---- Sleep history for the Android app ----
var lastPush = 0;
var PUSH_EVERY_MS = 10 * 60000; // while tracking, so tonight's graph stays fresh
var PUSH_MIN_GAP_MS = 20000;

// Sends the whole history; `force` for a session that just ended, else at most every 10 minutes
function pushHistory(force) {
  var now = Date.now();
  if (now - lastPush < (force ? PUSH_MIN_GAP_MS : PUSH_EVERY_MS)) return;
  lastPush = now;
  sessionPush.pushSessions(sleepHistory.getBucketedSessions(), function(ok) {
    if (!ok) lastPush = 0; // no app there (or it failed): try again at the next chance
  });
}

// ---- Phone widget: status out, "start tracking" command in ----

function trackingStatus() {
  return {
    tracking: isTracking,
    since: sleepHistory.openSessionStart(),
    stage: currentStage,
    hr: currentHr,
    vmc: currentVmc,
    light: currentLight,
    sound: currentSound,
    duration: currentDuration,
    quiet: watchQuietTime,
    rating: watchRatingPending,
    heard: lastHeardFromWatch,
    focus: watchFocused,
    window: parseInt(localStorage.getItem("smart_win"), 10) || null
  };
}

// Tell the Android app right away when tracking starts or stops (the minute poll also carries it)
// and tries again if the app did not answer: the end of the night must not be missed
function reportStatus(attempt) {
  attempt = attempt || 0;
  phoneAlarm.fetchPhoneAlarm(function(reply) {
    if (!reply && attempt < 5) setTimeout(function() { reportStatus(attempt + 1); }, 2000);
  }, trackingStatus());
}

// Sends a start/stop command and repeats it until the watch reflects it: it can be lost when the
// watch app is being restarted at that moment (the Pebble app relaunches it for a widget tap)
function trackingCommand(key, wantTracking, attempt) {
  var dict = {};
  dict[key] = 1;
  dropQueued(isTrackingCommand); // the newest start or stop wins over one still waiting
  sendToWatch(dict, function() {}, function(err) {
    console.log("SleepSense PKJS: Could not send " + key + ": " + JSON.stringify(err));
  });
  setTimeout(function() {
    if (isTracking !== wantTracking && attempt < 3) trackingCommand(key, wantTracking, attempt + 1);
  }, 6000);
}

// Held open by the app until the widget is tapped, so a command arrives within a second
// The newest breathing rate replaces any still waiting in the outbox (the one being sent stays)
function sendBreathing(rate) {
  breathingRate = rate;
  breathingAt = Date.now();
  outbox = outbox.filter(function(item, i) {
    return item.dict.BREATHING_RATE === undefined || (i === 0 && outboxBusy);
  });
  sendToWatch({ BREATHING_RATE: rate });
}

// A stop that arrived before the watch had said it is tracking (this code restarts whenever the watch app
// opens, and starts out not knowing): kept for a minute and carried out as soon as the watch reports tracking
var stopWantedUntil = 0;

function listenForCommands() {
  phoneAlarm.waitForCommand(function(cmd, breathing) {
    if (typeof breathing === "number") sendBreathing(breathing);
    if (cmd === "stop" && isTracking) {
      console.log("SleepSense PKJS: Stop tracking requested from the phone");
      stopWantedUntil = 0;
      trackingCommand("COMMAND_STOP_TRACKING", false, 0);
    } else if (cmd === "stop") {
      console.log("SleepSense PKJS: Stop requested before the watch reported tracking, holding it");
      stopWantedUntil = Date.now() + 60000;
    }
    if (cmd === "start" && !isTracking) {
      console.log("SleepSense PKJS: Start tracking requested from the phone");
      stopWantedUntil = 0; // a later start cancels a stop still being held
      trackingCommand("COMMAND_START_TRACKING", true, 0);
    }
    if (cmd === "chest-start" || cmd === "chest-stop") {
      console.log("SleepSense PKJS: Chest test " + cmd.substr(6) + " requested from the phone");
      sendToWatch({ COMMAND_CHEST_CAPTURE: cmd === "chest-start" ? 1 : 0 });
    }
    if (cmd === "sync") {
      console.log("SleepSense PKJS: Phone alarm sync requested from the phone");
      syncPhoneAlarm();
    }
    // No app (null) or nothing pending ("none"): ask again, after a pause if the app isn't there
    setTimeout(listenForCommands, cmd === null ? 15000 : 100);
  });
}

// ---- Pebble timeline: a pin for the next alarm ----
// A local pin (made by the phone's Pebble app, no account needed) shows the alarm in the watch's
// timeline. It is kept in step with the alarm settings whenever the watchapp is open.
var ALARM_PIN_ID = "sleepsense-alarm";
var shownAlarmPin = null;

function updateAlarmPin() {
  if (typeof Pebble.insertTimelinePin !== "function") return;
  var hour = parseInt(localStorage.getItem("alarm_hour"), 10);
  var min = parseInt(localStorage.getItem("alarm_min"), 10);
  var on = localStorage.getItem("alarm_en") !== "false" && !isNaN(hour) && !isNaN(min);
  var pin = null;
  if (on) {
    var at = new Date();
    at.setHours(hour, min, 0, 0);
    if (at.getTime() <= Date.now()) at.setDate(at.getDate() + 1); // today's has passed: the next is tomorrow's
    var win = parseInt(localStorage.getItem("smart_win"), 10);
    pin = {
      id: ALARM_PIN_ID,
      time: at.toISOString(),
      layout: {
        type: "genericPin",
        title: "Wake-up alarm",
        subtitle: win ? "Smart wake up to " + win + " min early" : "SleepSense",
        tinyIcon: "system://images/ALARM_CLOCK"
      }
    };
  }
  var key = pin ? pin.time + "/" + pin.layout.subtitle : "none";
  if (key === shownAlarmPin) return;
  try {
    if (pin) {
      Pebble.insertTimelinePin(pin);
    } else {
      Pebble.deleteTimelinePin(ALARM_PIN_ID);
    }
    shownAlarmPin = key;
    console.log("SleepSense PKJS: Timeline alarm pin " + key);
  } catch (err) {
    console.log("SleepSense PKJS: Could not update the timeline pin: " + err);
  }
}

// ---- Phone alarm sync (needs the SleepSense Android companion app) ----
// The phone drives: when its next alarm changes, or the watch shows a different time, the
// watch is told the new time (or to turn the smart alarm off when the phone has no alarm).
function syncPhoneAlarm() {
  phoneAlarm.fetchPhoneAlarm(function(a) {
    if (a && a.snooze !== undefined && a.snooze !== parseInt(localStorage.getItem("watch_snooze"), 10)) {
      // A snooze length chosen in the Android app wins over the watch's; sent again each minute until the watch reports it
      sendToWatch({ SNOOZE_MINUTES: a.snooze }, function() {
        localStorage.setItem("snooze_min", a.snooze);
      }, function(err) {
        console.log("SleepSense PKJS: Could not send snooze length: " + JSON.stringify(err));
      });
    }
    if (a && a.window !== undefined && a.window !== parseInt(localStorage.getItem("smart_win"), 10)) {
      // Likewise a smart wake window chosen in the Android app
      sendToWatch({ SMART_WINDOW_MIN: a.window }, function() {
        localStorage.setItem("smart_win", a.window);
        updateAlarmPin();
      }, function(err) {
        console.log("SleepSense PKJS: Could not send smart wake window: " + JSON.stringify(err));
      });
    }
    if (a && a.deleted) sleepHistory.removeSessions(a.deleted, !isTracking);
    if (a && a.ratings) sleepHistory.applyRatings(a.ratings);
    if (!a || !a.sync) return;
    var key = a.enabled ? (a.hour + ":" + a.min) : "none";
    // The Android app counts every alarm change, so even a quick off/on (or re-enabling at the
    // same time) is seen as a change here
    var revChanged = a.rev !== undefined && String(a.rev) !== localStorage.getItem("phone_alarm_rev");
    // What the watch itself last reported, so a time that was acknowledged but not applied is sent again
    var watchOn = localStorage.getItem("watch_alarm_en") !== "false";
    var differs = a.enabled
      ? (parseInt(localStorage.getItem("watch_alarm_hour"), 10) !== a.hour ||
         parseInt(localStorage.getItem("watch_alarm_min"), 10) !== a.min)
      : watchOn; // the phone has no alarm: the watch alarm is turned off to match
    console.log("SleepSense PKJS: phone alarm " + key + " rev " + a.rev + " (last " +
      localStorage.getItem("phone_alarm_last") + "/" + localStorage.getItem("phone_alarm_rev") +
      ") watchOn=" + watchOn + " differs=" + differs);
    if (key === localStorage.getItem("phone_alarm_last") && !differs && !revChanged) return;

    var dict = { SMART_ALARM_ENABLED: a.enabled ? 1 : 0 };
    if (a.enabled) {
      dict.ALARM_TARGET_HOUR = a.hour;
      dict.ALARM_TARGET_MIN = a.min;
    }
    sendToWatch(dict, function() {
      console.log("SleepSense PKJS: Phone alarm " + key + " sent to watch");
      localStorage.setItem("phone_alarm_last", key);
      if (a.rev !== undefined) localStorage.setItem("phone_alarm_rev", a.rev);
      // The watch confirms in its next status message; keep the settings page right meanwhile
      localStorage.setItem("alarm_en", a.enabled);
      if (a.enabled) {
        localStorage.setItem("alarm_hour", a.hour);
        localStorage.setItem("alarm_min", a.min);
      }
      updateAlarmPin();
    }, function(err) {
      console.log("SleepSense PKJS: Could not send phone alarm: " + JSON.stringify(err));
    });
  }, trackingStatus());
}

Pebble.addEventListener("ready", function(e) {
  console.log("SleepSense PKJS: Ready");

  // Tell the app at once that the watch app is open (the full sync below waits for the startup message)
  reportStatus();
  // First check after the startup message above has gone out, then every minute while open
  setTimeout(syncPhoneAlarm, 4000);
  listenForCommands();
  setTimeout(function() { pushHistory(true); }, 8000);
  setInterval(syncPhoneAlarm, 60000);

  // Send saved alarm settings to watch if present
  var savedAlarmHour = localStorage.getItem("alarm_hour");
  var savedAlarmMin = localStorage.getItem("alarm_min");
  var savedSmartWin = localStorage.getItem("smart_win");
  var savedAlarmEn = localStorage.getItem("alarm_en");

  // One message: sensor toggles always, alarm settings when saved
  var dict = sensorDict();
  dict.SNOOZE_MINUTES = snoozeMinutes();
  if (savedAlarmHour !== null && savedAlarmMin !== null) {
    dict.ALARM_TARGET_HOUR = parseInt(savedAlarmHour, 10);
    dict.ALARM_TARGET_MIN = parseInt(savedAlarmMin, 10);
    dict.SMART_WINDOW_MIN = savedSmartWin ? parseInt(savedSmartWin, 10) : 30;
    dict.SMART_ALARM_ENABLED = (savedAlarmEn === "false") ? 0 : 1;
  }
  updateAlarmPin();
  sendToWatch(dict, function() {
    console.log("SleepSense PKJS: Restored saved settings to watch");
  }, function(err) {
    console.log("SleepSense PKJS: Failed to restore settings: " + JSON.stringify(err));
  });
});

Pebble.addEventListener("appmessage", function(e) {
  var dict = e.payload;
  // Chest breathing test chunk: straight on to the Android app, nothing else here needs it
  var chestChunk = getDictValue(dict, "CHEST_SAMPLES", 10031);
  if (chestChunk !== undefined) {
    sessionPush.pushChest(chestChunk);
    return;
  }
  var backfillBytes = getDictValue(dict, "BACKFILL_SAMPLES", 10034);
  var quietFor = lastHeardFromWatch ? Date.now() - lastHeardFromWatch : 0;
  lastHeardFromWatch = Date.now();
  if (quietFor > 120000) console.log("SleepSense PKJS: Watch back after " + Math.round(quietFor / 1000) + " s");
  if (outboxTimer) pumpOutbox(); // it can hear us again: don't wait out the retry pause
  var focusVal = getDictValue(dict, "WATCH_FOCUS", 10035);
  if (focusVal !== undefined) {
    watchFocused = focusVal !== 0;
    console.log("SleepSense PKJS: Watch app " + (watchFocused ? "in front" : "covered"));
    reportStatus();
    return;
  }
  if (backfillBytes !== undefined) {
    var late = readBackfill(backfillBytes);
    var added = sleepHistory.backfill(late.start, late.end, late.minutes);
    console.log("SleepSense PKJS: Caught up " + added + " of " + late.minutes.length + " missed minutes");
    if (added) pushAfterBackfill();
    return;
  }
  console.log("SleepSense PKJS: Received message: " + JSON.stringify(dict));

  // A tap on Select on the watch: sync everything with the phone now
  if (getDictValue(dict, "REFRESH_REQUEST", 10025) !== undefined) {
    syncPhoneAlarm();
    pushHistory(true);
  }

  var stateVal = getDictValue(dict, "STATUS_STATE", 10000);
  if (stateVal !== undefined) {
    currentStage = stateVal;
    var stageStr = stageNames[stateVal] || "UNKNOWN";
    var lightStr = lightNames[getDictValue(dict, "STATUS_LIGHT_LEVEL", 10003)] || "Unknown";
    console.log("SleepSense PKJS: Current State=" + stageStr + 
                " | Duration=" + getDictValue(dict, "STATUS_DURATION", 10001) + "m" +
                " | Deep=" + getDictValue(dict, "STATUS_DEEP_DURATION", 10002) + "m" +
                " | Light=" + lightStr + 
                " | Sound=" + getDictValue(dict, "STATUS_SOUND_LEVEL", 10004) + "dB" +
                " | Cycles=" + getDictValue(dict, "STATUS_CYCLE_COUNT", 10005) +
                " | Score=" + getDictValue(dict, "STATUS_SLEEP_SCORE", 10006) + "%");
  }

  var hrVal = getDictValue(dict, "STATUS_HEART_RATE", 10014);
  if (hrVal !== undefined) {
    currentHr = hrVal;
  }

  var vmcVal = getDictValue(dict, "STATUS_VMC", 10024);
  if (vmcVal !== undefined) currentVmc = vmcVal;
  var lightVal = getDictValue(dict, "STATUS_LIGHT_LEVEL", 10003);
  if (lightVal !== undefined) currentLight = lightVal;
  var soundVal = getDictValue(dict, "STATUS_SOUND_LEVEL", 10004);
  if (soundVal !== undefined) currentSound = soundVal;

  var durVal = getDictValue(dict, "STATUS_DURATION", 10001);
  if (durVal !== undefined) {
    currentDuration = durVal;
  }

  var ratingPendingVal = getDictValue(dict, "STATUS_RATING_PENDING", 10033);
  var ratingSettled = false; // the night was just rated or left unrated
  if (ratingPendingVal !== undefined) {
    ratingSettled = watchRatingPending === true && ratingPendingVal === 0;
    watchRatingPending = ratingPendingVal !== 0;
  }

  var quietVal = getDictValue(dict, "STATUS_QUIET_TIME", 10029);
  if (quietVal !== undefined) {
    watchQuietTime = quietVal !== 0;
  }

  var trackingVal = getDictValue(dict, "TRACKING_ACTIVE", 10011);
  if (trackingVal !== undefined) {
    dict.STATUS_BREATHING = Date.now() - breathingAt <= 60000 ? breathingRate : 0;
    sleepHistory.record(trackingVal === 1, dict, Date.now());
    pushHistory(trackingVal === 0);
    var wasTracking = isTracking;
    isTracking = (trackingVal === 1);
    // A start or stop still waiting for the watch is moot once the watch is already there
    dropQueued(function(d) {
      return isTracking ? d.COMMAND_START_TRACKING !== undefined : d.COMMAND_STOP_TRACKING !== undefined;
    });
    if (isTracking && Date.now() < stopWantedUntil) {
      console.log("SleepSense PKJS: Carrying out the held stop request");
      stopWantedUntil = 0;
      trackingCommand("COMMAND_STOP_TRACKING", false, 0);
    }
    if (!isTracking) {
      currentStage = null;
      currentHr = null;
      currentVmc = currentLight = currentSound = null;
      currentDuration = 0;
    }
    if (wasTracking !== isTracking || isTracking || ratingSettled) {
      reportStatus();
    }
    if (isTracking && sensorEnabled("mic_en")) {
      startSoundMonitoring();
    } else {
      stopSoundMonitoring();
    }
  } else if (isTracking) {
    reportStatus();
  }

  // The watch owns the alarm settings (a phone companion app may change them there),
  // so keep this side's copy, which feeds the settings page and the startup restore, in step.
  var alarmHourVal = getDictValue(dict, "ALARM_TARGET_HOUR", 10007);
  var smartAlarmVal = getDictValue(dict, "SMART_ALARM_ENABLED", 10010);
  if (alarmHourVal !== undefined && smartAlarmVal !== undefined) {
    var alarmMinVal = getDictValue(dict, "ALARM_TARGET_MIN", 10008);
    var storedHour = localStorage.getItem("alarm_hour");
    var storedMin = localStorage.getItem("alarm_min");
    localStorage.setItem("alarm_hour", alarmHourVal);
    localStorage.setItem("alarm_min", alarmMinVal);
    localStorage.setItem("smart_win", getDictValue(dict, "SMART_WINDOW_MIN", 10009));
    // Changed on the watch (the phone's own changes arrive already stored): tell the app
    var alarmOn = smartAlarmVal !== 0;
    var storedAlarmEn = localStorage.getItem("alarm_en");
    var status = trackingStatus();
    if (storedAlarmEn !== null && (storedAlarmEn !== "false") !== alarmOn) {
      status.alarm = alarmOn;
    }
    if (storedHour !== null && (parseInt(storedHour, 10) !== alarmHourVal || parseInt(storedMin, 10) !== alarmMinVal)) {
      status.alarmTime = alarmHourVal * 60 + alarmMinVal;
    }
    if (status.alarm !== undefined || status.alarmTime !== undefined) {
      phoneAlarm.fetchPhoneAlarm(function() {}, status);
    }
    localStorage.setItem("alarm_en", alarmOn);
    localStorage.setItem("snooze_min", getDictValue(dict, "SNOOZE_MINUTES", 10020));
    localStorage.setItem("watch_alarm_hour", alarmHourVal);
    localStorage.setItem("watch_alarm_min", getDictValue(dict, "ALARM_TARGET_MIN", 10008));
    localStorage.setItem("watch_alarm_en", alarmOn);
    localStorage.setItem("watch_snooze", getDictValue(dict, "SNOOZE_MINUTES", 10020));
    updateAlarmPin();
  }

  // Star rating of the night, given on the watch after the alarm is dismissed
  var ratingVal = getDictValue(dict, "SLEEP_RATING", 10026);
  if (ratingVal !== undefined && sleepHistory.setRating(ratingVal)) {
    lastPush = 0; // the push for the end of the night may have been moments ago
    pushHistory(true);
  }

  // Voice Dream Journal Note transcript received from Pebble microphone
  if (dict.VOICE_NOTE_TRANSCRIPT) {
    console.log("SleepSense PKJS: Received Voice Dream Note: '" + dict.VOICE_NOTE_TRANSCRIPT + "'");
    var timestamp = new Date().toISOString();
    var dreamEntry = {
      timestamp: timestamp,
      text: dict.VOICE_NOTE_TRANSCRIPT
    };
    var dreamLogs = [];
    try {
      dreamLogs = JSON.parse(localStorage.getItem("dream_logs") || "[]");
    } catch(err) {
      dreamLogs = [];
    }
    dreamLogs.push(dreamEntry);
    localStorage.setItem("dream_logs", JSON.stringify(dreamLogs));
  }
});

// Settings page: alarm, sensors, session graphs and export
Pebble.addEventListener("showConfiguration", function() {
  // The phone JS only runs while the watchapp is open, so a night deleted (or rated) in the Android
  // app can still be in this copy: take over the app's changes first, so both lists agree
  phoneAlarm.fetchPhoneAlarm(function(a) {
    if (a && a.deleted) sleepHistory.removeSessions(a.deleted, !isTracking);
    if (a && a.ratings) sleepHistory.applyRatings(a.ratings);
    if (!a) { openConfigPage("offline"); return; }
    // And the other way: send this copy to the app, so both lists hold the same sessions
    sessionPush.pushSessions(sleepHistory.getBucketedSessions(), function(ok) {
      if (ok) lastPush = Date.now();
      openConfigPage(ok ? "ok" : "failed");
    });
  });
});

// `appSync`: how syncing with the Android app went ("ok", "failed" or "offline")
function openConfigPage(appSync) {
  Pebble.openURL(configPage.buildConfigPageUrl({
    alarm: {
      enabled: localStorage.getItem("alarm_en") !== "false",
      hour: parseInt(localStorage.getItem("alarm_hour") || "7", 10),
      min: parseInt(localStorage.getItem("alarm_min") || "0", 10),
      window: parseInt(localStorage.getItem("smart_win") || "30", 10),
      snooze: snoozeMinutes()
    },
    sensors: {
      light: sensorEnabled("light_en"),
      mic: sensorEnabled("mic_en"),
      hr: sensorEnabled("hr_en")
    },
    sessions: sleepHistory.getBucketedSessions(),
    lastExport: sleepHistory.getLastExport(),
    appSync: appSync,
    now: Date.now(),
    appVersion: APP_VERSION
  }));
}

Pebble.addEventListener("webviewclosed", function(e) {
  if (!e.response) return;
  var config;
  try {
    config = JSON.parse(decodeURIComponent(e.response));
  } catch (err) {
    console.log("SleepSense PKJS: Could not parse settings response: " + err.message);
    return;
  }

  // Copy/Download marks an export even if the settings themselves are cancelled
  if (config.exportedAt) {
    sleepHistory.setLastExport(config.exportedAt);
  }
  if (config.cancelled) return;
  console.log("SleepSense PKJS: Configuration received: " + JSON.stringify(config));

  localStorage.setItem("alarm_hour", config.alarm_hour);
  localStorage.setItem("alarm_min", config.alarm_min);
  localStorage.setItem("smart_win", config.smart_win);
  localStorage.setItem("snooze_min", config.snooze_min);
  localStorage.setItem("alarm_en", config.alarm_en);
  localStorage.setItem("light_en", config.light_en);
  localStorage.setItem("mic_en", config.mic_en);
  localStorage.setItem("hr_en", config.hr_en);

  // Mic toggle takes effect immediately for a running session
  if (isTracking && config.mic_en) {
    startSoundMonitoring();
  } else if (!config.mic_en) {
    stopSoundMonitoring();
  }

  var dict = {
    ALARM_TARGET_HOUR: config.alarm_hour,
    ALARM_TARGET_MIN: config.alarm_min,
    SMART_WINDOW_MIN: config.smart_win,
    SMART_ALARM_ENABLED: config.alarm_en ? 1 : 0,
    SNOOZE_MINUTES: config.snooze_min
  };
  var sensors = sensorDict();
  for (var k in sensors) dict[k] = sensors[k];

  sendToWatch(dict, function() {
    console.log("SleepSense PKJS: Sent configuration to watch");
  }, function(err) {
    console.log("SleepSense PKJS: Error sending configuration to watch: " + JSON.stringify(err));
  });
});
