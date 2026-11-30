// Graphs and Markdown export for sleep sessions.
//
// reportCore() is self-contained on purpose: the settings page is a data: URI
// with no access to this bundle, so config-page.js injects reportCore.toString()
// into the page and the same code builds the on-page graphs and the export.
// Sessions here are the bucketed form from history.js:
//   { start, end, open, samples: [{ t, s: stage, l: light, hr, n: noise }] }
'use strict';

function reportCore() {
  var STAGE_ROWS = [
    { name: 'Awake', value: 0, color: '#f5a623' },
    { name: 'REM',   value: 3, color: '#b57edc' },
    { name: 'Light', value: 1, color: '#4fd1c5' },
    { name: 'Deep',  value: 2, color: '#4c6ef5' }
  ];
  var LIGHT_ROWS = [
    { name: 'Bright', value: 4, color: '#ffe066' },
    { name: 'Light',  value: 3, color: '#f2c94c' },
    { name: 'Dark',   value: 2, color: '#8d7b3a' },
    { name: 'V.Dark', value: 1, color: '#4d4426' }
  ];
  var MIN = 60000;
  var MAX_HOLD = 10 * MIN; // keep in step with SessionStore.MAX_SAMPLE_GAP_MS
  var ALARM_EVENTS = {
    1: { name: 'Alarm rang', word: 'rang', color: '#ff4d4f' },
    2: { name: 'Snoozed', word: 'snoozed', color: '#f5a623' },
    0: { name: 'Alarm stopped', word: 'stopped', color: '#34c759' }
  };

  function pad(n) { return ('0' + n).slice(-2); }
  // Does the sample have a reading for the field? Zero is a real reading only where keepZero says so
  function has(p, field, keepZero) { return p[field] !== undefined && (keepZero || p[field] > 0); }
  function fmtDate(ms) {
    var d = new Date(ms);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate());
  }
  function fmtTime(ms) {
    var d = new Date(ms);
    return pad(d.getHours()) + ':' + pad(d.getMinutes());
  }
  function fmtTimeSec(ms) {
    var d = new Date(ms);
    return pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
  }
  function fmtStamp(ms) { return fmtDate(ms) + ' ' + fmtTime(ms); }
  function fmtDur(ms) {
    var m = Math.round(ms / MIN);
    return Math.floor(m / 60) + 'h ' + pad(m % 60) + 'm';
  }

  // Samples with the time each one held until the next (or the session end). A gap in the samples
  // is unknown time, so a sample holds for MAX_HOLD at most
  function spans(s) {
    return s.samples.map(function (p, i) {
      var to = i + 1 < s.samples.length ? s.samples[i + 1].t : s.end;
      return { from: p.t, to: Math.min(Math.max(to, p.t), p.t + MAX_HOLD), p: p };
    });
  }

  function summarize(s) {
    var mins = { 0: 0, 1: 0, 2: 0, 3: 0 };
    var hrSum = 0, hrN = 0, o2Sum = 0, o2N = 0, o2Min = 101, nSum = 0, nN = 0, brSum = 0, brN = 0, hrvSum = 0, hrvN = 0, mSum = 0, mN = 0, mMax = 0;
    spans(s).forEach(function (sp) {
      mins[sp.p.s] = (mins[sp.p.s] || 0) + (sp.to - sp.from) / MIN;
      if (sp.p.hr > 0) { hrSum += sp.p.hr; hrN++; }
      if (sp.p.o2 > 0) { o2Sum += sp.p.o2; o2N++; o2Min = Math.min(o2Min, sp.p.o2); }
      if (sp.p.br > 0) { brSum += sp.p.br; brN++; }
      if (sp.p.hrv > 0) { hrvSum += sp.p.hrv; hrvN++; }
      if (sp.p.n > 0) { nSum += sp.p.n; nN++; }
      if (sp.p.m !== undefined) { mSum += sp.p.m; mN++; mMax = Math.max(mMax, sp.p.m); }
    });
    return {
      duration: s.end - s.start,
      awake: Math.round(mins[0]), light: Math.round(mins[1]),
      deep: Math.round(mins[2]), rem: Math.round(mins[3]),
      avgHr: hrN ? Math.round(hrSum / hrN) : 0,
      avgSpo2: o2N ? Math.round(o2Sum / o2N) : 0,
      minSpo2: o2N ? o2Min : 0,
      avgNoise: nN ? Math.round(nSum / nN) : 0,
      avgBreathing: brN ? Math.round(brSum / brN) : 0,
      avgHrv: hrvN ? Math.round(hrvSum / hrvN) : 0,
      avgMove: mN ? Math.round(mSum / mN) : null,
      peakMove: mN ? mMax : null,
      snoozes: s.snoozes || 0,
      snoozeMin: Math.round((s.snoozeSec || 0) / 60)
    };
  }

  function snoozeText(m) {
    return m.snoozes ? m.snoozes + (m.snoozes === 1 ? ' snooze' : ' snoozes') + ' (' + m.snoozeMin + ' min)' : 'none';
  }

  function alarmEvents(s) {
    return (s.events || []).filter(function (e) { return e.t >= s.start && e.t <= s.end && ALARM_EVENTS[e.a]; });
  }

  function alarmText(s) {
    var ev = alarmEvents(s);
    return ev.length ? ev.map(function (e) { return ALARM_EVENTS[e.a].word + ' ' + fmtTime(e.t); }).join(' \u00b7 ') : 'none';
  }

  // Vertical lines for alarm events over a plot area
  function eventMarks(s, left, width, top, height) {
    var span = Math.max(s.end - s.start, 1);
    return alarmEvents(s).map(function (e) {
      var x = (left + (e.t - s.start) / span * width).toFixed(1);
      return '<line x1="' + x + '" x2="' + x + '" y1="' + top + '" y2="' + (top + height) +
        '" stroke="' + ALARM_EVENTS[e.a].color + '" stroke-width="2"/>';
    }).join('');
  }

  function alarmLegend(s) {
    if (!alarmEvents(s).length) return '';
    return '<p class="hint">Alarm: ' + [1, 2, 0].map(function (k) {
      return '<span style="color:' + ALARM_EVENTS[k].color + '">&#9679;</span> ' + ALARM_EVENTS[k].word;
    }).join(' &nbsp; ') + '</p>';
  }

  // Settings-page numbers for one session
  function sessionStats(s) {
    var m = summarize(s);
    var rows = [
      ['Time in bed', fmtTime(s.start) + '–' + fmtTime(s.end) + ' (' + fmtDur(m.duration) + ')'],
      ['Asleep', fmtDur((m.light + m.deep + m.rem) * MIN)],
      ['Awake / Light / Deep / REM', m.awake + ' / ' + m.light + ' / ' + m.deep + ' / ' + m.rem + ' min'],
      ['Average heart rate', m.avgHr ? m.avgHr + ' bpm' : '-'],
      ['Blood oxygen (average / lowest)', m.avgSpo2 ? m.avgSpo2 + '% / ' + m.minSpo2 + '%' : '-'],
      ['Average breathing rate', m.avgBreathing ? m.avgBreathing + ' /min' : '-'],
      ['Average HRV (RMSSD)', m.avgHrv ? m.avgHrv + ' ms' : '-'],
      ['Average room noise', m.avgNoise ? m.avgNoise + ' dB' : '-'],
      ['Movement (average / peak)', m.avgMove === null ? '-' : m.avgMove + ' / ' + m.peakMove],
      ['Snoozed', snoozeText(m)],
      ['Alarm', alarmText(s)]
    ];
    return '<table class="stats">' + rows.map(function (r) {
      return '<tr><td>' + r[0] + '</td><td>' + r[1] + '</td></tr>';
    }).join('') + '</table>';
  }

  // ---- On-page SVG graphs (colors come from the page's CSS variables) ----

  function stepSvg(s, field, rows) {
    var W = 320, ROW = 24, LEFT = 44, plotW = W - LEFT - 4;
    var span = Math.max(s.end - s.start, 1);
    var svg = '<svg viewBox="0 0 ' + W + ' ' + (ROW * rows.length + 18) + '" width="100%">';
    rows.forEach(function (r, i) {
      svg += '<text class="ax" x="0" y="' + (i * ROW + 16) + '">' + r.name + '</text>' +
        '<rect class="plot" x="' + LEFT + '" y="' + (i * ROW + 2) + '" width="' + plotW + '" height="' + (ROW - 4) + '"/>';
    });
    spans(s).forEach(function (sp) {
      var row = -1;
      rows.forEach(function (r, i) { if (r.value === sp.p[field]) row = i; });
      if (row < 0) return; // no reading (sensor off)
      var x = LEFT + (sp.from - s.start) / span * plotW;
      var w = Math.max((sp.to - sp.from) / span * plotW, 1);
      svg += '<rect x="' + x.toFixed(1) + '" y="' + (row * ROW + 2) + '" width="' + w.toFixed(1) +
        '" height="' + (ROW - 4) + '" fill="' + rows[row].color + '"/>';
    });
    svg += eventMarks(s, LEFT, plotW, 2, ROW * rows.length - 4);
    var by = ROW * rows.length + 14;
    return svg + '<text class="ax" x="' + LEFT + '" y="' + by + '">' + fmtTime(s.start) + '</text>' +
      '<text class="ax" x="' + (W - 4) + '" y="' + by + '" text-anchor="end">' + fmtTime(s.end) + '</text></svg>';
  }

  // Smoothing for the line graphs: a centered moving average (wider for longer sessions, none for short ones)
  // and a curve through the points, so the lines are not jagged. The numbers shown still come from the raw data.
  function smoothValues(vals) {
    var win = Math.min(7, Math.max(1, Math.round(vals.length / 20) | 1)); // odd
    var half = (win - 1) / 2;
    return vals.map(function (v, i) {
      var sum = 0, n = 0;
      for (var k = Math.max(0, i - half); k <= Math.min(vals.length - 1, i + half); k++) { sum += vals[k]; n++; }
      return sum / n;
    });
  }

  // Catmull-Rom spline as an SVG path; y stays inside [yMin, yMax] so a curve never overshoots the plot
  function curvePath(xs, ys, yMin, yMax) {
    function clampY(y) { return Math.min(yMax, Math.max(yMin, y)); }
    var d = 'M' + xs[0].toFixed(1) + ',' + ys[0].toFixed(1);
    for (var i = 0; i < xs.length - 1; i++) {
      var i0 = Math.max(0, i - 1), i2 = i + 1, i3 = Math.min(xs.length - 1, i + 2);
      d += ' C' + (xs[i] + (xs[i2] - xs[i0]) / 6).toFixed(1) + ',' + clampY(ys[i] + (ys[i2] - ys[i0]) / 6).toFixed(1) +
        ' ' + (xs[i2] - (xs[i3] - xs[i]) / 6).toFixed(1) + ',' + clampY(ys[i2] - (ys[i3] - ys[i]) / 6).toFixed(1) +
        ' ' + xs[i2].toFixed(1) + ',' + ys[i2].toFixed(1);
    }
    return d;
  }

  function lineSvg(s, field, color, unit, keepZero) {
    var pts = s.samples.filter(function (p) { return has(p, field, keepZero); });
    if (pts.length < 2) return '<p class="hint">No ' + unit + ' data for this session.</p>';
    var W = 320, H = 110, LEFT = 30, span = Math.max(s.end - s.start, 1);
    var min = Infinity, max = -Infinity, sum = 0;
    pts.forEach(function (p) { min = Math.min(min, p[field]); max = Math.max(max, p[field]); sum += p[field]; });
    var smooth = smoothValues(pts.map(function (p) { return p[field]; }));
    var smin = Math.min.apply(null, smooth), smax = Math.max.apply(null, smooth);
    var lo = Math.floor(smin / 5) * 5, hi = Math.max(Math.ceil(smax / 5) * 5, lo + 5);
    var xs = pts.map(function (p) { return LEFT + (p.t - s.start) / span * (W - LEFT - 4); });
    var ys = smooth.map(function (v) { return 6 + (1 - (v - lo) / (hi - lo)) * (H - 24); });
    var line = curvePath(xs, ys, 6, H - 18);
    return '<svg viewBox="0 0 ' + W + ' ' + H + '" width="100%">' +
      '<text class="ax" x="0" y="12">' + hi + '</text>' +
      '<text class="ax" x="0" y="' + (H - 18) + '">' + lo + '</text>' +
      '<rect class="plot" x="' + LEFT + '" y="6" width="' + (W - LEFT - 4) + '" height="' + (H - 24) + '"/>' +
      '<path d="' + line + '" fill="none" stroke="' + color + '" stroke-width="1.5" stroke-linejoin="round"/>' +
      eventMarks(s, LEFT, W - LEFT - 4, 6, H - 24) +
      '<text class="ax" x="' + LEFT + '" y="' + (H - 4) + '">' + fmtTime(s.start) + '</text>' +
      '<text class="ax" x="' + (W - 4) + '" y="' + (H - 4) + '" text-anchor="end">' + fmtTime(s.end) + '</text></svg>' +
      '<p class="hint">min ' + min + ' &middot; avg ' + Math.round(sum / pts.length) + ' &middot; max ' + max + ' ' + unit + '</p>';
  }

  // Every measured series on one plot, each scaled to its own range so the shapes line up in time
  var OVERLAY = [
    { f: 'm', name: 'Movement', color: '#4dabf7', unit: '', keepZero: true },
    { f: 'hr', name: 'Heart rate', color: '#ff6b6b', unit: ' bpm' },
    { f: 'br', name: 'Breathing', color: '#20c997', unit: '/min' },
    { f: 'o2', name: 'SpO2', color: '#9775fa', unit: '%' },
    { f: 'hrv', name: 'HRV', color: '#a9e34b', unit: ' ms' },
    { f: 'n', name: 'Noise', color: '#e0a800', unit: ' dB' },
    { f: 'g', name: 'Blood sugar', color: '#f783ac', unit: ' mg/dL' }
  ];

  function overlaySvg(s) {
    var W = 320, H = 130, LEFT = 6, plotW = W - LEFT - 4, top = 6, plotH = H - 24;
    var span = Math.max(s.end - s.start, 1), lines = '', legend = [];
    OVERLAY.forEach(function (o) {
      var pts = s.samples.filter(function (p) { return has(p, o.f, o.keepZero); });
      if (pts.length < 2) return;
      var min = Infinity, max = -Infinity;
      pts.forEach(function (p) { min = Math.min(min, p[o.f]); max = Math.max(max, p[o.f]); });
      var smooth = smoothValues(pts.map(function (p) { return p[o.f]; }));
      var smin = Math.min.apply(null, smooth), smax = Math.max.apply(null, smooth);
      var xs = pts.map(function (p) { return LEFT + (p.t - s.start) / span * plotW; });
      var ys = smooth.map(function (v) { return smax === smin ? top + plotH / 2 : top + (1 - (v - smin) / (smax - smin)) * plotH; });
      lines += '<path d="' + curvePath(xs, ys, top, top + plotH) + '" fill="none" stroke="' + o.color +
        '" stroke-width="1.5" stroke-linejoin="round" opacity="0.9"/>';
      legend.push('<span style="color:' + o.color + '">&#9679;</span> ' + o.name + ' ' + min + '&ndash;' + max + o.unit);
    });
    if (legend.length < 2) return '<p class="hint">Not enough data to overlay.</p>';
    return '<svg viewBox="0 0 ' + W + ' ' + H + '" width="100%">' +
      '<rect class="plot" x="' + LEFT + '" y="' + top + '" width="' + plotW + '" height="' + plotH + '"/>' + lines +
      eventMarks(s, LEFT, plotW, top, plotH) +
      '<text class="ax" x="' + LEFT + '" y="' + (H - 4) + '">' + fmtTime(s.start) + '</text>' +
      '<text class="ax" x="' + (W - 4) + '" y="' + (H - 4) + '" text-anchor="end">' + fmtTime(s.end) + '</text></svg>' +
      '<p class="hint">' + legend.join(' &nbsp; ') + '<br>Each line is scaled to its own range.</p>';
  }

  // Settings-page graphs for one session
  function sessionGraphs(s) {
    var hasLight = s.samples.some(function (p) { return p.l > 0; });
    return '<h3>Sleep stages</h3>' + stepSvg(s, 's', STAGE_ROWS) + alarmLegend(s) +
      '<h3>All graphs together</h3>' + overlaySvg(s) +
      '<h3>Movement</h3>' + lineSvg(s, 'm', '#4dabf7', 'movement', true) +
      '<h3>Heart rate</h3>' + lineSvg(s, 'hr', '#ff6b6b', 'bpm') +
      (s.samples.some(function (p) { return p.br > 0; }) ? '<h3>Breathing rate</h3>' + lineSvg(s, 'br', '#20c997', 'breaths per minute') : '') +
      '<h3>Blood oxygen (SpO2)</h3>' + lineSvg(s, 'o2', '#9775fa', '%') +
      (s.samples.some(function (p) { return p.hrv > 0; }) ? '<h3>HRV (pulse variability)</h3>' + lineSvg(s, 'hrv', '#a9e34b', 'ms RMSSD') : '') +
      (s.samples.some(function (p) { return p.g > 0; }) ? '<h3>Blood sugar (xDrip)</h3>' + lineSvg(s, 'g', '#f783ac', 'mg/dL') : '') +
      '<h3>Ambient light</h3>' + (hasLight ? stepSvg(s, 'l', LIGHT_ROWS) : '<p class="hint">No light data for this session.</p>') +
      '<h3>Room noise</h3>' + lineSvg(s, 'n', '#e0a800', 'dB');
  }

  function sessionLabel(s) {
    var d = new Date(s.start);
    var day = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'][d.getDay()];
    return day + ' ' + fmtDate(s.start) + ' · ' + fmtTime(s.start) + '–' + fmtTime(s.end) +
      ' (' + fmtDur(s.end - s.start) + ')' + (s.open ? ' · tracking' : '');
  }

  // ---- Markdown + mermaid export ----

  function ganttBlock(s) {
    var merged = [];
    spans(s).forEach(function (sp) {
      var last = merged[merged.length - 1];
      if (last && last.stage === sp.p.s && last.to === sp.from) {
        last.to = sp.to;
      } else {
        merged.push({ stage: sp.p.s, from: sp.from, to: sp.to });
      }
    });
    var out = ['```mermaid', 'gantt', '    title Sleep stages', '    dateFormat YYYY-MM-DD HH:mm',
      '    axisFormat %H:%M'];
    STAGE_ROWS.forEach(function (r) {
      var segs = merged.filter(function (m) { return m.stage === r.value && m.to > m.from; });
      if (!segs.length) return;
      out.push('    section ' + r.name);
      segs.forEach(function (m) {
        out.push('    ' + r.name + ' :' + fmtStamp(m.from) + ', ' + fmtStamp(m.to));
      });
    });
    var ev = alarmEvents(s);
    if (ev.length) {
      out.push('    section Alarm');
      ev.forEach(function (e) {
        out.push('    ' + ALARM_EVENTS[e.a].name + ' :milestone, ' + fmtStamp(e.t) + ', 0m');
      });
    }
    out.push('```');
    return out.join('\n');
  }

  // Resample a field to <= ~24 evenly spaced points (15-minute multiples), filling gaps
  function series(s, field, keepZero) {
    var span = s.end - s.start;
    var step = Math.max(15 * MIN, Math.ceil(span / 24 / (15 * MIN)) * 15 * MIN);
    var n = Math.max(Math.ceil(span / step), 1);
    var sums = [], counts = [];
    for (var i = 0; i < n; i++) { sums.push(0); counts.push(0); }
    s.samples.forEach(function (p) {
      if (has(p, field, keepZero)) {
        var i2 = Math.min(Math.floor((p.t - s.start) / step), n - 1);
        sums[i2] += p[field]; counts[i2]++;
      }
    });
    var firstData = -1;
    for (var k = 0; k < n; k++) { if (counts[k]) { firstData = k; break; } }
    if (firstData < 0) return null;
    var values = [], labels = [], prev = sums[firstData] / counts[firstData];
    for (var j = 0; j < n; j++) {
      if (counts[j]) prev = sums[j] / counts[j]; // gaps carry the last reading; a leading gap takes the first
      values.push(Math.round(prev));
      labels.push('"' + fmtTime(s.start + j * step) + '"');
    }
    return { values: values, labels: labels };
  }

  function chartBlock(s, field, title, axis, lo, hi, keepZero) {
    var d = series(s, field, keepZero);
    if (!d) return '';
    var min = Math.min.apply(null, d.values), max = Math.max.apply(null, d.values);
    // Callers pass fixed bounds (light: 0-4) or null to fit the data to multiples of 5
    if (lo === null) lo = Math.floor(min / 5) * 5;
    if (hi === null) hi = Math.max(Math.ceil(max / 5) * 5, lo + 5);
    return ['```mermaid', 'xychart-beta', '    title "' + title + '"',
      '    x-axis [' + d.labels.join(', ') + ']',
      '    y-axis "' + axis + '" ' + lo + ' --> ' + hi,
      '    line [' + d.values.join(', ') + ']', '```'].join('\n');
  }

  function exportMarkdown(sessions, rangeLabel, now, opts) {
    var includeClips = !!(opts && opts.includeClips);
    var out = ['# SleepSense export', '',
      '**Range:** ' + rangeLabel + ' \u00b7 **Sessions:** ' + sessions.length +
      ' \u00b7 **Generated:** ' + fmtStamp(now), ''];
    if (!sessions.length) {
      out.push('No sleep sessions in this range.');
      return out.join('\n') + '\n';
    }
    out.push('## Summary', '',
      '| Date | Time | Duration | Awake | Light | Deep | REM | Avg HR | Avg noise | Snoozes |',
      '| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |');
    sessions.forEach(function (s) {
      var m = summarize(s);
      out.push('| ' + fmtDate(s.start) + ' | ' + fmtTime(s.start) + '–' + fmtTime(s.end) +
        ' | ' + fmtDur(m.duration) + ' | ' + m.awake + 'm | ' + m.light + 'm | ' + m.deep + 'm | ' +
        m.rem + 'm | ' + (m.avgHr ? m.avgHr + ' bpm' : '-') + ' | ' + (m.avgNoise ? m.avgNoise + ' dB' : '-') + ' | ' +
        (m.snoozes ? m.snoozes + ' (' + m.snoozeMin + ' min)' : '-') + ' |');
    });
    out.push('');
    sessions.slice().reverse().forEach(function (s) {
      out.push('## ' + sessionLabel(s), '');
      if (alarmEvents(s).length) out.push('**Alarm:** ' + alarmText(s), '');
      out.push(ganttBlock(s), '');
      [chartBlock(s, 'm', 'Movement (accelerometer activity)', 'activity', 0, null, true),
        chartBlock(s, 'hr', 'Heart rate', 'bpm', null, null),
        chartBlock(s, 'br', 'Breathing rate (chest)', 'breaths/min', null, null),
        chartBlock(s, 'o2', 'Blood oxygen (lowest SpO2 per interval)', '%', null, 100),
        chartBlock(s, 'hrv', 'HRV (RMSSD of the oximeter pulse)', 'ms', null, null),
        chartBlock(s, 'g', 'Blood sugar (xDrip, mean per interval)', 'mg/dL', null, null),
        chartBlock(s, 'l', 'Ambient light level (1 dark to 4 bright)', 'level', 0, 4),
        chartBlock(s, 'n', 'Room noise', 'dB', null, null)].forEach(function (block) {
        if (block) out.push(block, '');
      });
      if (includeClips && s.clips && s.clips.length) {
        out.push('### Noise recordings', '');
        s.clips.forEach(function (c) {
          var meta = [];
          if (c.peakDb !== undefined && c.peakDb !== null) meta.push('peak ' + c.peakDb + ' dB');
          if (c.sec) meta.push(c.sec + 's');
          var detail = meta.length ? ' (' + meta.join(' \u00b7 ') + ')' : '';
          out.push('- ' + fmtTimeSec(c.t) + detail + ' — [' + c.file + '](' + c.file + ')');
        });
        out.push('');
      }
    });
    return out.join('\n');
  }

  return {
    fmtDate: fmtDate,
    fmtStamp: fmtStamp,
    sessionLabel: sessionLabel,
    sessionStats: sessionStats,
    sessionGraphs: sessionGraphs,
    exportMarkdown: exportMarkdown
  };
}

module.exports = reportCore;
