# Adapter regression APK

For Linux native call timings and guest instruction samples see the [performance variant](perf/README.md).

From the checkout run `python3 -B scripts/adapter-check.py`. The unsigned APKs need no Android SDK at run time.
Use Python 3.9+ and an assembled apksim engine. Pass `--engine /path/to/apksim` to test another build.
A run prints its private report directory and updates `results.json` after each scenario.
Keep the report and relevant diagnostics before recycling that directory. Never publish raw logs.
The driver retains engine and command logs, mapping and profile evidence, and frames on failure
or error. Add `--keep-frames` for successful frames too. Command logs record the original temporary
paths. Look for retained files under the scenario name, including cold/ and warm/ for dex.cache.

Each scenario gets a temporary APKSIM_HOME and control channel. Only the two dex.cache
launches share app state. After the process exits and checks finish, the scratch directory
including test keys and app caches expires. Legacy Linux OpenJFX extractions share a private
directory for one batch only. Run both ABIs in one invocation to reuse it. Split modules
use the normal loader without a cache override. Forced termination (SIGKILL or eviction)
can leave scratch behind. The driver never scans or reclaims previous runs.

## Choose the launch, then the check

| Scenario | Host | APK | Expected execution |
| --- | --- | --- | --- |
| native.dual | all supported | dual | Host ABI, no bridge |
| dex.cache | all supported | reader-fixture | Cold and warm compressed DEX mapping, pixels and baseline profile |
| stream.still | all supported | reader-fixture | Concurrent H.264 and JPEG, viewport changes and settled PNGs |
| native.pacing | all supported, explicit selection only | perf/profile | Same-ABI pthread and JVM-thread allocation comparison |
| framework | all supported | framework | Headless Android API and debugger lifecycle, no APK native libraries |
| framework.queues | all supported | framework | Idle HandlerThreads, message ordering, cancellation and shutdown |
| framework.heap | all supported | framework | Continuous drawing, startup allocation, full GC, live bytes and input |
| framework.wheel | all supported | framework | Wheel routing between an activity and an offset non-modal popup |
| framework.pager | all supported | pager | Drag and release on real AndroidX pagers and a free list |
| framework.snap | all supported | pager | Horizontal wheel on snapping, unlocked, locked and free rows |
| framework.nested | all supported | pager | Same-axis ViewPager2 reversal, inner paging and boundary handoff |
| watchdog.pause | all supported | framework | Stop and resume only the test JVM during a bounded UI callback |
| watchdog.block | all supported | framework | A genuinely blocked main loop must exit with ANR status 11 |
| watchdog.pausedBlock | all supported | framework | Resume a still-blocked JVM and verify both the grace interval and eventual ANR |
| linux.private | Linux including WSL2 | framework | Headless native launch in the engine's private filesystem |
| native.arm | ARM64 | arm | ARM64, no bridge |
| bridge.arm | Linux x86_64 | arm | ARM64 via translation |
| bridge.dual | Linux x86_64 | dual | Explicit translation selects ARM64 despite x86_64 being present |
| web.headless | all supported | dual | Native, Android capture |
| web.scroll | all supported | dual | Offline expandable article and nested gestures |
| web.cross | all supported | dual | Two loopback ports, click and drag in a cross-origin document |
| bridge.web.cross | Linux x86_64 | arm | Cross-origin document on a translated launch |
| bridge.web.scroll | Linux x86_64 | arm | Same article on a translated launch |
| web.http | all supported | dual | Headless WebView callbacks on loopback |
| web.tls | all supported | dual | Verify WebView certificate checks remain independent of the app provider |
| web.scale | all supported | dual | Large raster upscaling, opaque corners and transparent edges |
| bridge.web.scale | Linux x86_64 | arm | Same image checks on a translated launch |
| bridge.web.tls | Linux x86_64 | arm | Run the same TLS case on a translated launch |
| web.inspect | all supported | dual | Main-document visibility, field filtering, stable reads and replacement |
| web.mixed | all supported | dual | Native hit testing over web controls and canvas text |
| bridge.web.mixed | Linux x86_64 | arm | Same mixed page on a translated launch |
| web.mask | all supported | dual | CSS alpha mask and exclusion pixels before and after repaint |
| bridge.web.mask | Linux x86_64 | arm | Same CSS mask checks on a translated launch |
| web.video | all supported | dual | Keep a decoded cover visible under a failed video |
| bridge.web.video | Linux x86_64 | arm | Same failed video on a translated launch |
| bridge.web.inspect | Linux x86_64 | arm | Same inspection checks on a translated launch |
| bridge.web.http | Linux x86_64 | arm | Same callbacks on a translated launch |
| bridge.web | Linux x86_64 | arm | Translated launch, host WebKit, Android capture |
| bridge.web.window | Linux x86_64 | arm | Translated launch, host WebKit and SDL captures |
| web.window | all supported | dual | Native background window, Android and desktop captures |

Select one or several with `--only native.dual web.headless`. The sustained CPU
test runs only with `--only native.pacing` or an explicit selection including it.
See [sampling and admission conditions](perf/README.md#native-worker-pacing).
On Linux set JAVA_HOME to the engine JDK,
APKSIM_OPENJFX to its JavaFX module directory and pass `--bridge /path/to/arm64` for translated runs.
The driver checks the launcher's selected module directory or its declared patches.
A web-only patch needs no Glass patch. A launcher that relies on an existing
/system mount needs its ARM64 linker there. For launchers that can create the
mount, bubblewrap is required only when /system differs from the bridge image.
For SDL compare the default with `SDL_RENDER_DRIVER=software` on web.window
and bridge.web.window. The renderer check reads the actual SDL backend in engine.log. Run Windows x64 coverage inside WSL2 with WSLg and record that
environment separately. A generic Linux pass says nothing about WSLg.

When work/framework.aot or work/framework.jsa is present, web.headless
and bridge.web start from the engine directory with a fresh APKSIM_HOME.
They require android.view.View and android.app.Activity to load from
`shared objects file` alongside the usual UI checks. The scenario's classes.log
retains the source lines for these two classes.
The report hashes the archive and the Linux work/javafx-modules JARs.
For Linux packages with adjacent native libraries it also hashes every
javafx-modules/*.so. Both launches require an executable WebKit mapping
of the read-only module file, matching device and inode in webkit-maps.txt.
Private writable data segments are valid. A native library extracted
under the fresh state/.openjfx fails webkit.cache.
Plain engines keep their original launch directory and no archive requirement.

`--only web.http` starts an ephemeral loopback server. The existing PageActivity
opens a 503 document with a 410 iframe, a 404 image, a POST fetch returning
500 and a pending image. While the server withholds the image, **firstPaint**
must see the red rectangle and purple background in pending.png. The driver
checks the handler is still waiting before tapping the replacement control.
After page completion, **replacedPaint** requires green at all three old
sample points in replacement.png. The second page references a port verified
to refuse connections. Require exactly one onReceivedHttpError per failed HTTP
request, GET except for the POST, and main-frame true only for the document.
The pending image must not generate an error. The refused image must report
onReceivedError with ERROR_CONNECT (-6). See `adapter-http` in engine.log.
The same archive checks apply to these headless cases. Run against each
OpenJFX configuration separately. The original inline page uses no server.

Use `python3 -B scripts/adapter-check.py --only linux.private` with bubblewrap,
sh, cat and GNU stat. The driver invokes the target's linux-bridge-root.sh
directly so native Linux also exercises the same private filesystem without
an ARM translation backend or GPU. Do not set APKSIM_PRIVATE_ROOT by hand.
The APK compares Java getprop with the full shell listing without logging
property values. Both direct SDK lookup and the absolute getprop command
through sh must return Build.VERSION.SDK_INT. It writes a fresh UUID through
Environment.getExternalStorageDirectory and requires child processes to read
it and run stat -f through /storage/emulated/0, /sdcard and /storage/self/primary.
See the adapter-root messages in engine.log for failed commands. An absent
private root is a launch error. Missing bubblewrap blocks this scenario.

Run `python3 -B scripts/adapter-check.py --only framework` with a full JDK's
`jdb` on PATH, working EGL/GLES (ANGLE on Mac, use APKSIM_GLES_DIR if needed)
and an H.264 encoder. The VM opens an ephemeral loopback-only JDWP port.
The driver reads the APK's actual Debug state before, during and after a
JDB connection, verifying the second listening event on detach. A missing
debugger leaves the other cases runnable. Look in framework/commands.log
for observed UI state, jdb.log for the client and engine.log for exceptions
with the `adapter-framework` prefix.

* **egl** reads all three EGL_NO_* objects before acquiring a display.
  Their identities must survive that call and match the current handles
  on the unbound thread, including both the read and draw surfaces.
* **tracks** checks prepared 640×360 MP4 video and audio, selection and
  invalid scaling mode rejection. After reset the same player opens a
  single-track M4A. Only audio at index zero may remain.
* **surfaces, recorder, encoder** distinguish caller-owned player surfaces
  from recorder inputs. Prepare H.264 twice, exercising reset and direct
  release. The recorder writes an MP4 header while the caller retains its
  file descriptor. This checks allocation and observable ownership, not
  long-run native heap usage or video quality.
* **storage, cursor** check an ordinary private file and descriptor for
  absent IncFS metadata, then query and explicitly close SQLite cursors
  while the database remains usable.
* **bufferSize** sets a detached SurfaceTexture to 73×41 before creating
  a Surface, then resizes it to 37×89 without replacing the Surface. Each
  locked Canvas must have the requested dimensions and accept a posted frame.
* **themeParent** uses three compiled styles with explicit parents. The leaf
  inherits the root's accent color. The framework Theme query must return
  the middle for the leaf, the root for the middle and zero for the root.
  Inspect the packaged links with `aapt2 dump resources framework.apk`.

* **links** on the default page of dual.apk and arm.apk uses two native
  text cards, 晨读 and 夜跑. Each has two lines and ends in 查看详情 inside
  the same clickable TextView. A row tap updates 已选 only. A link tap
  updates 已打开 only. For SDK tests select the card by title and use
  `app.tap(item, part="查看详情")` on that card. The independent driver
  uses visible blue text in cards.png within each node and alternates
  row and link taps across cards, checking both labels after each tap.
* **selection** checks the default activity's native tree. After tapping 书架,
  the 首页 container and icon are unselected but its non-clickable caption
  deliberately remains selected. The 书架 container, icon and caption are
  all selected. Toggle 阅读提醒, return to 首页 and toggle the reminder off.
  The reminder is an independent clickable option. An SDK selection query
  should identify only the active tab among the two tab buttons while
  retaining the reminder when selected.
* **abi, uname, marker, negative** compare Android Build and uname with the expected process ABI, load an
  ABI-specific library and require UnsatisfiedLinkError for an absent name and the other ABI's marker.
* **deps, register** reuse loader-fixture/depjavafixture.c. A single parent load must call the child's
  JNI_OnLoad, resolve 10/20/30 through two dependency levels and prefer the parent's 1 over 2.
  RegisterNatives must give 200 before and after loading the dependent returning 201.
* **relro, media** execute pagefixture.c's 4 KiB relocation checks and load missingfixture.c with its
  NDK imports. The latter checks linking only. NativeLoaderTest covers the individual APIs.
* **font, input, resume** require ICU NFC, a CJK glyph, typed EditText content and an observed stop/resume
  with retained text. **initial, clicked, restored** sample two interior rows on each side of an inline
  WebView. Only the left half changes from red to green after a tap. The transparent half must show
  Android blue throughout. Each stage checks shot and, when windowed, wshot independently. The latter
  observes the window backend, not monitor scanout. Allow 12 levels per channel, 36 for the Mac desktop
  capture because of display profile conversion. Control input exercises Android dispatch, not a physical mouse.
  The page is self-contained. Linux WebKit requires INTERNET even to render inline HTML.
* **web.window and bridge.web.window** also expose two native squares above the page.
  After resume, the driver requires a fresh idle trim in engine.log. No trim within
  the observation window blocks this check. The log marks the host idle cycle,
  not a count of released SDL buffers. The driver toggles the small square while
  the window restores its surfaces, checking each visible change. It then updates
  the 48 px and 144 px squares separately. Each update must copy less than one
  480 × 800 RGBA frame and more than zero bytes. Compare consecutive stats in
  commands.log. Inspect small.ppm and large.ppm for both centers, four corners
  inside each square, and the unchanged green and blue backgrounds.

### Watchdog

Run `python3 -B scripts/adapter-check.py --only watchdog.pause watchdog.block watchdog.pausedBlock`.
Each starts its own headless process with a two-second ANR timeout. After
the blue first frame a tap schedules work on the UI thread. The pause test
requires the JVM PID from stats to match the direct child and uses ps to
confirm SIGSTOP took effect during the callback. After three seconds it
sends SIGCONT in a finally block. The callback does 24 short sleeps of 25 ms
so it still has work left when resumed. Expect green pixels, resumed text
and normal exit. The independent block run sends no signals. A 12-second
main-thread sleep must trigger exit 11 with WatchdogActivity.work in the
stack before the callback can finish. The pausedBlock run applies the same
three-second stop during that sleep. It checks for 600 ms without an ANR
after resume, then requires the same exit and stack within eight seconds.
See commands.log and engine.log.

### Wheel targeting across Android windows

Run `python3 -B scripts/adapter-check.py --only framework.wheel`. On the
480 × 800 device, WheelActivity shows an article and an index in a non-modal
PopupWindow at (220,216)–(420,496). Each has its own vertical ScrollView.
Commands alternate between (100,340) outside and (320,340) inside the popup.
Each forward wheel must move only its target. Returning the article to
zero must leave the index scrolled, then the index returns to zero too.
Check baseY and panelY in commands.log and the four PNGs. These are
Android windows even in headless mode. The first displacement must remain
unchanged after 350 ms and settling. For physical input, launch the same
activity with `--jvm -Dadapter.traceScroll=true`. Both lists have 160 rows
of 96 pixels. Each adapter-scroll line gives uptime in ms, Article or Index,
absolute y and signed dy. Compare with the last physical input timestamp
to distinguish finger motion from continued scrolling after release.

### Pager release

Run `python3 -B scripts/adapter-check.py --only framework.pager framework.snap`.
The unsigned pager.apk uses AndroidX libraries from Google Maven under
Apache 2.0 (see repository LICENSE and pager/dependencies.sha256). Rebuilding
with pager/build.sh leaves the verified AARs and their extracted classes.jar
in the chosen output directory. The activity never calls scrollTo or sets
the current page. At 480 × 800, 160 dpi with bars off, target x=240.

| Center y | Widget | Expected on release |
| --- | --- | --- |
| 152 | ViewPager | Touch only, return from a short drag, then align at 480 and 0 |
| 296 | RecyclerView with PagerSnapHelper | Return, advance, return |
| 440 | Horizontal RecyclerView | Keep partial displacement, reverse to zero |
| 584 | ViewPager2 | Return, advance, return |
| 728 | ViewPager2 with user input disabled | No displacement, even transiently |

The header reports current/peak pixels per row. A small gesture must move
an enabled row before returning. Compare x=2 and x=477 in each PNG with
the page colors. Each action leaves the other four rows unchanged.
The drag case holds before release. The wheel case uses H=2,5,-5 on each
enabled pager accepting ACTION_SCROLL, H=2,-2 on the free list and H=5 on
the locked row. These commands do not verify physical gesture delivery.

Two tabs occupy the bottom half of the header. Only onPageSelected sets
their text and color. The driver checks the visible tab, then reads
currentItem and scrollState by tapping that tab. In engine.log the
adapter-tab lines distinguish selected page / current item, state /
current item and readback item / state. The wheel run also goes to page
two again and sends H=-8 (512 px at this density) back to page one.
The .states checks look for dragging, settling and idle in order without
requiring an exact callback count. A direct landing at the start edge
can skip settling. A locked pager must not dispatch motion callbacks.

Run `python3 -B scripts/adapter-check.py --only framework.nested` for
two horizontal ViewPager2 widgets. The same APK accepts
`--jvm -Dadapter.nested=true` on a manual launch. The first outer page
contains the blue and green inner pages. The second outer page is purple.
The header shows current offset / cumulative travel for each pager.
Back-to-back H=5 and H=-4 at (240,400) and (241,400) preserve two samples.
Only the inner page should move past halfway and return to blue. Separate
H=5,5,-5,-5 gestures then yield green, purple, green and blue. The inactive
pager's travel must remain unchanged, including during snap-back.
The two tabs here track the outer and inner selections respectively.

### Animated heap

Run `python3 -B scripts/adapter-check.py --only framework.heap`. For an
off comparison, prefix the command with `APKSIM_HEAP_TRIM=0`. For a separate
host memory sampler, the launch arguments are `--activity dev.apksim.adapterfixture/.HeapActivity
--jvm -Xlog:gc --jvm -Dapksim.heapTrim.log=true` on framework.apk.
The page starts the workload automatically and keeps drawing until quit.

HeapActivity fills 48 MiB of live byte arrays and 96 MiB of temporary arrays.
One second into animation it releases the latter and requests one full GC.
The driver checks the explicit full collection in the JVM log, a drop of
at least 88 MiB allowing for concurrent allocations, and a host-computed
CRC32 of all 48 MiB after ten seconds. During this interval the driver
only reads engine.log. Once sampling ends it checks that the ball changes
position and that two taps turn the page green then blue again.

In engine.log, adapter-heap lines report committed and used Java bytes,
draw count, longest draw interval in microseconds, taps and time since GC.
The peak interval covers startup. Each sample covers a separate second,
including the collection pause in the first. The driver does not impose
a machine-specific frame rate or infer process residency from Java bytes.

### HandlerThread queues

Run `python3 -B scripts/adapter-check.py --only framework.queues`.
QueueActivity starts six named HandlerThreads, drains an initial callback on
each and then posts 25 ms pulses only on the main looper. After a baseline
pulse it samples ThreadMXBean waited counts for 20 intervals. In engine.log,
`adapter-queue rewaits` is reported as the number of workers that entered
another wait in each interval. Four or more in multiple intervals fails
the idle check. An isolated burst is tolerated. A missing JVM management
API blocks only that measurement.

The same workers then verify immediate, front, normal and delayed callbacks
in order (IFND), excluding a cancelled callback whose deadline has passed.
The delayed callback must not run early. quit drops ready and future tasks
(Q), while quitSafely retains the ready one only (QR). All workers must exit.

### Frame stream subscriptions

`python3 -B scripts/adapter-check.py --only stream.still` keeps one
H.264 connection with stills throughout. A missing H.264 encoder blocks
the scenario. The 461 × 1003 device keeps its odd edges in JPEG. Compare
crop.png with reader.png excluding only the final row and column. After
the JPEG subscriber leaves, the remaining small viewport gets 230 × 500
frames with the original device dimensions in the header. JPEG rejoining
must reproduce first.jpg and bring video back to 460 × 1002. Closing it
again must reproduce reduced.png. Resetting the viewport must restore the
full cropped pixels. A subsequent key request must replay the settled PNG.
This tests the observable stream output, not internal allocation counts.

### Compressed DEX

`python3 -B scripts/adapter-check.py --only dex.cache` uses the checkout's
`testapks/reader-fixture/reader-fixture.apk` for two separate headless
processes with one fresh private APKSIM_HOME. It never clears an existing cache.
Both launches must map the saved DEX while the reader page is visible
(macOS lsof, Linux /proc/PID/maps). The cached bytes must match the APK's
deflated classes.dex, and the second launch must preserve its path, inode
and modification time. Compare cold/ and warm/ mapping.txt, screen.png
and profile.txt. The driver compares decoded image rows and complete
`--record-profile` output including MainActivity.onCreate.

### Raster image scaling

Run `python3 -B scripts/adapter-check.py --only web.scale` or add
`bridge.web.scale` on Linux x86_64. The loopback page uses embedded images,
independent of TLS. Its first GIF has the same bytes as the /pixel resource.
A 1 × 1 PNG and an opaque 32 × 20 PNG separate format and source dimensions.
All three must stay red across a 480 × 300 image. The last 32 × 20 PNG
has a transparent four-pixel border, a half-alpha band and an opaque center.
Check gif.png, pixel.png, opaque.png and alpha.png. Probe coordinates are
relative to the image at screen y=200. On the alpha PNG, (80,150) is
half-alpha and (305,150) is opaque. The original web.tls probe stays at
screen (80,150) in its own full-screen WebView.

### WebView certificate verification

Run `python3 -B scripts/adapter-check.py --only web.tls` and add
`bridge.web.tls` for the translated Linux launch. Keep webview-check.py
and webview-fixture.py alongside the driver and install OpenSSL with
`req -addext` support. The existing fixture starts loopback servers with
two different certificates for *.apksim.test. Only the first certificate
is trusted for this invocation. There is no system trust change. The tls
subdirectory contains temporary keys and must stay private.

TlsActivity puts an app-only trust manager that rejects every chain first
before creating a WebView. The first image must be red and appear in
tls/requests.log as a GET to web.apksim.test. The bad.apksim.test image
must report a TLS error and paint its green error background without
an HTTP request reaching that server. In engine.log check adapter-tls for
the app's provider order before and during the load. The app verifier
must not be called by the system WebView.

### Failed video over a cover

Run `python3 -B scripts/adapter-check.py --only web.video` or add
`bridge.web.video` on x86_64 Linux. PageActivity loads a two-color SVG
image and overlays a control-free video. The loopback server returns
404 for /missing.mp4. The button turns purple only after the image has
dimensions and the video error event reports no frame. Two taps move
the video from red to green and then remove it. Compare failed.png,
moved.png and removed.png. The white outline must move and disappear.
All eight sampled cover points must keep their colors in the same frame
as the corresponding button and outline.

The lower card starts a second video with muted inline autoplay. It fills
a 180 × 130 rounded, clipped translateZ(0) layer using object-fit:cover.
The server records GET or HEAD /autoplay.mp4 404 in media.log. The lower
marker changes only after the image loads and the video fails without
a frame. Inspect autoplay-failed.png, autoplay-moved.png and
autoplay-removed.png. Expect red, then green, then green beneath the
removed video. A browser-native error overlay is visible as a failure
of the cover-preservation check. No successful playback is required.

### CSS mask compositing

Run `python3 -B scripts/adapter-check.py --only web.mask`. The local page
compares 48% white over #423d37 with no mask, transparent and opaque
gradients, and a content-box mask excluded from a full mask using WebKit
xor and standard exclude. Transparent and ring centers must show the
original background. The no-mask rectangle, opaque rectangle and ring
edges must show one blend. Compare mask-initial.png, mask-idle.png after
3.5 seconds, and mask-repaint.png after tapping the title. The title
turns green and all rectangles move 32 px right. Five points per row
check the exposed margin, rims and center. Allow eight RGB levels from
the calculated color and three levels of change from the first capture.

The driver then taps the title again to show the rounded variant.
Compare rounded-initial.png, rounded-idle.png and rounded-repaint.png.
Both section and inner gradient have 7 px rounded corners and hidden
overflow. The first two 115 × 61 gradients exclude the content box from the
border box with 1 px padding. The second and third sections use translateZ(0).
The corner and center must show the dark background, while the left,
right and bottom edges each show a single 48% blend.
The third section repeats a 12 px mask horizontally. The first tile and
tiles two and eight periods away must each show 6 px of blended white
followed by 6 px of background, even after the 32 px shift.
Finally two taps at (137,501) switch the second element in place to the
same repeating gradient and back. Compare switch.tiles.png with
switch.restore.png. The stripes must disappear and the one-pixel border
must reappear on both sides.

### Mixed web and Android content

Run `python3 -B scripts/adapter-check.py --only web.mixed` or add
`bridge.web.mixed` for translation. To launch manually use PageActivity,
`--jvm -Dadapter.mixed=true` and the same `adapter.http` loopback origin
serving MIXED_HTML. At 480 × 800, the native cover spans (240,300) to
(480,560). The web heading is Reading progress. The canvas draws Chapter 12
on the left and Chapter 34 on the right. Only the left chapter and Open left
are exposed initially. Compare covered.png and revealed.png.

The driver checks DOM text and controls with `ui web`, visible ink with
pixels and screen targets with `ui hits`. A native view can cover a DOM
item that WebKit reports. A tap at (360,510) must remove the cover without
opening the right button. The next tap there must open it. This tests
compositing and hit routing independently of SDK text recognition.

### WebView inspection

Run `python3 -B scripts/adapter-check.py --only web.inspect` with the same
PageActivity APK used for web.http. The local page has one selected button,
visible text, an opaque cover over another button, a child covering its own
parent's text, a 60 px overflow clip, a hidden item, an iframe
and prefilled search and password inputs with synthetic values. The reader
must return the search placeholder without either value or the password
field. Inspect commands.log for a structure read, two consecutive
`ui web vID frame` calls and another structure read. All must keep the same
page and button identities. The reported box must work for a tap. Navigation
in the same Android view must replace the page identity and visible contents.
Always treat (page, item id) as a pair. Local item numbers may repeat.
Compare inspect.png with the item text. Visible child must be present while
ParentBehindChild and ClippedSuffix must be absent. A provider may omit an
ambiguous clipped line or return just its visible portion.

### Offline reader

Run `python3 -B scripts/adapter-check.py --only web.scroll` or launch dual.apk with
`--activity dev.apksim.adapterfixture/.ScrollActivity` at 480×800 px, 160 dpi,
both system bars off. Tap the fixed Android header to cycle through a scrolling
iframe document, an overflow container inside an iframe and a top-level overflow
container. Only two Android text labels are needed. The outer page deliberately
has spare height. The fixture uses default WebKit scrollbars and no gesture handlers.

Tap 展开说明. Check the right edge of the article and the bottom of each of the
three horizontal rows. Swipe left in row two, tap its newly visible option near
the lower edge and confirm only that row turns yellow. Swipe up in the article.
The fixed footer reports mode and slash-separated values for expanded, reader Y,
outer Y, other Y (frame document or container), selected row and each row's X.
Only reader Y should move vertically. Compare commands.log with the edges,
pickedEdge and position PNGs. Edge colors expose desktop scrollbar tracks
even when DOM state and clicks look correct.

In inline mode the same scenario tests `wheel X Y V H`. The native header
shows the two ACTION_SCROLL axes directly. Check H,V pairs (0.125,0),
(0.5,-0.25) and (-0.5,0.25). On row one two +0.5 horizontal ticks must
give two equal positive steps (within one CSS pixel), and -1 must return
to the start. Other rows and vertical offsets must stay still. Compare
wheel-right.png and wheel-left.png at (460,210) for green then blue.
This exercises the control command through Android and WebView. Test
physical touchpad delivery through the desktop window separately.

### Cross-origin reader

Run `python3 -B scripts/adapter-check.py --only web.cross`. The driver serves
`/reader` and `/article` on separate ephemeral ports on 127.0.0.1. It passes
the outer origin to ScrollActivity through `-Dadapter.http`. The child reports
its expanded flag and scrollY via postMessage to the exact parent origin.
The parent checks both sender and origin and appends its own scrollY to the
footer. Neither page handles gestures. The outer document has an extra
viewport of space to expose a drag sent to the wrong window.

In commands.log, `reading cross 1/0/0` confirms expansion. An upward swipe
must increase the middle number by more than 200 CSS px and turn the child's
fixed top-right square green (cross-up.png). A downward swipe must return
the child to zero and the square to blue (cross-down.png). Once both offsets
are zero the driver exercises the separate mouse input path with
`wheel 240 400 -6` and `wheel 240 400 6`. Check cross-wheelDown.png and
cross-wheelUp.png for the same green and blue transitions. The last number
must stay zero at every step. A return trip needs a measured outward movement.

Exit 0 means all selected scenarios passed. Exit 2 includes missing prerequisites (BLOCKED) or bad arguments.
Exit 1 includes a behavioral mismatch (FAIL) or a launch, transport or observation error (ERROR).
Inspect the last command and engine exit before attributing an error to the runtime. NOT_RUN never counts as coverage.

## Add a reproducer

Reduce the incident to a local input and one externally observable difference. Reuse a scenario when
the process ABI, renderer and startup state match. Isolate a new launch when the failure can abort the
process or needs different startup options. For JNI add a named probe in NativeActivity and its expected
value in NATIVE. Keep JNI class names in sync with the C exports, independent of the manifest package.
For UI add an interaction and observation to exercise and list the check ID alongside its peers.
Use a stable ID, document the affected row and expected values above, and retain the failing artifact
hash and first divergent observation. Replay the same scenario on the fix and a relevant unaffected host.

Rebuild with JDK 21, Android platform 36 and build-tools 36.0.0 (ANDROID_HOME, or BUILD_TOOLS and ANDROID_JAR).
The prebuilt libraries are from composeapp/app/src/main/jniLibs. No NDK rebuild is needed.

```bash
scratch=$(mktemp -d)
bash testapks/adapter-fixture/build.sh "$scratch/apks"
bash testapks/adapter-fixture/build.sh "$scratch/framework" --framework
bash testapks/adapter-fixture/pager/build.sh "$scratch/pager"
cp "$scratch/framework/framework.apk" "$scratch/pager/pager.apk" "$scratch/apks/"
python3 -B scripts/adapter-check.py "$scratch/apks"
```

Review changed APK contents before replacing checked-in builds. Do not include local SDKs or runtime data.
