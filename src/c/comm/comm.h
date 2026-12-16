#pragma once
#include <pebble.h>
#include "../model/sleep_types.h"

//! Initialize AppMessage communication with phone companion
void comm_init(void);

//! Tear down communication
void comm_deinit(void);

//! Broadcast current sleep session stats to phone companion
void comm_send_session_update(const SleepSession *session);

//! Start a voice dream journal note using Pebble microphone (if supported)
void comm_start_voice_journal(void);

//! Sends one chunk of the chest breathing test: a sequence number, then x, y, z (milli-g) per sample
void comm_send_chest(uint8_t seq, const int16_t axes[][3], uint8_t count);

//! Asks the phone to sync now (alarm, history, status) instead of at its next scheduled check
void comm_request_refresh(void);

//! Sends the 1-5 star rating of the night that just ended
void comm_send_rating(uint8_t stars);

//! The night was left unrated: tells the phone not to wait for a rating
void comm_skip_rating(void);
