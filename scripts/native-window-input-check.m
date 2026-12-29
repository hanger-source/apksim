// Exercises the real Cocoa input client and native event queue without a JVM or app account.
#import <Cocoa/Cocoa.h>
#include <dlfcn.h>
#include <jni.h>

static int (*pollEvent)(JNIEnv *, jclass, jfloatArray);
static void copyFloats(JNIEnv *env, jfloatArray array, jsize start, jsize count, const jfloat *values) {
  memcpy((float *)array + start, values, count * sizeof(float));
}
static const char *title(JNIEnv *env, jstring string, jboolean *copy) { return "Window input check"; }
static void releaseTitle(JNIEnv *env, jstring string, const char *text) {}
static const struct JNINativeInterface_ functions = {
    .SetFloatArrayRegion = copyFloats, .GetStringUTFChars = title, .ReleaseStringUTFChars = releaseTitle};
static JNIEnv environment = &functions;
static void require(BOOL ok, NSString *message) {
  if (!ok) { fprintf(stderr, "FAIL: %s\n", message.UTF8String); exit(1); }
}
static int poll(float values[6]) { return pollEvent(&environment, NULL, (jfloatArray)values); }
static void empty(void) { float values[6]; require(!poll(values), @"No extra Android event"); }
static void text(NSString *expected) {
  for (NSUInteger i = 0; i < expected.length; i++) {
    float values[6];
    require(poll(values) && values[0] == 6 && values[3] == [expected characterAtIndex:i], @"Committed Unicode text");
  }
  empty();
}
static NSEvent *key(NSWindow *window, NSString *characters, unsigned short code, NSEventModifierFlags flags) {
  return [NSEvent keyEventWithType:NSEventTypeKeyDown location:NSZeroPoint modifierFlags:flags
      timestamp:NSProcessInfo.processInfo.systemUptime windowNumber:window.windowNumber context:nil
      characters:characters charactersIgnoringModifiers:characters isARepeat:NO keyCode:code];
}
int main(int argc, const char *argv[]) { @autoreleasepool {
  void *lib = argc == 2 ? dlopen(argv[1], RTLD_NOW | RTLD_LOCAL) : NULL;
  require(lib != NULL, @"Load window library");
  pollEvent = dlsym(lib, "Java_dev_apksim_SimWindow_nativePoll");
  require(pollEvent != NULL, @"Native queue entry point");
  [NSApplication sharedApplication];
  [NSApp finishLaunching];
  NSWindow *window = [[NSWindow alloc] initWithContentRect:NSMakeRect(0, 0, 400, 700)
      styleMask:NSWindowStyleMaskTitled backing:NSBackingStoreBuffered defer:NO];
  NSView<NSTextInputClient> *view = [[NSClassFromString(@"SimView") alloc] initWithFrame:NSMakeRect(0, 0, 400, 700)];
  window.contentView = view;
  [window makeFirstResponder:view];
  require([view conformsToProtocol:@protocol(NSTextInputClient)] && view.inputContext != nil, @"Mac input method has a text client");
  [view setMarkedText:@"bei" selectedRange:NSMakeRange(3, 0) replacementRange:NSMakeRange(NSNotFound, 0)];
  require(view.hasMarkedText && NSEqualRanges(view.markedRange, NSMakeRange(0, 3)), @"Pinyin composition state");
  empty();
  [view setMarkedText:@"beijing" selectedRange:NSMakeRange(7, 0) replacementRange:NSMakeRange(NSNotFound, 0)];
  NSRange actual;
  NSAttributedString *substring = [view attributedSubstringForProposedRange:NSMakeRange(3, 100) actualRange:&actual];
  require([substring.string isEqualToString:@"jing"] && NSEqualRanges(actual, NSMakeRange(3, 4)), @"Input method context range");
  empty();
  [view insertText:[[NSAttributedString alloc] initWithString:@"北京😀"] replacementRange:NSMakeRange(NSNotFound, 0)];
  require(!view.hasMarkedText, @"Commit finishes composition");
  text(@"北京😀");
  [view setMarkedText:@"cancel" selectedRange:NSMakeRange(6, 0) replacementRange:NSMakeRange(NSNotFound, 0)];
  [view unmarkText];
  require(!view.hasMarkedText, @"Composition cancellation");
  empty();
  [view keyDown:key(window, @"a", 0, NSEventModifierFlagControl)];
  float values[6] = {0};
  require(poll(values) && values[0] == 7 && values[1] == 0x1000 && values[3] == 29, @"Control shortcut preserved");
  empty();
  NSRect caret = [view firstRectForCharacterRange:NSMakeRange(0, 0) actualRange:&actual];
  require(caret.size.height > 0 && caret.size.width > 0, @"Candidate window has a screen anchor");
  // nativeOpen sets the screen scale synchronously. Its run-loop block never needs to show a window.
  void (*open)(JNIEnv *, jclass, jint, jint, jfloat, jstring, jint, jint) = dlsym(lib, "Java_dev_apksim_SimWindow_nativeOpen");
  require(open != NULL, @"Native scale entry point");
  open(&environment, NULL, 800, 1400, 2, NULL, 0, 4);
  for (int precise = 0; precise <= 1; ++precise) {
    for (int axes = 1; axes <= 3; ++axes) {
      int v = (axes & 1) ? (precise ? -96 : 1) : 0;
      int h = (axes & 2) ? (precise ? 48 : -2) : 0;
      CGEventRef raw = CGEventCreateScrollWheelEvent(NULL, precise ? kCGScrollEventUnitPixel : kCGScrollEventUnitLine,
                                                    2, v, h);
      NSEvent *event = [NSEvent eventWithCGEvent:raw];
      [view scrollWheel:event];
      CFRelease(raw);
      require(event.hasPreciseScrollingDeltas == precise && poll(values), @"Native scroll input");
      require(values[0] == (precise ? 19 : 3) && values[3] == v * (precise ? 2 : 1), @"Vertical scroll");
      require(values[5] == -h * (precise ? 2 : 1), @"Horizontal scroll, positive right");
      empty();
    }
  }
  puts("PASS: composition, Unicode commit, cancellation, shortcuts, candidate position and two-axis scrolling");
}}
