# Linux x86_64 native call profile

This variant keeps the adapter APK's activities and adds ProfileActivity and a small LP64 JNI payload.
It measures selected calls, not a real application's call mix. These are local comparison points, not CI thresholds.

## Replay

Use a fresh private directory on Linux. Set ENGINE to the directory containing the tested apksim launcher,
BRIDGE to the extracted ARM64 component, and JAVA_HOME and LD_LIBRARY_PATH as for the installed engine.
The runner uses its own APKSIM_HOME and a headless process per launch. Sampling uses gcc and the
engine's private bubblewrap /data mount. No root access, perf installation or attachment is needed.

```bash
scratch=$(mktemp -d)
cp testapks/adapter-fixture/perf/{profile.apk,run.sh,sample.c,report.py,bench.c,icu-control.c} "$scratch/"
cd "$scratch"
bash run.sh native x64
bash run.sh bridge arm
bash run.sh bridge sampled-arm sample
bash run.sh native sampled-x64 sample
for run in x64 arm sampled-arm sampled-x64; do python3 report.py "$run"; done
gcc -O2 -fno-builtin icu-control.c -o icu-control -ldl -lm -lz -lEGL -lGLESv2
./icu-control
```

Use new result names for repeats. Pass multiple directories of the same mode to report.py for a pooled median.
Inspect engine.log for skipped imports, ROUNDTRIP and BENCH_DONE. Keep maps, samples and jit.map private.
Recycle the scratch directory after analysis. To rebuild profile.apk run
`bash testapks/adapter-fixture/perf/build.sh "$scratch/build"` from the checkout with the base fixture's
Android tools, clang with Android targets and ld.lld. Only the test objects and original fixture libraries
ship in the APK. Link-time placeholders supply DT_NEEDED names only.

Each operation runs in a batch calibrated to about 12 ms or more, with seven measured batches after warmup.
Use the median thread CPU time per operation from unsampled runs. The timer encloses the loop, including
input handling and the call boundary. JNI measures a Java loop making one tiny native call per iteration.
All other cases batch many operations in a single JNI call. The GL queries have no current context.

The sampled run uses ITIMER_PROF at 997 microseconds requested interval. The agent records monotonic
time, TID and host PC. report.py keeps only the worker thread during the measured batches, maps generated
PCs through Berberis perf ranges to guest block start addresses, then looks those up in the same process's
maps. Only these matches are labelled arm:. Anonymous or unmatched executable memory is not attributed
to a library. Counts are sample observations, not invocation counts. The map is taken at completion and
does not capture prior reuse of a code range.

## Measured baseline

SHA-256 prefixes: profile.apk bc0bf6c1f6a2, apksim.jar 040fd2b3eb03, libelfloader.so bead7fcfcaac,
bridge d851e87e6f4a, guest libz 32577b448407, host zlib-ng b76716b97b93, guest ICU 8b16359d685e,
host ICU 874d8a44bf66. JDK 24.0.2. One unsampled pair for this exact APK and a separate guest sample.
Times in ns per operation. The last column reports the indicated subset of the worker samples.

| Input | x86_64 | ARM64 on x86_64 | Observed path |
| --- | ---: | ---: | --- |
| CRC32 4096 before compress/uncompress | 94.58 | 3946.86 | guest libz 114/115 |
| Same CRC after round trip | 94.03 | 475.75 | guest libz 108/108 |
| compress2 level 1, 4096 bytes | 2456.80 | 17629.36 | guest libz 38/47 |
| uncompress fixed 55 bytes to 4096 | 329.61 | 5281.52 | guest libz 145/154 |
| UTF-8 to UTF-16, 4095 bytes | unavailable in APK | 15752.50 | guest libicuuc 93/93 |
| Tiny JNI call | 7.59 | 1843.15 | host libc syscall 97/103 |
| sin | 9.77 | 42.80 | guest libm 71/158, guest loop 87/158 |
| Uncontended lock and unlock | 7.00 | 28.07 | guest libc 86/103 |
| malloc and free 64 bytes | 5.35 | 28.09 | guest libc 53/106, also host proxy and libc |
| memcpy 64 bytes | 2.17 | 9.49 | guest loop 116/143 |
| memcpy 4096 bytes | 40.46 | 45.26 | host libc 144/167 |
| strlen 4095 | 27.55 | 42.54 | host libc 101/125 |
| clock_gettime monotonic | 24.87 | 29.61 | host vDSO 90/115 |
| eglGetError | 417.04 | 434.28 | host libc getpid 89/109 |
| glGetError | 32.31 | 30.70 | host libelfloader 69/141 |
| Integer loop | 0.84 | 1.63 | guest test payload 106/106 |

The CRC stays 2500853920 throughout. Before the round trip all seven guest batches cost 3934–3991 ns,
afterwards 472–477 ns. Buffer offsets 0, 1, 8 and 32 after the round trip did not reproduce the slow path.
The ordering effect does not establish the internal dispatch mechanism. Both zlib implementations restored
all bytes. They produced different lengths (guest 51, host 55) for the repetitive input. Reuse host zlib
first for stateless checksum and one-shot buffer calls where byte-identical compression is not required.
Do not pass stream state or allocator callbacks between implementations.

The native loader did not expose u_strFromUTF8_78. The separate host ICU 78 control ran the same conversion
at a median 2589 ns with 2731 UTF-16 units. This estimates a potential saving before bridge costs.
Consider a narrow conversion binding if version and error semantics match. Retain guest data and object
ownership. For JNI the sampled host libc offsets resolved via addr2line to syscall, not a specific syscall
number. Investigate bridge transitions or batching separately. The two GL queries say nothing about drawing
throughput. No end-to-end speedup, active application load or WSLg result is implied.
