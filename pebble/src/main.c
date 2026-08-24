/*
 * Phone Finder - Pebble 2 App
 * Radar-style phone locator
 * Receives BLE RSSI from Android companion via AppMessage
 * Displays radar and 0-100 strength meter
 */

#include <pebble.h>

// AppMessage keys (must match package.json)
#define KEY_RSSI       0
#define KEY_STRENGTH   1
#define KEY_STATUS     2
#define KEY_DIRECTION  3

// Status codes from Android companion
#define STATUS_DISCONNECTED  0
#define STATUS_SEARCHING     1
#define STATUS_FOUND         2
#define STATUS_PHONE_OFFLINE 3

// Display dimensions (Pebble 2: 144x168)
#define SCREEN_W 144
#define SCREEN_H 168

// Layout: title at top, radar centered, strength at bottom
#define TITLE_H    16
#define STRENGTH_H 20
#define RADAR_TOP    TITLE_H
#define RADAR_BOTTOM  (SCREEN_H - STRENGTH_H)
#define RADAY_CENTER_Y ((RADAR_TOP + RADAR_BOTTOM) / 2)  // 92
#define CENTER_X  (SCREEN_W / 2)  // 72

// Radar circle — smaller, properly centered
#define MAX_RADIUS 48
#define NUM_RINGS  4

// ---- Global state ----
static Window *s_main_window;
static Layer *s_radar_layer;
static TextLayer *s_title_text;
static TextLayer *s_strength_text;

static int s_rssi = -100;
static int s_strength = 0;
static int s_status = STATUS_SEARCHING;
static int s_direction = 0;
static int s_prev_strength = 0;

static int s_anim_phase = 0;
static AppTimer *s_anim_timer = NULL;
static AppTimer *s_vibe_timer = NULL;

// ---- Utility: map RSSI to 0-100 strength ----
static int rssi_to_strength(int rssi) {
  if (rssi <= -100) return 0;
  if (rssi >= -40) return 100;
  return (rssi + 100) * 100 / 60;
}

// ---- Radar layer draw callback ----
static void radar_draw(Layer *layer, GContext *ctx) {
  GRect bounds = layer_get_bounds(layer);

  // Clear background to white
  graphics_context_set_fill_color(ctx, GColorWhite);
  graphics_fill_rect(ctx, bounds, 0, GCornerNone);

  int cx = CENTER_X;
  int cy = RADAY_CENTER_Y;

  // Draw concentric radar rings
  graphics_context_set_stroke_color(ctx, GColorBlack);
  for (int i = 1; i <= NUM_RINGS; i++) {
    int radius = (MAX_RADIUS * i) / NUM_RINGS;
    graphics_context_set_stroke_width(ctx, (i == NUM_RINGS) ? 2 : 1);
    graphics_draw_circle(ctx, GPoint(cx, cy), radius);
  }

  // Draw crosshair lines through center
  graphics_context_set_stroke_width(ctx, 1);
  graphics_draw_line(ctx, GPoint(cx - MAX_RADIUS, cy), GPoint(cx + MAX_RADIUS, cy));
  graphics_draw_line(ctx, GPoint(cx, cy - MAX_RADIUS), GPoint(cx, cy + MAX_RADIUS));

  // Draw diagonal crosshair lines
  int diag = MAX_RADIUS * 707 / 1000;
  graphics_draw_line(ctx, GPoint(cx - diag, cy - diag), GPoint(cx + diag, cy + diag));
  graphics_draw_line(ctx, GPoint(cx - diag, cy + diag), GPoint(cx + diag, cy - diag));

  // Draw filled strength circle
  int filled_radius = (MAX_RADIUS * s_strength) / 100;
  if (filled_radius > 0) {
    graphics_context_set_fill_color(ctx, GColorBlack);
    graphics_fill_circle(ctx, GPoint(cx, cy), filled_radius);
    int inner_radius = filled_radius - 4;
    if (inner_radius > 2) {
      graphics_context_set_fill_color(ctx, GColorWhite);
      graphics_fill_circle(ctx, GPoint(cx, cy), inner_radius);
    }
  }

  // Draw pulsing outer ring when signal found
  if (s_status == STATUS_FOUND || s_strength > 0) {
    int pulse_radius = MAX_RADIUS + (s_anim_phase % 6);
    graphics_context_set_stroke_width(ctx, 2);
    graphics_draw_circle(ctx, GPoint(cx, cy), pulse_radius);
  }

  // Draw center dot
  graphics_context_set_fill_color(ctx, GColorBlack);
  graphics_fill_circle(ctx, GPoint(cx, cy), 3);
  graphics_context_set_fill_color(ctx, GColorWhite);
  graphics_fill_circle(ctx, GPoint(cx, cy), 1);

  // Draw signal waves when searching
  if (s_status == STATUS_SEARCHING) {
    int wave = s_anim_phase % 16;
    if (wave < MAX_RADIUS) {
      graphics_context_set_stroke_width(ctx, 1);
      graphics_draw_circle(ctx, GPoint(cx, cy), wave);
    }
  }

  // Draw tick marks on outer ring
  graphics_context_set_stroke_width(ctx, 2);
  for (int angle = 0; angle < 360; angle += 30) {
    int32_t rad = angle * TRIG_MAX_ANGLE / 360;
    int x1 = cx + sin_lookup(rad) * MAX_RADIUS / TRIG_MAX_RATIO;
    int y1 = cy - cos_lookup(rad) * MAX_RADIUS / TRIG_MAX_RATIO;
    int x2 = cx + sin_lookup(rad) * (MAX_RADIUS - 5) / TRIG_MAX_RATIO;
    int y2 = cy - cos_lookup(rad) * (MAX_RADIUS - 5) / TRIG_MAX_RATIO;
    graphics_draw_line(ctx, GPoint(x1, y1), GPoint(x2, y2));
  }
}

// ---- Animation timer callback ----
static void anim_timer_callback(void *data) {
  s_anim_phase++;
  layer_mark_dirty(s_radar_layer);
  s_anim_timer = app_timer_register(100, anim_timer_callback, NULL);
}

// ---- Vibration logic ----
static void vibe_timer_callback(void *data) {
  if (s_status == STATUS_FOUND && s_strength >= 80) {
    vibes_short_pulse();
    s_vibe_timer = app_timer_register(300, vibe_timer_callback, NULL);
  } else if (s_strength >= 50) {
    vibes_short_pulse();
    s_vibe_timer = app_timer_register(800, vibe_timer_callback, NULL);
  } else if (s_strength >= 20) {
    vibes_short_pulse();
    s_vibe_timer = app_timer_register(2000, vibe_timer_callback, NULL);
  } else if (s_status == STATUS_SEARCHING) {
    vibes_short_pulse();
    s_vibe_timer = app_timer_register(4000, vibe_timer_callback, NULL);
  }
}

// ---- Update UI text ----
static void update_text() {
  static char strength_buf[16];
  if (s_strength > 0) {
    snprintf(strength_buf, sizeof(strength_buf), "%d/100", s_strength);
  } else {
    snprintf(strength_buf, sizeof(strength_buf), "--/100");
  }
  text_layer_set_text(s_strength_text, strength_buf);
}

// ---- Send message to phone (find phone button) ----
static void send_find_phone_to_phone(void) {
  DictionaryIterator *iter;
  app_message_outbox_begin(&iter);
  if (iter == NULL) return;
  dict_write_int16(iter, KEY_STATUS, STATUS_FOUND);
  app_message_outbox_send();
}

// ---- Button click handlers ----
static void select_click_handler(ClickRecognizerRef recognizer, void *context) {
  send_find_phone_to_phone();
  vibes_double_pulse();
}
static void up_click_handler(ClickRecognizerRef recognizer, void *context) {
  send_find_phone_to_phone();
  vibes_double_pulse();
}
static void down_click_handler(ClickRecognizerRef recognizer, void *context) {
  send_find_phone_to_phone();
  vibes_double_pulse();
}

static void click_config_provider(void *context) {
  window_single_click_subscribe(BUTTON_ID_UP, up_click_handler);
  window_single_click_subscribe(BUTTON_ID_SELECT, select_click_handler);
  window_single_click_subscribe(BUTTON_ID_DOWN, down_click_handler);
}

// ---- AppMessage received ----
static void inbox_received_callback(DictionaryIterator *iterator, void *context) {
  Tuple *t = dict_read_first(iterator);
  int new_rssi = s_rssi;
  int new_strength = s_strength;
  int new_status = s_status;

  while (t != NULL) {
    switch (t->key) {
      case KEY_RSSI:       new_rssi = t->value->int16; break;
      case KEY_STRENGTH:   new_strength = t->value->int16; break;
      case KEY_STATUS:     new_status = t->value->int16; break;
      case KEY_DIRECTION:  break;
    }
    t = dict_read_next(iterator);
  }

  if (new_strength != s_strength) {
    s_direction = (new_strength > s_strength) ? 1 : -1;
  }
  if (new_strength == s_strength && new_rssi != s_rssi) {
    new_strength = rssi_to_strength(new_rssi);
    s_direction = (new_strength > s_strength) ? 1 : (new_strength < s_strength) ? -1 : 0;
  }

  s_prev_strength = s_strength;
  s_rssi = new_rssi;
  s_strength = new_strength;
  s_status = new_status;

  if (s_vibe_timer) { app_timer_cancel(s_vibe_timer); s_vibe_timer = NULL; }
  vibe_timer_callback(NULL);

  update_text();
  layer_mark_dirty(s_radar_layer);
}

static void inbox_dropped_callback(AppMessageResult reason, void *context) {}
static void outbox_sent_callback(DictionaryIterator *iterator, void *context) {}
static void outbox_failed_callback(DictionaryIterator *iterator, AppMessageResult reason, void *context) {}

// ---- Window load ----
static void main_window_load(Window *window) {
  Layer *window_layer = window_get_root_layer(window);
  GRect bounds = layer_get_bounds(window_layer);

  // Create radar layer (full screen — draw at absolute coordinates)
  s_radar_layer = layer_create(GRect(0, 0, SCREEN_W, SCREEN_H));
  layer_set_update_proc(s_radar_layer, radar_draw);
  layer_add_child(window_layer, s_radar_layer);

  // Title at top (drawn on top of radar)
  s_title_text = text_layer_create(GRect(0, 0, SCREEN_W, TITLE_H));
  text_layer_set_background_color(s_title_text, GColorWhite);
  text_layer_set_text_color(s_title_text, GColorBlack);
  text_layer_set_font(s_title_text, fonts_get_system_font(FONT_KEY_GOTHIC_14_BOLD));
  text_layer_set_text_alignment(s_title_text, GTextAlignmentCenter);
  text_layer_set_text(s_title_text, "Phone Finder");
  layer_add_child(window_layer, text_layer_get_layer(s_title_text));

  // Strength number at bottom (drawn on top of radar)
  s_strength_text = text_layer_create(GRect(0, SCREEN_H - STRENGTH_H, SCREEN_W, STRENGTH_H));
  text_layer_set_background_color(s_strength_text, GColorWhite);
  text_layer_set_text_color(s_strength_text, GColorBlack);
  text_layer_set_font(s_strength_text, fonts_get_system_font(FONT_KEY_GOTHIC_18_BOLD));
  text_layer_set_text_alignment(s_strength_text, GTextAlignmentCenter);
  text_layer_set_text(s_strength_text, "--/100");
  layer_add_child(window_layer, text_layer_get_layer(s_strength_text));

  window_set_click_config_provider(window, click_config_provider);

  s_anim_timer = app_timer_register(100, anim_timer_callback, NULL);
  s_vibe_timer = app_timer_register(2000, vibe_timer_callback, NULL);
}

// ---- Window unload ----
static void main_window_unload(Window *window) {
  if (s_anim_timer) { app_timer_cancel(s_anim_timer); s_anim_timer = NULL; }
  if (s_vibe_timer) { app_timer_cancel(s_vibe_timer); s_vibe_timer = NULL; }
  layer_destroy(s_radar_layer);
  text_layer_destroy(s_title_text);
  text_layer_destroy(s_strength_text);
}

// ---- Init ----
static void init() {
  app_message_register_inbox_received(inbox_received_callback);
  app_message_register_inbox_dropped(inbox_dropped_callback);
  app_message_register_outbox_sent(outbox_sent_callback);
  app_message_register_outbox_failed(outbox_failed_callback);
  app_message_open(app_message_inbox_size_maximum(), app_message_outbox_size_maximum());

  s_main_window = window_create();
  window_set_window_handlers(s_main_window, (WindowHandlers) {
    .load = main_window_load,
    .unload = main_window_unload,
  });
  window_stack_push(s_main_window, true);
}

// ---- Deinit ----
static void deinit() {
  window_destroy(s_main_window);
}

// ---- Main ----
int main(void) {
  init();
  app_event_loop();
  deinit();
}
