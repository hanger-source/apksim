package org.robolectric.shadows;

import android.content.res.AssetManager;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/** Use the same ARSC manager and configuration as the rest of AssetManager's native calls. */
@Implements(value = AssetManager.class, isInAndroidSdk = false)
public class ShadowSimAssetManager extends ShadowArscAssetManager14 {
  @Implementation
  protected static int nativeGetParentThemeIdentifier(long ptr, int resid) {
    return AssetManagerFromLong(ptr).GetParentThemeIdentifier(resid);
  }
}
