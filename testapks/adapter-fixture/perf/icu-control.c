// Measure the available host implementation outside apksim. The native loader
// need not expose internal Android ICU libraries to apps.
#include <stdio.h>
#include "bench.c"

int main(void) {
  for (int batch = 0; batch <= 7; batch++) {
    long start = now(3);
    long result = Java_dev_apksim_adapterfixture_ProfileActivity_run(NULL, NULL, 12, 8192);
    long ns = now(3) - start;
    if (result != 8192 * 2731L) return 1;
    if (batch) printf("%.2f ns/op\n", ns / 8192.0);
  }
  return 0;
}
