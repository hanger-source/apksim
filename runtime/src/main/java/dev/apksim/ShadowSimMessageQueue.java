package dev.apksim;

import android.os.MessageQueue;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowPausedMessageQueue;

/** Preserve Android's blocking poll when the host advances the simulated clock. */
@Implements(value = MessageQueue.class, isInAndroidSdk = false)
public final class ShadowSimMessageQueue extends ShadowPausedMessageQueue {
  @Implementation
  @Override
  protected void nativePollOnce(long ptr, int timeoutMillis) {
    // Android passes -1 for a queue without a deadline. Robolectric 4.18.1
    // subtracts each clock step from every nonzero timeout, so -1 wakes every
    // idle HandlerThread on every tick. Use Android's longest poll interval.
    // A new message, barrier change or quit still wakes the original poller.
    // After an uninterrupted interval (~25 days) next() just polls again.
    super.nativePollOnce(ptr, timeoutMillis == -1 ? Integer.MAX_VALUE : timeoutMillis);
  }
}
