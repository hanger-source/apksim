// A Metal command queued behind work that another GL thread must submit.
// Link with Foundation and Metal, pass libelfloader.dylib and libglcache.dylib.
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <dlfcn.h>

int main(int argc, char **argv) { @autoreleasepool {
  if (argc != 3) return 2;
  void *gl = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  void *metal = dlopen(argv[2], RTLD_NOW | RTLD_LOCAL);
  if (!gl || !metal) return 2;
  void (*lock)(void) = dlsym(gl, "gles_lock");
  void (*unlock)(void) = dlsym(gl, "gles_unlock");
  int (*before)(void) = dlsym(gl, "gles_before_wait");
  void (*after)(int) = dlsym(gl, "gles_after_wait");
  void (*start)(void *, int (*)(void), void (*)(int)) = dlsym(metal, "glwait_start");
  if (!start || !lock || !unlock || !before || !after) return 2;
  start((void *)main, before, after);
  id<MTLCommandQueue> queue = [MTLCreateSystemDefaultDevice() newCommandQueue];
  id<MTLCommandBuffer> first = [queue commandBuffer], second = [queue commandBuffer];
  if (!first || !second) return 2;
  [first enqueue];
  [second commit];
  lock();
  lock();
  CFAbsoluteTime t = CFAbsoluteTimeGetCurrent();
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    lock();
    [first commit];
    unlock();
  });
  [second waitUntilCompleted];
  double elapsed = CFAbsoluteTimeGetCurrent() - t;
  int depth = before();
  if (depth != 2 || elapsed >= 1 || second.status != MTLCommandBufferStatusCompleted) {
    fprintf(stderr, "FAIL: lock depth %d, %.3fs, status %ld\n", depth, elapsed, (long)second.status);
    return 1;
  }
  after(depth);
  unlock();
  unlock();
  if (before() != 0) return 1;
  printf("PASS: producer submitted during wait in %.2fms, restored nested lock\n", elapsed * 1000);
}}
