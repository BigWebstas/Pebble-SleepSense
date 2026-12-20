// Sleep session history kept in the phone's localStorage. The watch only holds
// ~2 hours, so every status update it sends is sampled here for the graphs and
// the Markdown export.
'use strict';

var SESSIONS_KEY = 'sleep_sessions';
var LAST_EXPORT_KEY = 'last_export';
var MAX_SESSIONS = 40;
var MAX_AGE_MS = 35 * 24 * 3600 * 1000; // covers the 30-day export range
var SAMPLE_GAP_MS = 45000;              // the watch sends several updates a minute
var BUCKET_MS = 5 * 60000;              // resolution used for graphs and export

function load() {
  try {
    return JSON.parse(localStorage.getItem(SESSIONS_KEY) || '[]');
  } catch (err) {
    return [];
  }
}

function save(sessions) {
  var cutoff = Date.now() - MAX_AGE_MS;
  sessions = sessions.filter(function (s) { return (s.end || s.start) >= cutoff; })
    .slice(-MAX_SESSIONS);
  // Out of storage: drop the oldest night and retry rather than lose the new one.
  while (sessions.length) {
    try {
      localStorage.setItem(SESSIONS_KEY, JSON.stringify(sessions));
      return;
    } catch (err) {
      sessions.shift();
    }
  }
}

// Drops sessions by start time (deleted in the Android app). The open one is only dropped when
// `allowOpen` says nothing is being tracked: it is then a night whose end was never recorded.
function removeSessions(starts, allowOpen) {
  var sessions = load();
  var kept = sessions.filter(function (s) { return !((s.end || allowOpen) && starts.indexOf(s.start) !== -1); });
  if (kept.length !== sessions.length) save(kept);
  try {
    localStorage.setItem(REMOVED_KEY, JSON.stringify(starts.slice(-20)));
  } catch (err) { /* only guards against a late catch-up */ }
}

// The 1-5 star rating of the night that just ended, given on the watch after the alarm.
// Returns false when there is no finished night to attach it to.
function setRating(stars) {
  var sessions = load();
  var last = sessions.length ? sessions[sessions.length - 1] : null;
  if (!last || !last.end) return false;
  last.rating = stars;
  save(sessions);
  return true;
}

// Ratings set in the Android app, as {start: stars}; 0 clears one. Sessions it doesn't know are skipped.
function applyRatings(ratings) {
  var sessions = load();
  var changed = false;
  sessions.forEach(function (s) {
    var stars = ratings[s.start];
    if (stars !== undefined && (s.rating || 0) !== stars) {
      s.rating = stars;
      changed = true;
    }
  });
  if (changed) save(sessions);
}

// Called for every watch status message. Opens a session when tracking starts,
// appends at most one sample a minute, and closes the session when it stops.
function record(tracking, d, now) {
  var sessions = load();
  var current = sessions.length ? sessions[sessions.length - 1] : null;

  if (!tracking) {
    if (current && !current.end) {
      if (d.STATUS_ALARM_STATE !== undefined && d.STATUS_ALARM_STATE !== (current.alarm || 0)) {
        current.events = current.events || [];
        current.events.push({ t: now, a: d.STATUS_ALARM_STATE });
        current.alarm = d.STATUS_ALARM_STATE;
      }
      current.end = now;
      save(sessions);
    }
    return;
  }
  if (!current || current.end) {
    current = { start: now, end: 0, samples: [] };
    sessions.push(current);
  }
  // Cumulative for the session, so the latest message wins
  if (d.STATUS_SNOOZE_COUNT !== undefined) {
    current.snoozes = d.STATUS_SNOOZE_COUNT;
    current.snoozeSec = d.STATUS_SNOOZE_SEC || 0;
  }
  // Updates the watch could not send, cumulative since its app started: set against the gaps in the samples
  if (d.STATUS_SEND_FAILS !== undefined) {
    current.sendFails = d.STATUS_SEND_FAILS;
    current.sendBusy = d.STATUS_SEND_BUSY || 0;
  }
  // Alarm timeline: 1 = rang, 2 = snoozed, 0 = stopped; only changes are logged
  if (d.STATUS_ALARM_STATE !== undefined && d.STATUS_ALARM_STATE !== (current.alarm || 0)) {
    current.events = current.events || [];
    current.events.push({ t: now, a: d.STATUS_ALARM_STATE });
    current.alarm = d.STATUS_ALARM_STATE;
  }
  var last = current.samples[current.samples.length - 1];
  if (d.STATUS_STATE !== undefined && (!last || now - last.t >= SAMPLE_GAP_MS)) {
    current.samples.push({
      t: now,
      s: d.STATUS_STATE,
      l: d.STATUS_LIGHT_LEVEL || 0,
      hr: d.STATUS_HEART_RATE || 0,
      br: d.STATUS_BREATHING || 0, // chest breathing rate, 0 when there was none
      m: d.STATUS_VMC, // movement; undefined (left out) for watch builds that do not send it
      n: d.STATUS_SOUND_LEVEL || 0
    });
  }
  save(sessions);
}

// Minutes the watch sent late (the link had dropped, or its app was closed): `minutes` holds
// {t, s, l, hr, br, m, n} with t in ms. They go into the night they belong to, identified by the watch's own
// session start and end (seconds; end 0 while tracking), in time order, skipping minutes already there.
// A night the phone heard of late starts where the watch says; one it never heard of gets its own entry. Returns how many minutes were added.
function backfill(sessionStart, sessionEnd, minutes) {
  if (!sessionStart || !minutes.length) return 0;
  var startMs = sessionStart * 1000;
  var endMs = sessionEnd ? sessionEnd * 1000 : 0;
  var sessions = load();
  var target = null;
  for (var i = sessions.length - 1; i >= 0 && !target; i--) {
    var s = sessions[i];
    // The phone opens a night when it first hears of it, so its start is at or a little after the watch's
    var sameNight = s.start >= startMs - 5 * 60000 && (endMs ? s.start <= endMs : true);
    if (sameNight) target = s;
    if (s.start < startMs - 5 * 60000) break; // older nights: nothing further back can match
  }
  if (!target) {
    if (removedRecently(startMs)) return 0;
    target = { start: startMs, end: endMs, samples: [] };
    sessions.push(target);
    sessions.sort(function (a, b) { return a.start - b.start; });
  }
  // The phone only heard of the night after it began (the watch was out of reach then): it starts where the
  // watch says. A rated night keeps its start, which the rating is filed under.
  var earliest = Math.min.apply(null, minutes.map(function (p) { return p.t; }));
  if (earliest < target.start && !target.rating) target.start = Math.min(target.start, startMs);
  var added = 0;
  minutes.forEach(function (p) {
    if (p.t < target.start - 60000) return;
    if (target.end && p.t > target.end + 60000) return;
    var have = target.samples.some(function (q) { return Math.abs(q.t - p.t) < SAMPLE_GAP_MS; });
    if (have) return;
    target.samples.push(p);
    added++;
  });
  if (!added) return 0;
  target.samples.sort(function (a, b) { return a.t - b.t; });
  save(sessions);
  return added;
}

// Nights deleted in the Android app, by start (ms); a late catch-up must not bring one back
var REMOVED_KEY = 'removed_sessions';
function removedRecently(start) {
  try {
    return JSON.parse(localStorage.getItem(REMOVED_KEY) || '[]').some(function (s) {
      return Math.abs(s - start) < 10 * 60000;
    });
  } catch (err) {
    return false;
  }
}

function mode(values) {
  var counts = {}, best = 0, bestCount = 0;
  values.forEach(function (v) {
    counts[v] = (counts[v] || 0) + 1;
    if (counts[v] > bestCount) { best = v; bestCount = counts[v]; }
  });
  return best;
}

// Average of the values that exist (zeros count: no movement is a reading), or undefined
function averageDefined(values) {
  var v = values.filter(function (x) { return x !== undefined; });
  if (!v.length) return undefined;
  return Math.round(v.reduce(function (a, b) { return a + b; }, 0) / v.length);
}

function averageNonZero(values) {
  var nz = values.filter(function (v) { return v > 0; });
  if (!nz.length) return 0;
  return Math.round(nz.reduce(function (a, b) { return a + b; }, 0) / nz.length);
}

// Collapse per-minute samples to 5-minute buckets so a month fits in the settings page.
function bucket(session) {
  var groups = [];
  session.samples.forEach(function (p) {
    var idx = Math.floor((p.t - session.start) / BUCKET_MS);
    var g = groups[groups.length - 1];
    if (!g || g.idx !== idx) {
      g = { idx: idx, t: p.t, items: [] };
      groups.push(g);
    }
    g.items.push(p);
  });
  var samples = groups.map(function (g) {
    var items = g.items;
    return {
      t: g.t,
      s: items[items.length - 1].s,
      l: mode(items.map(function (p) { return p.l; }).filter(function (v) { return v > 0; })),
      hr: averageNonZero(items.map(function (p) { return p.hr; })),
      br: averageNonZero(items.map(function (p) { return p.br; })),
      n: averageNonZero(items.map(function (p) { return p.n; })),
      m: averageDefined(items.map(function (p) { return p.m; }))
    };
  });
  var lastT = session.samples.length ? session.samples[session.samples.length - 1].t : session.start;
  return {
    start: session.start,
    end: session.end || lastT,
    open: !session.end,
    snoozes: session.snoozes || 0,
    snoozeSec: session.snoozeSec || 0,
    events: session.events || [],
    rating: session.rating || 0,
    sendFails: session.sendFails || 0,
    sendBusy: session.sendBusy || 0,
    samples: samples
  };
}

// Bucketed sessions that have at least two samples, oldest first.
function getBucketedSessions() {
  return load().filter(function (s) { return s.samples.length >= 2; }).map(bucket);
}

// Start time of the session being tracked right now, or 0
function openSessionStart() {
  var sessions = load();
  var current = sessions.length ? sessions[sessions.length - 1] : null;
  return current && !current.end ? current.start : 0;
}

function getLastExport() {
  return parseInt(localStorage.getItem(LAST_EXPORT_KEY) || '0', 10) || 0;
}

function setLastExport(ts) {
  localStorage.setItem(LAST_EXPORT_KEY, String(ts));
}

module.exports = {
  record: record,
  backfill: backfill,
  removeSessions: removeSessions,
  setRating: setRating,
  applyRatings: applyRatings,
  getBucketedSessions: getBucketedSessions,
  openSessionStart: openSessionStart,
  getLastExport: getLastExport,
  setLastExport: setLastExport
};
