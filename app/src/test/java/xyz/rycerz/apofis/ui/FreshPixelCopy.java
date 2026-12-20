package xyz.rycerz.apofis.ui;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import androidx.compose.ui.platform.ViewRootForTest;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowPixelCopy;

/**
 * PixelCopy of a window, for every test (robolectric.properties): the window's view tree drawn now, as drawnPixels
 * does, instead of the last frame the window's surface presented.
 *
 * <p>In a JVM that has already run other test classes, HWUI can drop a frame with new content (see drawnPixels). A
 * copy of the presented frame then showed an older picture: the bare page, a press that had already ended, a missing
 * glyph. Compose's captureToImage and Roborazzi's screen capture both read windows through this copy. Java, not
 * Kotlin: a shadow replaces the static methods of the shadow it extends.
 */
@Implements(value = PixelCopy.class, minSdk = Build.VERSION_CODES.O)
public class FreshPixelCopy extends ShadowPixelCopy {
  @Implementation
  protected static void request(Window source, Bitmap dest, PixelCopy.OnPixelCopyFinishedListener listener, Handler handler) {
    request(source, null, dest, listener, handler);
  }

  @Implementation
  protected static void request(
      Window source, Rect srcRect, Bitmap dest, PixelCopy.OnPixelCopyFinishedListener listener, Handler handler) {
    View root = source.getDecorView();
    invalidateCompose(root);
    Bitmap window = DrawnPixelsKt.drawWindow(root);
    try {
      Rect src = srcRect == null || srcRect.isEmpty() ? new Rect(0, 0, root.getWidth(), root.getHeight()) : srcRect;
      new Canvas(dest).drawBitmap(window, src, new Rect(0, 0, dest.getWidth(), dest.getHeight()), null);
    } finally {
      window.recycle();
    }
    // As Robolectric's own copy: on the main looper the caller waits for the answer, so it comes at once.
    if (handler.getLooper() == Looper.getMainLooper()) listener.onPixelCopyFinished(PixelCopy.SUCCESS);
    else handler.post(() -> listener.onPixelCopyFinished(PixelCopy.SUCCESS));
  }

  /** Every Compose layer is recorded again, so one the dropped frame never painted is in the copy. */
  private static void invalidateCompose(View view) {
    if (view instanceof ViewRootForTest) ((ViewRootForTest) view).invalidateDescendants();
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) invalidateCompose(group.getChildAt(i));
    }
  }
}
