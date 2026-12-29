#pragma once

#include <SDL3/SDL.h>

// Surface positions and distances are in the same window coordinates.
// A tagged wheel instead carries logical wheel steps.
enum scroll_unit { WHEEL_STEPS, SURFACE_DISTANCE, FINGER_DISTANCE, UNPHASED_DISTANCE, FINGER_STOP };
struct scroll_frame {
  float x, y, dx, dy;
  enum scroll_unit unit;
};

bool wayland_scroll_open(SDL_Window *window);
bool wayland_scroll_take(const SDL_Event *event, struct scroll_frame *frame);
void wayland_scroll_close(void);
