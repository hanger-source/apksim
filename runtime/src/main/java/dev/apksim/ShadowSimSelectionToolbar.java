package dev.apksim;

import android.content.Context;
import android.os.ServiceManager;
import android.view.selectiontoolbar.SelectionToolbarManager;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/** FloatingToolbarPopup can draw in the activity itself when there is no remote toolbar renderer. */
@Implements(value = SelectionToolbarManager.class, isInAndroidSdk = false)
public class ShadowSimSelectionToolbar {
  @Implementation
  protected static boolean isRemoteSelectionToolbarEnabled(Context context) {
    // Asking Context to create a remote manager without its binder calls getServiceOrThrow.
    return ServiceManager.checkService(Context.SELECTION_TOOLBAR_SERVICE) != null
        && Shadow.<Boolean, SelectionToolbarManager>directlyOn(SelectionToolbarManager.class,
            "isRemoteSelectionToolbarEnabled", ClassParameter.from(Context.class, context));
  }
}
