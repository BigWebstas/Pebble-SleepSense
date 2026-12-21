// Asks the SleepSense Android companion app (if installed) for the phone's next alarm.
// The app serves it on the loopback address; with no app this just fails quietly.
'use strict';

var URL = 'http://127.0.0.1:8765/alarm';

// Calls back with {sync, enabled, hour, min}, or null if the app isn't there
function fetchPhoneAlarm(callback, status) {
  var xhr = new XMLHttpRequest();
  // The request doubles as a heartbeat; `status` tells the app whether the watch is tracking
  var query = '';
  if (status) {
    query = '?tracking=' + (status.tracking ? 1 : 0) + '&since=' + (status.since || 0);
    if (status.stage !== null && status.stage !== undefined) {
      query += '&stage=' + status.stage;
    }
    if (status.hr !== null && status.hr !== undefined && status.hr > 0) {
      query += '&hr=' + status.hr;
    }
    ['vmc', 'light', 'sound'].forEach(function (key) {
      if (status[key] !== null && status[key] !== undefined) query += '&' + key + '=' + status[key];
    });
    if (status.duration !== null && status.duration !== undefined) {
      query += '&duration=' + status.duration;
    }
    if (status.focus !== undefined) {
      query += '&focus=' + (status.focus ? 1 : 0);
    }
    if (status.quiet !== null && status.quiet !== undefined) {
      query += '&quiet=' + (status.quiet ? 1 : 0);
    }
    if (status.rating !== null && status.rating !== undefined) {
      query += '&rating=' + (status.rating ? 1 : 0);
    }
    // Seconds since the watch last sent anything: the app can tell a dropped watch link from a quiet one
    if (status.heard) {
      query += '&heard=' + Math.round((Date.now() - status.heard) / 1000);
    }
    // The smart alarm window set on the watch, in minutes
    if (status.window) {
      query += '&window=' + status.window;
    }
    // Only sent when the alarm was switched on or off on the watch itself
    if (status.alarm !== undefined) {
      query += '&alarm=' + (status.alarm ? 1 : 0);
    }
    // Only sent when the alarm time was changed on the watch itself: minutes after midnight
    if (status.alarmTime !== undefined) {
      query += '&alarm_time=' + status.alarmTime;
    }
  }
  xhr.open('GET', URL + query, true);
  xhr.timeout = 4000;
  xhr.onload = function () {
    try {
      callback(JSON.parse(xhr.responseText));
    } catch (err) {
      callback(null);
    }
  };
  xhr.onerror = function () { callback(null); };
  xhr.ontimeout = function () { callback(null); };
  xhr.send();
}

// Waits (up to ~8 s, held open by the app; the Pebble app drops requests after 10 s) for a command from the phone: "start", "stop" or "none",
// and the breathing rate from the chest samples when there is a new one
function waitForCommand(callback) {
  var xhr = new XMLHttpRequest();
  xhr.open('GET', 'http://127.0.0.1:8765/command', true);
  xhr.timeout = 35000;
  xhr.onload = function () {
    try {
      var reply = JSON.parse(xhr.responseText);
      callback(reply.cmd, reply.breathing);
    } catch (err) {
      callback(null);
    }
  };
  xhr.onerror = function () { callback(null); };
  xhr.ontimeout = function () { callback(null); };
  xhr.send();
}

module.exports = {
  fetchPhoneAlarm: fetchPhoneAlarm,
  waitForCommand: waitForCommand
};
