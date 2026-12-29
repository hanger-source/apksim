// One window per APK process. Only wake() crosses threads. The Java driver owns
// the two staging buffers, the SDL thread owns the display, textures and input.
#include <jni.h>
#include <SDL3/SDL.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include "wayland_scroll.h"

#define JNI(name) Java_dev_apksim_SdlWindow_##name
enum { DOWN, UP, MOVE, WHEEL, BACK, CLOSE, CHAR_INPUT, KEY, CANCEL = 14,
       SCROLL_PIXELS = 19, PAN, PAN_UNPHASED, PAN_STOP };
enum { FRONT, NOFOCUS, BACKGROUND, MINIMIZED, HIDDEN };
enum { OCCLUDED = 1, VISIBLE, FOCUSED };
static SDL_Window *window;
static SDL_Renderer *renderer;
static SDL_Texture *picture, *top, *bottom;
static int width, height;
static float density;
static bool dirty, pressed, composing, surface_scroll;
static jmethodID on_input, on_exposed;
static SDL_Texture *header;
static int bar, hot, held;
static bool bar_dirty;
static jmethodID paint;

static void error(JNIEnv *env, const char *action) {
  if ((*env)->ExceptionCheck(env)) return;
  char message[768];
  snprintf(message, sizeof message, "SDL %s: %s", action, SDL_GetError());
  jclass type = (*env)->FindClass(env, "java/lang/IllegalStateException");
  if (type) (*env)->ThrowNew(env, type, message);
}

static int exposure(void) {
  SDL_WindowFlags flags = SDL_GetWindowFlags(window);
  if (flags & (SDL_WINDOW_HIDDEN | SDL_WINDOW_MINIMIZED | SDL_WINDOW_OCCLUDED)) return OCCLUDED;
  return flags & SDL_WINDOW_INPUT_FOCUS ? FOCUSED : VISIBLE;
}

static void show(int mode) {
  if (mode == HIDDEN) {
    SDL_HideWindow(window);
    return;
  }
  // A compositor has the final say on activation and stacking.
  SDL_SetHint(SDL_HINT_WINDOW_ACTIVATE_WHEN_SHOWN, mode == FRONT ? "1" : "0");
  SDL_ShowWindow(window);
  if (mode == MINIMIZED) SDL_MinimizeWindow(window);
  else {
    if (SDL_GetWindowFlags(window) & SDL_WINDOW_MINIMIZED) SDL_RestoreWindow(window);
    if (mode == FRONT) SDL_RaiseWindow(window);
  }
  dirty = true;
}

static float fit(int w, int h) {
  SDL_Rect area;
  SDL_DisplayID display = window ? SDL_GetDisplayForWindow(window) : SDL_GetPrimaryDisplay();
  if (!SDL_GetDisplayUsableBounds(display, &area)) return 1 / density;
  return fminf(area.w * .95f / w, fminf(area.h * .90f, area.h * .96f - bar) / h);
}

static void set_size(float scale) {
  SDL_SetWindowSize(window, SDL_max(1, (int)roundf(width * scale)), bar + SDL_max(1, (int)roundf(height * scale)));
}

// Client-side decorations use window points. Both drawing and pointer input
// use this rectangle. Moving or resizing the window never resizes Android.
static SDL_FRect viewport(void) {
  if (!bar) return (SDL_FRect){0, 0, width, height};
  int w, h;
  SDL_GetWindowSize(window, &w, &h);
  float s = fminf((float)w / width, (float)SDL_max(1, h - bar) / height);
  return (SDL_FRect){(w - width * s) / 2, bar + (h - bar - height * s) / 2, width * s, height * s};
}

static int button_at(int w, float x, float y) {
  if (!bar || x < 0 || x >= w || y < 0 || y >= bar) return 0;
  if (x < 2 * bar) return 1;
  return x < w - 3 * bar ? 0 : 2 + (int)(x - (w - 3 * bar)) / bar;
}

static SDL_HitTestResult SDLCALL hit(SDL_Window *win, const SDL_Point *p, void *data) {
  int w, h;
  SDL_GetWindowSize(win, &w, &h);
  if (!(SDL_GetWindowFlags(win) & SDL_WINDOW_MAXIMIZED)) {
    bool left = p->x < 4, right = p->x >= w - 4;
    if (p->y < 4) return left ? SDL_HITTEST_RESIZE_TOPLEFT : right ? SDL_HITTEST_RESIZE_TOPRIGHT : SDL_HITTEST_RESIZE_TOP;
    if (p->y >= h - 4) return left ? SDL_HITTEST_RESIZE_BOTTOMLEFT : right ? SDL_HITTEST_RESIZE_BOTTOMRIGHT : SDL_HITTEST_RESIZE_BOTTOM;
    if (left) return SDL_HITTEST_RESIZE_LEFT;
    if (right) return SDL_HITTEST_RESIZE_RIGHT;
  }
  return p->y < bar && !button_at(w, p->x, p->y) ? SDL_HITTEST_DRAGGABLE : SDL_HITTEST_NORMAL;
}

static bool presentation(void) {
  if (!bar) return SDL_SetRenderLogicalPresentation(renderer, width, height, SDL_LOGICAL_PRESENTATION_LETTERBOX);
  int w, h;
  SDL_GetWindowSize(window, &w, &h);
  bar_dirty = dirty = true;
  return SDL_SetRenderLogicalPresentation(renderer, w, h, SDL_LOGICAL_PRESENTATION_STRETCH);
}

static void update_header(JNIEnv *env, jobject painter) {
  if (!bar || !bar_dirty) return;
  int w, h, px, py;
  if (!SDL_GetWindowSize(window, &w, &h) || !SDL_GetRenderOutputSize(renderer, &px, &py)) {
    error(env, "header dimensions");
    return;
  }
  if (w <= 0 || h <= 0 || px <= 0 || py <= 0) return;
  py = SDL_max(1, (int)roundf((float)bar * py / h));
  if (!paint) paint = (*env)->GetMethodID(env, (*env)->GetObjectClass(env, painter), "paint", "(IIIIIIZZ)[I");
  if (!paint) return;
  jintArray pixels = (*env)->CallObjectMethod(env, painter, paint, w, bar, px, py, hot, held,
      SDL_GetSystemTheme() == SDL_SYSTEM_THEME_DARK, (SDL_GetWindowFlags(window) & SDL_WINDOW_MAXIMIZED) != 0);
  if (!pixels) return;
  if (!header || header->w != px || header->h != py) {
    SDL_DestroyTexture(header);
    header = SDL_CreateTexture(renderer, SDL_PIXELFORMAT_ARGB8888, SDL_TEXTUREACCESS_STATIC, px, py);
  }
  jint *data = (*env)->GetIntArrayElements(env, pixels, NULL);
  if (!data) return;
  bool ok = header && SDL_UpdateTexture(header, NULL, data, px * 4);
  (*env)->ReleaseIntArrayElements(env, pixels, data, JNI_ABORT);
  if (!ok) error(env, "header texture");
  bar_dirty = false;
  dirty = true;
}

static bool logical_size(int w, int h) {
  width = w;
  height = h;
  SDL_DestroyTexture(picture);
  SDL_DestroyTexture(top);
  SDL_DestroyTexture(bottom);
  picture = top = bottom = NULL;
  return presentation();
}

JNIEXPORT jstring JNICALL JNI(init)(JNIEnv *env, jobject self, jint w, jint h, jfloat scale,
                                    jbyteArray title, jboolean viewer, jboolean integrated) {
  jclass type = (*env)->GetObjectClass(env, self);
  on_input = (*env)->GetMethodID(env, type, "input", "(IFFFFJ)V");
  on_exposed = (*env)->GetMethodID(env, type, "exposed", "(I)V");
  if (!on_input || !on_exposed) return NULL;
  SDL_SetHint(SDL_HINT_NO_SIGNAL_HANDLERS, "1");
  const char *id = getenv("APKSIM_WINDOW_ID");
  SDL_SetHint(SDL_HINT_APP_ID, id && *id ? id : "dev.apksim.desktop");
  if (!SDL_Init(SDL_INIT_VIDEO)) {
    error(env, "init video (check WAYLAND_DISPLAY or DISPLAY)");
    return NULL;
  }
  const char *backend = SDL_GetCurrentVideoDriver();
  if (!SDL_strcmp(backend, "offscreen") || !SDL_strcmp(backend, "dummy")) {
    SDL_SetError("no desktop display available; use --headless or set WAYLAND_DISPLAY or DISPLAY");
    error(env, "init video");
    return NULL;
  }
  bar = integrated ? 32 : 0;
  density = scale > 0 ? scale : 1;
  float zoom = fminf(1 / density, fit(w, h));
  jbyte *label = (*env)->GetByteArrayElements(env, title, NULL);
  if (!label) return NULL;
  window = SDL_CreateWindow((char *)label, (int)roundf(w * zoom), bar + (int)roundf(h * zoom),
      SDL_WINDOW_HIDDEN | SDL_WINDOW_HIGH_PIXEL_DENSITY | (viewer ? 0 : SDL_WINDOW_RESIZABLE)
      | (bar ? SDL_WINDOW_BORDERLESS : 0));
  (*env)->ReleaseByteArrayElements(env, title, label, JNI_ABORT);
  if (!window || !(renderer = SDL_CreateRenderer(window, NULL)) || !logical_size(w, h)) {
    error(env, "create desktop");
    return NULL;
  }
  if (bar && (!SDL_SetWindowMinimumSize(window, 240, 180) || !SDL_SetWindowHitTest(window, hit, NULL))) {
    error(env, "desktop title bar");
    return NULL;
  }
  surface_scroll = !viewer && !SDL_strcmp(backend, "wayland");
  if (surface_scroll && !wayland_scroll_open(window)) {
    error(env, "open Wayland pointer");
    return NULL;
  }
  SDL_SetRenderDrawColor(renderer, 0, 0, 0, 255);
  if (!viewer) SDL_StartTextInput(window);
  (*env)->CallVoidMethod(env, self, on_exposed, exposure());
  const char *device = NULL;
  if (SDL_GL_GetCurrentContext()) {
    typedef const unsigned char *(*GetString)(unsigned);
    GetString query = (GetString)SDL_GL_GetProcAddress("glGetString");
    if (query) device = (const char *)query(0x1f01); // GL_RENDERER
  }
  char info[512];
  snprintf(info, sizeof info, "SDL %s renderer=%s%s%s", backend, SDL_GetRendererName(renderer),
           device ? " device=" : "", device ? device : "");
  return (*env)->NewStringUTF(env, info);
}

JNIEXPORT void JNICALL JNI(icon)(JNIEnv *env, jclass cls, jint w, jint h, jintArray argb) {
  if (w <= 0 || h <= 0 || (jlong)w * h != (*env)->GetArrayLength(env, argb)) {
    SDL_SetError("invalid icon dimensions");
    error(env, "window icon");
    return;
  }
  jint *pixels = (*env)->GetIntArrayElements(env, argb, NULL);
  if (!pixels) return;
  SDL_Surface *icon = SDL_CreateSurfaceFrom(w, h, SDL_PIXELFORMAT_ARGB8888, pixels, w * 4);
  if (!icon) error(env, "window icon");
  else {
    if (!SDL_SetWindowIcon(window, icon))
      fprintf(stderr, "[apksim] desktop: compositor could not set window icon: %s\n", SDL_GetError());
    SDL_DestroySurface(icon);
  }
  (*env)->ReleaseIntArrayElements(env, argb, pixels, JNI_ABORT);
}

JNIEXPORT void JNICALL JNI(destroy)(JNIEnv *env, jclass cls) {
  if (surface_scroll) wayland_scroll_close();
  surface_scroll = false;
  if (renderer) SDL_DestroyRenderer(renderer);
  if (window) SDL_DestroyWindow(window);
  window = NULL;
  renderer = NULL;
  SDL_QuitSubSystem(SDL_INIT_VIDEO);
}

JNIEXPORT void JNICALL JNI(wake)(JNIEnv *env, jclass cls) {
  SDL_Event event = { .type = SDL_EVENT_USER };
  SDL_PushEvent(&event);
}

JNIEXPORT void JNICALL JNI(mode)(JNIEnv *env, jclass cls, jint mode) { show(mode); }

JNIEXPORT void JNICALL JNI(title)(JNIEnv *env, jclass cls, jbyteArray title) {
  jbyte *name = (*env)->GetByteArrayElements(env, title, NULL);
  if (!name) return;
  SDL_SetWindowTitle(window, (char *)name);
  bar_dirty = true;
  (*env)->ReleaseByteArrayElements(env, title, name, JNI_ABORT);
}

JNIEXPORT jboolean JNICALL JNI(onTop)(JNIEnv *env, jclass cls) {
  return (SDL_GetWindowFlags(window) & SDL_WINDOW_ALWAYS_ON_TOP) != 0;
}

JNIEXPORT void JNICALL JNI(floatOnTop)(JNIEnv *env, jclass cls, jint on) {
  if (!SDL_SetWindowAlwaysOnTop(window, on < 0 ? !JNI(onTop)(env, cls) : on != 0)) error(env, "float");
}

JNIEXPORT jstring JNICALL JNI(describe)(JNIEnv *env, jclass cls) {
  SDL_WindowFlags flags = SDL_GetWindowFlags(window);
  int w, h;
  SDL_GetWindowSize(window, &w, &h);
  char text[256];
  snprintf(text, sizeof text, "%s, %s, content %dx%d pt, device %dx%d px, %s",
      flags & SDL_WINDOW_HIDDEN ? "hidden" : flags & SDL_WINDOW_MINIMIZED ? "minimized" : "visible",
      flags & SDL_WINDOW_INPUT_FOCUS ? "active, key" : "not active", w, h - bar, width, height, SDL_GetCurrentVideoDriver());
  return (*env)->NewStringUTF(env, text);
}

JNIEXPORT void JNICALL JNI(reshape)(JNIEnv *env, jclass cls, jint w, jint h, jboolean actual) {
  int ww, wh;
  SDL_GetWindowSize(window, &ww, &wh);
  float scale = actual ? 1 / density : fminf((float)ww / width, (float)(wh - bar) / height);
  if (!logical_size(w, h)) { error(env, "resize"); return; }
  set_size(fminf(scale, fit(w, h)));
}

JNIEXPORT void JNICALL JNI(magnify)(JNIEnv *env, jclass cls, jint how) {
  int ww, wh;
  SDL_GetWindowSize(window, &ww, &wh);
  float scale = fminf((float)ww / width, (float)(wh - bar) / height);
  float limit = fit(width, height);
  set_size(how == 0 ? fminf(1 / density, limit) : how == 1 ? limit
      : how == 2 ? fminf(scale * 1.2f, limit) : fmaxf(scale / 1.2f, .1f));
}

JNIEXPORT void JNICALL JNI(upload)(JNIEnv *env, jclass cls, jobject pixels, jint w, jint h,
                                   jint x, jint y, jint rw, jint rh) {
  if (w != width || h != height) return; // the previous device's last frame
  void *bytes = (*env)->GetDirectBufferAddress(env, pixels);
  if (!bytes || x < 0 || y < 0 || rw <= 0 || rh <= 0 || rw > w - x || rh > h - y
      || (!picture && (rw != w || rh != h))
      || (*env)->GetDirectBufferCapacity(env, pixels) < (jlong)rw * rh * 4) {
    SDL_SetError("invalid frame rectangle or undersized pixel buffer");
    error(env, "upload");
    return;
  }
  if (!picture) {
    picture = SDL_CreateTexture(renderer, SDL_PIXELFORMAT_BGRA32, SDL_TEXTUREACCESS_STREAMING, w, h);
    if (picture) SDL_SetTextureBlendMode(picture, SDL_BLENDMODE_NONE);
  }
  SDL_Rect rect = {x, y, rw, rh};
  if (!picture || !SDL_UpdateTexture(picture, &rect, bytes, rw * 4)) error(env, "upload");
  dirty = true;
}

static SDL_Texture *strip(JNIEnv *env, jbyteArray strip) {
  if (!strip) return NULL;
  int rows = (*env)->GetArrayLength(env, strip) / (width * 4);
  if (!rows || rows > height) return NULL;
  jbyte *pixels = (*env)->GetByteArrayElements(env, strip, NULL);
  if (!pixels) return NULL;
  SDL_Texture *t = SDL_CreateTexture(renderer, SDL_PIXELFORMAT_BGRA32, SDL_TEXTUREACCESS_STATIC, width, rows);
  if (!t || !SDL_UpdateTexture(t, NULL, pixels, width * 4)
      || !SDL_SetTextureBlendMode(t, SDL_BLENDMODE_BLEND_PREMULTIPLIED)) error(env, "system overlay");
  (*env)->ReleaseByteArrayElements(env, strip, pixels, JNI_ABORT);
  return t;
}

JNIEXPORT void JNICALL JNI(strips)(JNIEnv *env, jclass cls, jint w, jint h, jbyteArray a, jbyteArray b) {
  if (width != w || height != h) return;
  SDL_DestroyTexture(top);
  SDL_DestroyTexture(bottom);
  top = strip(env, a);
  bottom = (*env)->ExceptionCheck(env) ? NULL : strip(env, b);
  dirty = true;
}

static bool compose(void) {
  SDL_FRect frame = viewport();
  float s = frame.h / height;
  int w;
  SDL_GetWindowSize(window, &w, NULL);
  return SDL_RenderClear(renderer)
      && (!picture || SDL_RenderTexture(renderer, picture, NULL, &frame))
      && (!top || SDL_RenderTexture(renderer, top, NULL, &(SDL_FRect){frame.x, frame.y, frame.w, top->h * s}))
      && (!bottom || SDL_RenderTexture(renderer, bottom, NULL,
          &(SDL_FRect){frame.x, frame.y + frame.h - bottom->h * s, frame.w, bottom->h * s}))
      && (!header || SDL_RenderTexture(renderer, header, NULL, &(SDL_FRect){0, 0, w, bar}));
}

JNIEXPORT void JNICALL JNI(draw)(JNIEnv *env, jclass cls) {
  if (!dirty || exposure() == OCCLUDED) return;
  if (!compose() || !SDL_RenderPresent(renderer)) error(env, "present");
  dirty = false;
}

JNIEXPORT jbyteArray JNICALL JNI(captureRgb)(JNIEnv *env, jclass cls, jintArray size) {
  SDL_Surface *raw = compose() ? SDL_RenderReadPixels(renderer, NULL) : NULL;
  dirty = true;
  if (!raw) { error(env, "capture"); return NULL; }
  SDL_Surface *pixels = SDL_ConvertSurface(raw, SDL_PIXELFORMAT_RGB24);
  SDL_DestroySurface(raw);
  if (!pixels) { error(env, "capture pixels"); return NULL; }
  jint w = pixels->w, h = pixels->h;
  if ((jlong)w * h > INT32_MAX / 3) {
    SDL_DestroySurface(pixels);
    SDL_SetError("window too large to capture");
    error(env, "capture");
    return NULL;
  }
  int stride = w * 3;
  jbyteArray result = (*env)->NewByteArray(env, stride * h);
  if (result) {
    (*env)->SetIntArrayRegion(env, size, 0, 2, (jint[]){w, h});
    if (stride == pixels->pitch)
      (*env)->SetByteArrayRegion(env, result, 0, stride * h, pixels->pixels);
    else for (int y = 0; y < h && !(*env)->ExceptionCheck(env); y++)
      (*env)->SetByteArrayRegion(env, result, y * stride, stride, (jbyte *)pixels->pixels + y * pixels->pitch);
  }
  SDL_DestroySurface(pixels);
  return result;
}

static void send_input(JNIEnv *env, jobject self, int type, float x, float y, float value, float horizontal, Uint64 timestamp) {
  Uint64 now = SDL_GetTicksNS();
  jlong age = timestamp && now > timestamp ? (jlong)(now - timestamp) : 0;
  (*env)->CallVoidMethod(env, self, on_input, type, (double)x, (double)y, (double)value, (double)horizontal, age);
}

static void send(JNIEnv *env, jobject self, int type, float x, float y, float value, Uint64 timestamp) {
  send_input(env, self, type, x, y, value, 0, timestamp);
}

static void text(JNIEnv *env, jobject self, const char *str, bool pasted, Uint64 timestamp) {
  // Host.sendChar takes UTF-16 units, including surrogate pairs.
  while (str && *str && !(*env)->ExceptionCheck(env)) {
    Uint32 ch = SDL_StepUTF8(&str, NULL);
    if (ch > 0xffff) {
      ch -= 0x10000;
      send(env, self, CHAR_INPUT, 0, pasted, 0xd800 + (ch >> 10), timestamp);
      ch = 0xdc00 + (ch & 1023);
    }
    send(env, self, CHAR_INPUT, 0, pasted, ch, timestamp);
  }
}

static void key(JNIEnv *env, jobject self, SDL_KeyboardEvent *k) {
  if (composing) return;  // the IME owns navigation and Enter until it commits
  int code = 0;
  if (k->mod & SDL_KMOD_CTRL) {
    if (k->key == SDLK_V && !k->repeat) {
      char *clip = SDL_GetClipboardText();
      text(env, self, clip, true, k->timestamp);
      SDL_free(clip);
      return;
    }
    if (k->key >= SDLK_A && k->key <= SDLK_Z) code = 29 + (k->key - SDLK_A);
  }
  switch (k->key) {
    case SDLK_ESCAPE: send(env, self, BACK, 0, 0, 0, k->timestamp); return;
    case SDLK_BACKSPACE: code = 67; break;
    case SDLK_DELETE: code = 112; break;
    case SDLK_RETURN: case SDLK_KP_ENTER: code = 66; break;
    case SDLK_TAB: code = 61; break;
    case SDLK_LEFT: code = 21; break;
    case SDLK_RIGHT: code = 22; break;
    case SDLK_UP: code = 19; break;
    case SDLK_DOWN: code = 20; break;
    case SDLK_HOME: code = 122; break;
    case SDLK_END: code = 123; break;
    case SDLK_PAGEUP: code = 92; break;
    case SDLK_PAGEDOWN: code = 93; break;
    default: break; // printable keys arrive only as committed SDL_TEXT_INPUT
  }
  int meta = (k->mod & SDL_KMOD_SHIFT ? 1 : 0) | (k->mod & SDL_KMOD_CTRL ? 4096 : 0)
      | (k->mod & SDL_KMOD_ALT ? 2 : 0);
  if (code) send(env, self, KEY, meta, 0, code, k->timestamp);
}

static bool inside(float x, float y) { return x >= 0 && y >= 0 && x < width && y < height; }

static void to_device(float *x, float *y) {
  if (!bar) return;
  SDL_FRect frame = viewport();
  *x = (*x - frame.x) * width / frame.w;
  *y = (*y - frame.y) * height / frame.h;
}

// Transform both ends through the pointer viewport, including its letterbox
// and title bar. A surface distance scales with the window, a wheel step does not.
static void scroll(JNIEnv *env, jobject self, struct scroll_frame f, Uint64 at) {
  float x, y, end_x, end_y;
  if (!SDL_RenderCoordinatesFromWindow(renderer, f.x, f.y, &x, &y)) return;
  to_device(&x, &y);
  if (!inside(x, y)) return;
  if (f.unit == WHEEL_STEPS) {
    send_input(env, self, WHEEL, x, y, -f.dy, f.dx, at);
    return;
  }
  if (!SDL_RenderCoordinatesFromWindow(renderer, f.x + f.dx, f.y + f.dy, &end_x, &end_y)) return;
  to_device(&end_x, &end_y);
  int type = f.unit == FINGER_DISTANCE ? PAN : f.unit == UNPHASED_DISTANCE ? PAN_UNPHASED
           : f.unit == FINGER_STOP ? PAN_STOP : SCROLL_PIXELS;
  send_input(env, self, type, x, y, y - end_y, end_x - x, at);
}

// Handle window controls before any event is mapped into Android coordinates.
// Back follows the same input queue and writer rules as Escape.
static bool header_event(JNIEnv *env, jobject self, const SDL_Event *e) {
  static Uint64 down_at;
  if (!bar || pressed) return false;
  bool motion = e->type == SDL_EVENT_MOUSE_MOTION;
  float x = motion ? e->motion.x : e->button.x;
  float y = motion ? e->motion.y : e->button.y;
  int w;
  SDL_GetWindowSize(window, &w, NULL);
  int button = button_at(w, x, y);
  if (hot != button) {
    hot = button;
    bar_dirty = true;
  }
  if (motion || e->button.button != SDL_BUTTON_LEFT) return held || y < bar;
  if (e->type == SDL_EVENT_MOUSE_BUTTON_DOWN) {
    if (y >= bar) return false;
    held = hot;
    down_at = e->common.timestamp;
    bar_dirty = true;
    return true;
  }
  if (!held) return y < bar;
  if (held == hot) {
    switch (held) {
      case 1: send(env, self, BACK, 0, 0, 0, down_at); break;
      case 2: SDL_MinimizeWindow(window); break;
      case 3:
        if (SDL_GetWindowFlags(window) & SDL_WINDOW_MAXIMIZED) SDL_RestoreWindow(window);
        else SDL_MaximizeWindow(window);
        break;
      case 4: send(env, self, CLOSE, 0, 0, 0, down_at); break;
    }
  }
  held = 0;
  bar_dirty = true;
  return true;
}

static void dispatch(JNIEnv *env, jobject self, SDL_Event *e) {
  const Uint64 at = e->common.timestamp;
  struct scroll_frame f;
  if (surface_scroll && wayland_scroll_take(e, &f)) {
    scroll(env, self, f, at);
    return;
  }
  if (e->type == SDL_EVENT_SYSTEM_THEME_CHANGED) bar_dirty = true;
  if (e->type >= SDL_EVENT_WINDOW_FIRST && e->type <= SDL_EVENT_WINDOW_LAST) {
    if (e->type == SDL_EVENT_WINDOW_FOCUS_LOST || e->type == SDL_EVENT_WINDOW_HIDDEN) {
      composing = false;
      hot = held = 0;
      bar_dirty = true;
      if (pressed) send(env, self, CANCEL, 0, 0, 0, at);
      pressed = false;
    }
    if (e->type == SDL_EVENT_WINDOW_MOUSE_LEAVE && hot) {
      hot = 0;
      bar_dirty = true;
    }
    if (bar && (e->type == SDL_EVENT_WINDOW_RESIZED || e->type == SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED ||
        e->type == SDL_EVENT_WINDOW_RESTORED || e->type == SDL_EVENT_WINDOW_MAXIMIZED)) {
      if (!presentation()) { error(env, "resize desktop"); return; }
    }
    if (e->type == SDL_EVENT_WINDOW_EXPOSED || e->type == SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED
        || e->type == SDL_EVENT_WINDOW_SHOWN || e->type == SDL_EVENT_WINDOW_RESTORED) dirty = true;
    (*env)->CallVoidMethod(env, self, on_exposed, exposure());
  }
  switch (e->type) {
    case SDL_EVENT_QUIT: case SDL_EVENT_WINDOW_CLOSE_REQUESTED:
      send(env, self, CLOSE, 0, 0, 0, at);
      break;
    case SDL_EVENT_MOUSE_BUTTON_DOWN:
    case SDL_EVENT_MOUSE_BUTTON_UP: {
      if (header_event(env, self, e)) break;
      if (!SDL_ConvertEventToRenderCoordinates(renderer, e)) break;
      float x = e->button.x, y = e->button.y;
      to_device(&x, &y);
      bool down = e->type == SDL_EVENT_MOUSE_BUTTON_DOWN;
      if (down && e->button.button == SDL_BUTTON_RIGHT) send(env, self, BACK, 0, 0, 0, at);
      if (e->button.button != SDL_BUTTON_LEFT || (down ? !inside(x, y) : !pressed)) break;
      pressed = down;
      send(env, self, down ? DOWN : UP, x, y, 0, at);
      break;
    }
    case SDL_EVENT_MOUSE_MOTION:
      if (header_event(env, self, e)) break;
      if (pressed && SDL_ConvertEventToRenderCoordinates(renderer, e)) {
        to_device(&e->motion.x, &e->motion.y);
        send(env, self, MOVE, e->motion.x, e->motion.y, 0, at);
      }
      break;
    case SDL_EVENT_MOUSE_WHEEL:
      if (surface_scroll) break; // Already received from the surface in the original units.
      if (!SDL_ConvertEventToRenderCoordinates(renderer, e)) break;
      to_device(&e->wheel.mouse_x, &e->wheel.mouse_y);
      if (inside(e->wheel.mouse_x, e->wheel.mouse_y)) {
        // SDL's floating-point deltas keep sub-notch input and both axes of a single gesture.
        float sign = e->wheel.direction == SDL_MOUSEWHEEL_FLIPPED ? -1.f : 1.f;
        send_input(env, self, WHEEL, e->wheel.mouse_x, e->wheel.mouse_y,
                   sign * e->wheel.y, sign * e->wheel.x, at);
      }
      break;
    case SDL_EVENT_KEY_DOWN:
      key(env, self, &e->key);
      break;
    case SDL_EVENT_TEXT_EDITING:
      composing = e->edit.text && *e->edit.text;
      break;
    case SDL_EVENT_TEXT_INPUT:
      composing = false;
      text(env, self, e->text.text, false, at);
      break;
  }
}

JNIEXPORT void JNICALL JNI(events)(JNIEnv *env, jobject self, jobject painter) {
  SDL_Event e;
  if (SDL_WaitEventTimeout(&e, bar && bar_dirty ? 0 : 1000)) {
    // Cap a burst so a continuous motion stream cannot starve presentation.
    int budget = 128;
    do {
      dispatch(env, self, &e);
    } while (!(*env)->ExceptionCheck(env) && --budget && SDL_PollEvent(&e));
  }
  if (!(*env)->ExceptionCheck(env)) update_header(env, painter);
}
