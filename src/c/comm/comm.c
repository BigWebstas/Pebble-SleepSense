#include "comm.h"
#include "../engine/sleep_engine.h"
#include "../engine/smart_alarm.h"
#include "../ui/ui_main.h"
#include <message_keys.auto.h>

#if defined(PBL_MICROPHONE)
static DictationSession *s_dictation_session = NULL;

static void prv_dictation_callback(DictationSession *session, DictationSessionStatus status,
                                   char *transcription, void *context) {
  if (status == DictationSessionStatusSuccess && transcription) {
    APP_LOG(APP_LOG_LEVEL_INFO, "Voice Journal: %s", transcription);
    DictionaryIterator *out_iter;
    AppMessageResult result = app_message_outbox_begin(&out_iter);
    if (result == APP_MSG_OK && out_iter) {
      dict_write_cstring(out_iter, MESSAGE_KEY_VOICE_NOTE_TRANSCRIPT, transcription);
      app_message_outbox_send();
    }
  } else {
    APP_LOG(APP_LOG_LEVEL_INFO, "Dictation ended or aborted with status: %d", status);
  }

  if (s_dictation_session) {
    dictation_session_destroy(s_dictation_session);
    s_dictation_session = NULL;
  }
}
#endif

static void prv_inbox_received(DictionaryIterator *iter, void *context) {
  // 1. Phone mic ambient sound sample
  Tuple *sound_tuple = dict_find(iter, MESSAGE_KEY_PHONE_SOUND_SAMPLE);
  if (sound_tuple) {
    uint8_t sound = sound_tuple->value->uint8;
    sleep_engine_update_sound(sound);
  }

  // Start tracking on request of the phone (the Android widget)
  Tuple *start_cmd = dict_find(iter, MESSAGE_KEY_COMMAND_START_TRACKING);
  if (start_cmd && start_cmd->value->uint8 != 0 && !sleep_engine_is_tracking()) {
    sleep_engine_start_session();
  }

  // Stop tracking on request of the phone (the Android app's button)
  Tuple *stop_cmd = dict_find(iter, MESSAGE_KEY_COMMAND_STOP_TRACKING);
  if (stop_cmd && stop_cmd->value->uint8 != 0 && sleep_engine_is_tracking()) {
    sleep_engine_stop_session();
  }

  // The breathing rate the phone worked out from the chest samples (0: no reading)
  Tuple *breathing = dict_find(iter, MESSAGE_KEY_BREATHING_RATE);
  if (breathing) {
    sleep_engine_set_breathing(breathing->value->uint8);
    ui_main_set_breathing(breathing->value->uint8);
  }

  // Chest breathing rate on or off, on request of the phone
  Tuple *chest_cmd = dict_find(iter, MESSAGE_KEY_COMMAND_CHEST_CAPTURE);
  if (chest_cmd) {
    sleep_engine_set_chest_capture(chest_cmd->value->uint8 != 0);
  }

  // 2. Sensor toggles (always sent together)
  Tuple *light_en = dict_find(iter, MESSAGE_KEY_SENSOR_LIGHT_ENABLED);
  Tuple *mic_en = dict_find(iter, MESSAGE_KEY_SENSOR_MIC_ENABLED);
  Tuple *hr_en = dict_find(iter, MESSAGE_KEY_SENSOR_HR_ENABLED);
  if (light_en && mic_en && hr_en) {
    sleep_engine_set_sensors(light_en->value->uint8 != 0, mic_en->value->uint8 != 0,
                             hr_en->value->uint8 != 0);
  }

  // 3. Alarm configuration
  Tuple *target_h = dict_find(iter, MESSAGE_KEY_ALARM_TARGET_HOUR);
  Tuple *target_m = dict_find(iter, MESSAGE_KEY_ALARM_TARGET_MIN);
  if (target_h && target_m) {
    smart_alarm_set_target(target_h->value->uint8, target_m->value->uint8);
  }

  Tuple *smart_win = dict_find(iter, MESSAGE_KEY_SMART_WINDOW_MIN);
  if (smart_win) {
    SmartAlarmSettings *settings = smart_alarm_get_settings();
    settings->window_minutes = smart_win->value->uint8;
  }

  Tuple *snooze_min = dict_find(iter, MESSAGE_KEY_SNOOZE_MINUTES);
  if (snooze_min) {
    smart_alarm_set_snooze_minutes(snooze_min->value->uint8);
  }

  Tuple *smart_en = dict_find(iter, MESSAGE_KEY_SMART_ALARM_ENABLED);
  if (smart_en) {
    SmartAlarmSettings *settings = smart_alarm_get_settings();
    settings->enabled = (smart_en->value->uint8 != 0);
  }

  smart_alarm_sync_wakeup(); // the alarm may have changed, and the app may be closed before the next minute

  // Tell the phone what the watch now has, so it can stop sending the settings again
  if (target_h || smart_win || snooze_min || smart_en) {
    ui_main_update(sleep_engine_get_session()); // show the new alarm at once
    comm_send_session_update(sleep_engine_get_session());
  }
}

static void prv_inbox_dropped(AppMessageResult reason, void *context) {
  APP_LOG(APP_LOG_LEVEL_WARNING, "AppMessage inbox dropped: %d", reason);
}

// Updates the phone never got, counted since the app started and reported with every update so a
// gap in the phone's history can be told apart from a quiet link
static uint16_t s_send_fails = 0; // sent, but the phone did not take it
static uint16_t s_send_busy = 0;  // not sent: the outbox was busy or the link was down

// The end of the night and its rating are kept and sent again until the phone has them. Minutes the phone
// missed while tracking (the link dropped, or the app was closed and filled them in from Pebble Health) are
// sent afterwards from the watch's epoch history, oldest first, so the phone's graph has no hole.
#define RETRY_FIRST_MS 1000
#define RETRY_MAX_MS 60000
static bool s_idle_unsent = false;    // an update saying "not tracking" that the phone has not confirmed
static uint8_t s_rating_unsent = 0;   // stars not yet confirmed, 0 for none
static AppTimer *s_retry_timer = NULL;
static uint32_t s_retry_ms = RETRY_FIRST_MS;

// Catch-up of missed minutes. Each message carries the session's start and end, then per minute:
// time (u32), stage, light, heart rate, breathing (u8 each), movement (u16), noise (u8); little-endian.
#define PERSIST_KEY_SYNCED 103
#define BACKFILL_PER_MSG 16
#define BACKFILL_EPOCH_BYTES 11
static time_t s_synced_until = 0;     // the newest minute the phone is known to have
static time_t s_backfill_sending = 0; // the newest minute in the catch-up message on its way, 0 for none
static time_t s_live_acked = 0;       // the minute the last confirmed live update carried

static void prv_write_rating(uint8_t stars);

static const SleepEpoch *prv_epoch(const SleepSession *s, uint16_t age) { // age 0 is the newest minute
  return &s->epochs[(s->epoch_head + SLEEP_EPOCH_HISTORY_MAX - 1 - age) % SLEEP_EPOCH_HISTORY_MAX];
}

static time_t prv_synced_floor(const SleepSession *s) {
  return s_synced_until > s->session_start ? s_synced_until : s->session_start;
}

// While tracking the newest minute goes out with the live update, so only older ones are caught up
static uint16_t prv_backfill_min_age(const SleepSession *s) {
  return s->is_tracking ? 1 : 0;
}

// A minute the phone does not have yet: newer than the synced mark and not the one confirmed live
static bool prv_missing(const SleepSession *s, time_t at) {
  return at > prv_synced_floor(s) && at != s_live_acked;
}

static bool prv_backfill_due(void) {
  const SleepSession *s = sleep_engine_get_session();
  if (!s->session_start) return false;
  time_t floor = prv_synced_floor(s);
  for (uint16_t age = prv_backfill_min_age(s); age < s->epoch_count; age++) {
    time_t at = prv_epoch(s, age)->timestamp;
    if (at <= floor) break; // oldest-to-newest order: the rest are older still
    if (prv_missing(s, at)) return true;
  }
  return false;
}

static void prv_set_synced(time_t until) {
  if (until <= s_synced_until) return;
  s_synced_until = until;
  persist_write_int(PERSIST_KEY_SYNCED, (int32_t)until);
}

static void prv_put_u32(uint8_t *p, uint32_t v) {
  p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24;
}

static void prv_schedule_retry(void);

static void prv_send_backfill(void) {
  if (s_backfill_sending || !prv_backfill_due()) return;
  const SleepSession *s = sleep_engine_get_session();
  DictionaryIterator *out_iter;
  if (app_message_outbox_begin(&out_iter) != APP_MSG_OK || !out_iter) {
    prv_schedule_retry();
    return;
  }
  uint8_t bytes[8 + BACKFILL_PER_MSG * BACKFILL_EPOCH_BYTES];
  prv_put_u32(&bytes[0], (uint32_t)s->session_start);
  prv_put_u32(&bytes[4], (uint32_t)s->session_end);
  size_t len = 8;
  time_t newest = 0;
  uint16_t n = 0;
  for (int age = s->epoch_count - 1; age >= prv_backfill_min_age(s) && n < BACKFILL_PER_MSG; age--) {
    const SleepEpoch *e = prv_epoch(s, age);
    if (!prv_missing(s, e->timestamp)) continue;
    uint8_t *p = &bytes[len];
    prv_put_u32(p, (uint32_t)e->timestamp);
    p[4] = (uint8_t)e->stage;
    p[5] = e->light_level;
    p[6] = e->heart_rate;
    p[7] = e->breathing;
    p[8] = e->vmc & 0xff;
    p[9] = e->vmc >> 8;
    p[10] = e->sound_level;
    len += BACKFILL_EPOCH_BYTES;
    newest = e->timestamp;
    n++;
  }
  dict_write_data(out_iter, MESSAGE_KEY_BACKFILL_SAMPLES, bytes, len);
  if (app_message_outbox_send() == APP_MSG_OK) {
    s_backfill_sending = newest;
  } else {
    prv_schedule_retry();
  }
}

static void prv_retry(void *context) {
  s_retry_timer = NULL;
  if (s_idle_unsent) {
    comm_send_session_update(sleep_engine_get_session()); // first: a rating needs a finished night
  } else if (s_rating_unsent) {
    prv_write_rating(s_rating_unsent);
  } else {
    prv_send_backfill();
  }
}

// Nothing is retried while the phone is out of reach: reconnecting starts it all again at once
static void prv_schedule_retry(void) {
  if (s_retry_timer || (!s_idle_unsent && !s_rating_unsent && !prv_backfill_due())) return;
  if (!connection_service_peek_pebble_app_connection()) return;
  s_retry_timer = app_timer_register(s_retry_ms, prv_retry, NULL);
  s_retry_ms = s_retry_ms * 2 > RETRY_MAX_MS ? RETRY_MAX_MS : s_retry_ms * 2;
}

// Whether the app is in front or covered (by a notification, say), so the phone can show it live
static bool s_focus_unsent = false;
static bool s_in_focus = true;
static AppTimer *s_focus_timer = NULL;

static void prv_send_focus(void *context) {
  s_focus_timer = NULL;
  if (!s_focus_unsent) return;
  DictionaryIterator *out_iter;
  if (app_message_outbox_begin(&out_iter) == APP_MSG_OK && out_iter) {
    dict_write_uint8(out_iter, MESSAGE_KEY_WATCH_FOCUS, s_in_focus ? 1 : 0);
    if (app_message_outbox_send() == APP_MSG_OK) {
      s_focus_unsent = false;
      return;
    }
  }
  s_focus_timer = app_timer_register(500, prv_send_focus, NULL); // the outbox was busy: shortly again
}

static void prv_focus_changed(bool in_focus) {
  s_in_focus = in_focus;
  s_focus_unsent = true;
  if (!s_focus_timer) prv_send_focus(NULL);
}

static void prv_connection_changed(bool connected) {
  APP_LOG(APP_LOG_LEVEL_INFO, "Phone %s", connected ? "connected" : "disconnected");
  if (s_retry_timer) {
    app_timer_cancel(s_retry_timer);
    s_retry_timer = NULL;
  }
  s_retry_ms = RETRY_FIRST_MS;
  s_backfill_sending = 0; // a catch-up message cut off by the drop is sent again
  if (connected) {
    // Tell the phone where things stand now; once it has that, the missed minutes follow
    comm_send_session_update(sleep_engine_get_session());
  }
}

static void prv_outbox_failed(DictionaryIterator *iter, AppMessageResult reason, void *context) {
  if (s_send_fails < UINT16_MAX) s_send_fails++;
  APP_LOG(APP_LOG_LEVEL_WARNING, "AppMessage outbox failed: %d", reason);
  if (dict_find(iter, MESSAGE_KEY_BACKFILL_SAMPLES)) s_backfill_sending = 0;
  prv_schedule_retry();
}

static void prv_outbox_sent(DictionaryIterator *iter, void *context) {
  s_retry_ms = RETRY_FIRST_MS;
  // A live update while tracking: the phone has the newest minute
  Tuple *live = dict_find(iter, MESSAGE_KEY_TRACKING_ACTIVE);
  const SleepSession *session = sleep_engine_get_session();
  if (live && live->value->uint8 == 1 && session->epoch_count) {
    s_live_acked = prv_epoch(session, 0)->timestamp;
  }
  if (dict_find(iter, MESSAGE_KEY_BACKFILL_SAMPLES)) {
    prv_set_synced(s_backfill_sending);
    s_backfill_sending = 0;
  }
  // Nothing missing below the minute confirmed live: the phone has everything up to it
  if (s_live_acked && !prv_backfill_due()) prv_set_synced(s_live_acked);
  Tuple *tracking = dict_find(iter, MESSAGE_KEY_TRACKING_ACTIVE);
  Tuple *pending = dict_find(iter, MESSAGE_KEY_STATUS_RATING_PENDING);
  if (tracking && tracking->value->uint8 == 0 && pending &&
      (pending->value->uint8 != 0) == sleep_engine_rating_pending()) {
    s_idle_unsent = false;
  }
  if (dict_find(iter, MESSAGE_KEY_SLEEP_RATING)) {
    s_rating_unsent = 0;
    if (!sleep_engine_is_tracking()) {
      sleep_engine_set_rating_pending(false); // the phone can let go of Quiet Time
      s_idle_unsent = true;
    }
  }
  prv_schedule_retry();
}

void comm_init(void) {
  app_message_register_inbox_received(prv_inbox_received);
  app_message_register_inbox_dropped(prv_inbox_dropped);
  app_message_register_outbox_failed(prv_outbox_failed);
  app_message_register_outbox_sent(prv_outbox_sent);

  const uint32_t inbox_size = 256;
  const uint32_t outbox_size = 256;
  app_message_open(inbox_size, outbox_size);

  s_synced_until = persist_exists(PERSIST_KEY_SYNCED) ? (time_t)persist_read_int(PERSIST_KEY_SYNCED) : 0;
  connection_service_subscribe((ConnectionHandlers){ .pebble_app_connection_handler = prv_connection_changed });
  app_focus_service_subscribe_handlers((AppFocusHandlers){ .did_focus = prv_focus_changed });
}

void comm_deinit(void) {
  connection_service_unsubscribe();
  app_focus_service_unsubscribe();
  if (s_focus_timer) {
    app_timer_cancel(s_focus_timer);
    s_focus_timer = NULL;
  }
  app_message_deregister_callbacks();
  if (s_retry_timer) {
    app_timer_cancel(s_retry_timer);
    s_retry_timer = NULL;
  }
#if defined(PBL_MICROPHONE)
  if (s_dictation_session) {
    dictation_session_destroy(s_dictation_session);
    s_dictation_session = NULL;
  }
#endif
}

void comm_request_refresh(void) {
  DictionaryIterator *out_iter;
  if (app_message_outbox_begin(&out_iter) != APP_MSG_OK || !out_iter) {
    return;
  }
  dict_write_uint8(out_iter, MESSAGE_KEY_REFRESH_REQUEST, 1);
  app_message_outbox_send();
}

void comm_send_session_update(const SleepSession *session) {
  if (!session) return;
  s_idle_unsent = !session->is_tracking;
  if (session->is_tracking) s_rating_unsent = 0; // a new night: too late to rate the last one

  DictionaryIterator *out_iter;
  AppMessageResult result = app_message_outbox_begin(&out_iter);
  if (result != APP_MSG_OK || !out_iter) {
    if (s_send_busy < UINT16_MAX) s_send_busy++;
    prv_schedule_retry();
    return;
  }

  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_STATE, (uint8_t)session->current_stage);
  dict_write_uint32(out_iter, MESSAGE_KEY_STATUS_DURATION, session->total_sleep_sec / 60);
  dict_write_uint32(out_iter, MESSAGE_KEY_STATUS_DEEP_DURATION, session->deep_sleep_sec / 60);
  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_LIGHT_LEVEL, (uint8_t)session->current_light);
  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_SOUND_LEVEL, session->current_sound);
  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_CYCLE_COUNT, session->cycle_count);
  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_SLEEP_SCORE, session->sleep_score);
  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_HEART_RATE, session->current_hr);
  dict_write_uint16(out_iter, MESSAGE_KEY_STATUS_VMC, session->current_vmc); // movement (accelerometer)
  dict_write_uint16(out_iter, MESSAGE_KEY_STATUS_SEND_FAILS, s_send_fails);
  dict_write_uint16(out_iter, MESSAGE_KEY_STATUS_SEND_BUSY, s_send_busy);
  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_SNOOZE_COUNT, session->snooze_count);
  dict_write_uint32(out_iter, MESSAGE_KEY_STATUS_SNOOZE_SEC, session->snooze_sec);
  // 0 = quiet, 1 = ringing, 2 = snoozed (the phone turns changes into timeline events)
  uint8_t alarm_state = smart_alarm_is_active() ? 1 : (smart_alarm_get_settings()->snooze_until ? 2 : 0);
  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_ALARM_STATE, alarm_state);
  // The watch owns the alarm settings; report them so the phone's copy (and any companion app)
  // always matches. These reuse the keys the phone uses to set them.
  const SmartAlarmSettings *alarm = smart_alarm_get_settings();
  dict_write_uint8(out_iter, MESSAGE_KEY_ALARM_TARGET_HOUR, alarm->target_hour);
  dict_write_uint8(out_iter, MESSAGE_KEY_ALARM_TARGET_MIN, alarm->target_min);
  dict_write_uint8(out_iter, MESSAGE_KEY_SMART_WINDOW_MIN, alarm->window_minutes);
  dict_write_uint8(out_iter, MESSAGE_KEY_SMART_ALARM_ENABLED, alarm->enabled ? 1 : 0);
  dict_write_uint8(out_iter, MESSAGE_KEY_SNOOZE_MINUTES, alarm->snooze_minutes);
  dict_write_uint8(out_iter, MESSAGE_KEY_TRACKING_ACTIVE, session->is_tracking ? 1 : 0);
  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_QUIET_TIME, quiet_time_is_active() ? 1 : 0);
  dict_write_uint8(out_iter, MESSAGE_KEY_STATUS_RATING_PENDING, sleep_engine_rating_pending() ? 1 : 0);

  if (app_message_outbox_send() != APP_MSG_OK) prv_schedule_retry();
}

void comm_send_chest(uint8_t seq, const int16_t axes[][3], uint8_t count) {
  DictionaryIterator *out_iter;
  AppMessageResult begin = app_message_outbox_begin(&out_iter);
  if (begin != APP_MSG_OK || !out_iter) {
    APP_LOG(APP_LOG_LEVEL_WARNING, "chest chunk %d not sent: %d", seq, begin);
    return; // the gap shows in the sequence numbers
  }
  uint8_t bytes[1 + CHEST_CHUNK_SAMPLES * 3 * sizeof(int16_t)];
  bytes[0] = seq;
  memcpy(&bytes[1], axes, (size_t)count * 3 * sizeof(int16_t)); // little-endian on the watch, as the phone reads it
  dict_write_data(out_iter, MESSAGE_KEY_CHEST_SAMPLES, bytes, 1 + (size_t)count * 3 * sizeof(int16_t));
  app_message_outbox_send();
}

static void prv_write_rating(uint8_t stars) {
  DictionaryIterator *out_iter;
  if (app_message_outbox_begin(&out_iter) != APP_MSG_OK || !out_iter) {
    prv_schedule_retry();
    return;
  }
  dict_write_uint8(out_iter, MESSAGE_KEY_SLEEP_RATING, stars);
  if (app_message_outbox_send() != APP_MSG_OK) prv_schedule_retry();
}

void comm_send_rating(uint8_t stars) {
  s_rating_unsent = stars;
  if (s_idle_unsent) {
    prv_schedule_retry(); // the end of the night goes first
  } else {
    prv_write_rating(stars);
  }
}

void comm_skip_rating(void) {
  sleep_engine_set_rating_pending(false);
  comm_send_session_update(sleep_engine_get_session());
}

void comm_start_voice_journal(void) {
#if defined(PBL_MICROPHONE)
  if (s_dictation_session) {
    dictation_session_destroy(s_dictation_session);
  }
  s_dictation_session = dictation_session_create(512, prv_dictation_callback, NULL);
  if (s_dictation_session) {
    dictation_session_enable_confirmation(s_dictation_session, true);
    dictation_session_start(s_dictation_session);
  } else {
    APP_LOG(APP_LOG_LEVEL_ERROR, "Failed to create DictationSession");
  }
#else
  APP_LOG(APP_LOG_LEVEL_INFO, "Microphone not available on this platform");
#endif
}
