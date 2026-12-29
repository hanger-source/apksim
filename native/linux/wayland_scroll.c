// The Wayland distance can be nonzero even when the accompanying discrete
// step is zero. SDL3 gives the step priority. Read one frame from the same
// display and surface as SDL, leaving event dispatch and all other input to SDL.
#include "wayland_scroll.h"
#include <wayland-client.h>

static struct wl_registry *registry;
static struct wl_surface *surface;
static struct wl_list seats;
static Uint32 scroll_event;

struct seat {
  struct wl_list link;
  uint32_t name;
  struct wl_seat *seat;
  struct wl_pointer *pointer;
  bool focused;
  float x, y;
  uint32_t axis_ms;
  Uint64 axis_ns;
  struct {
    float dx, dy, steps_x, steps_y;
    bool stop;
    enum scroll_unit unit;
  } pending;
};

static void reset(struct seat *s) {
  SDL_zero(s->pending);
  s->pending.unit = UNPHASED_DISTANCE;
}

static void enter(void *data, struct wl_pointer *p, uint32_t serial, struct wl_surface *focus,
                  wl_fixed_t x, wl_fixed_t y) {
  struct seat *s = data;
  s->focused = focus == surface;
  s->x = wl_fixed_to_double(x);
  s->y = wl_fixed_to_double(y);
  reset(s);
}

static void leave(void *data, struct wl_pointer *p, uint32_t serial, struct wl_surface *focus) {
  struct seat *s = data;
  s->focused = false;
  reset(s);
}

static void motion(void *data, struct wl_pointer *p, uint32_t time, wl_fixed_t x, wl_fixed_t y) {
  struct seat *s = data;
  s->x = wl_fixed_to_double(x);
  s->y = wl_fixed_to_double(y);
}

static void button(void *data, struct wl_pointer *p, uint32_t serial, uint32_t time,
                   uint32_t button, uint32_t state) {}

// Use the compositor's sample intervals for Android velocity, even when
// dispatch catches up in a burst. Unsigned subtraction spans the Wayland
// clock's 32-bit wrap. Like SDL, keep the mapped time inside the local clock.
static void axis_time(struct seat *s, uint32_t time) {
  const Uint64 now = SDL_GetTicksNS();
  const uint32_t elapsed = time - s->axis_ms;
  s->axis_ns = s->axis_ns ? SDL_min(s->axis_ns + SDL_MS_TO_NS(elapsed), now) : now;
  s->axis_ms = time;
}

static void axis(void *data, struct wl_pointer *p, uint32_t time, uint32_t which, wl_fixed_t distance) {
  struct seat *s = data;
  axis_time(s, time);
  if (which == WL_POINTER_AXIS_HORIZONTAL_SCROLL) s->pending.dx += wl_fixed_to_double(distance);
  if (which == WL_POINTER_AXIS_VERTICAL_SCROLL) s->pending.dy += wl_fixed_to_double(distance);
}

static void source(void *data, struct wl_pointer *p, uint32_t kind) {
  struct seat *s = data;
  switch (kind) {
    case WL_POINTER_AXIS_SOURCE_WHEEL:
    case WL_POINTER_AXIS_SOURCE_WHEEL_TILT: s->pending.unit = WHEEL_STEPS; break;
    case WL_POINTER_AXIS_SOURCE_FINGER: s->pending.unit = FINGER_DISTANCE; break;
    default: s->pending.unit = SURFACE_DISTANCE;
  }
}

static void stop(void *data, struct wl_pointer *p, uint32_t time, uint32_t which) {
  struct seat *s = data;
  axis_time(s, time);
  s->pending.stop = true;
}

static void steps(struct seat *s, uint32_t which, float value) {
  if (which == WL_POINTER_AXIS_HORIZONTAL_SCROLL) s->pending.steps_x += value;
  if (which == WL_POINTER_AXIS_VERTICAL_SCROLL) s->pending.steps_y += value;
}

static void discrete(void *data, struct wl_pointer *p, uint32_t which, int32_t count) {
  steps(data, which, count);
}

static void value120(void *data, struct wl_pointer *p, uint32_t which, int32_t value) {
  steps(data, which, value / 120.f);
}

static void send_frame(Uint64 timestamp, struct scroll_frame frame) {
  struct scroll_frame *copy = SDL_malloc(sizeof *copy);
  if (!copy) return;
  *copy = frame;
  SDL_Event e = { .user = { .type = scroll_event, .timestamp = timestamp, .data1 = copy } };
  if (!SDL_PushEvent(&e)) SDL_free(copy);
}

static void frame(void *data, struct wl_pointer *p) {
  struct seat *s = data;
  if (s->focused) {
    enum scroll_unit unit = s->pending.unit;
    bool wheel = unit == WHEEL_STEPS && (s->pending.steps_x || s->pending.steps_y);
    float x = wheel ? s->pending.steps_x : s->pending.dx;
    float y = wheel ? s->pending.steps_y : s->pending.dy;
    if (unit == WHEEL_STEPS && !wheel) unit = SURFACE_DISTANCE;
    if (x || y) send_frame(s->axis_ns, (struct scroll_frame){s->x, s->y, x, y, unit});
    if (s->pending.stop) send_frame(s->axis_ns, (struct scroll_frame){s->x, s->y, 0, 0, FINGER_STOP});
  }
  reset(s);
}

static const struct wl_pointer_listener input = {
  .enter = enter, .leave = leave, .motion = motion, .button = button, .axis = axis,
  .frame = frame, .axis_source = source, .axis_stop = stop,
  .axis_discrete = discrete, .axis_value120 = value120
};

static void capabilities(void *data, struct wl_seat *seat, uint32_t caps) {
  struct seat *s = data;
  if (caps & WL_SEAT_CAPABILITY_POINTER) {
    if (s->pointer) return;
    s->pointer = wl_seat_get_pointer(seat);
    wl_pointer_add_listener(s->pointer, &input, s);
  } else if (s->pointer) {
    wl_pointer_release(s->pointer);
    s->pointer = NULL;
    s->focused = false;
  }
}

static void name(void *data, struct wl_seat *seat, const char *label) {}
static const struct wl_seat_listener seat_listener = {capabilities, name};

static void add(void *data, struct wl_registry *r, uint32_t id, const char *type, uint32_t version) {
  if (SDL_strcmp(type, wl_seat_interface.name) || version < WL_POINTER_FRAME_SINCE_VERSION) return;
  struct seat *s = SDL_calloc(1, sizeof *s);
  if (!s) return;
  s->name = id;
  s->seat = wl_registry_bind(r, id, &wl_seat_interface, SDL_min(version, WL_POINTER_AXIS_VALUE120_SINCE_VERSION));
  wl_seat_add_listener(s->seat, &seat_listener, s);
  wl_list_insert(&seats, &s->link);
}

static void release(struct seat *s) {
  if (s->pointer) wl_pointer_release(s->pointer);
  wl_seat_release(s->seat);
  wl_list_remove(&s->link);
  SDL_free(s);
}

static void removed(void *data, struct wl_registry *r, uint32_t id) {
  struct seat *s;
  wl_list_for_each(s, &seats, link) {
    if (s->name == id) {
      release(s);
      return;
    }
  }
}

bool wayland_scroll_open(SDL_Window *window) {
  static const struct wl_registry_listener globals = {add, removed};
  SDL_PropertiesID props = SDL_GetWindowProperties(window);
  struct wl_display *display = SDL_GetPointerProperty(props, SDL_PROP_WINDOW_WAYLAND_DISPLAY_POINTER, NULL);
  surface = SDL_GetPointerProperty(props, SDL_PROP_WINDOW_WAYLAND_SURFACE_POINTER, NULL);
  if (!display || !surface) return SDL_SetError("Wayland display or window surface missing");
  scroll_event = SDL_RegisterEvents(1);
  if (!scroll_event) return false;
  wl_list_init(&seats);
  registry = wl_display_get_registry(display);
  if (!registry || wl_registry_add_listener(registry, &globals, NULL) < 0 ||
      wl_display_roundtrip(display) < 0) return SDL_SetError("Wayland input registry unavailable");
  if (wl_list_empty(&seats)) return SDL_SetError("No frame-capable Wayland seat");
  return true;
}

bool wayland_scroll_take(const SDL_Event *event, struct scroll_frame *out) {
  if (event->type != scroll_event || !event->user.data1) return false;
  *out = *(struct scroll_frame *)event->user.data1;
  SDL_free(event->user.data1);
  return true;
}

void wayland_scroll_close(void) {
  if (!registry) return;
  struct seat *s, *next;
  wl_list_for_each_safe(s, next, &seats, link) release(s);
  wl_registry_destroy(registry);
  registry = NULL;
  surface = NULL;
  SDL_Event e;
  while (SDL_PeepEvents(&e, 1, SDL_GETEVENT, scroll_event, scroll_event) == 1) SDL_free(e.user.data1);
}
