package org.telegram.ui.Components;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewPropertyAnimator;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.Theme;

import java.util.List;

/**
 * Instant, zero-leak privacy blur overlay for Recent Apps / task switcher.
 *
 * Uses GPU-accelerated RenderEffect on Android 12+ (API 31+, including Samsung A13 One UI)
 * combined with a synchronous frosted scrim overlay so SurfaceView holes and
 * WindowManager TaskSnapshotController captures cannot leak unblurred content.
 */
public class RecentsPrivacyBlurController {

    private static final float BLUR_RADIUS_DP = 28f;
    private static final float MAX_BLUR_RADIUS_PX = 80f;
    private static final int SCRIM_ALPHA_API31 = 195;
    private static final int SCRIM_ALPHA_FALLBACK = 240;
    private static final long DEACTIVATE_FADE_MS = 100L;

    private final Context context;
    private final FrameLayout rootLayout;
    private final View scrimOverlay;

    private boolean isBlurActive;
    private ViewPropertyAnimator hideAnimator;
    private Bitmap fallbackBlurBitmap;

    public RecentsPrivacyBlurController(Context context, FrameLayout rootLayout) {
        this.context = context;
        this.rootLayout = rootLayout;

        this.scrimOverlay = new View(context);
        this.scrimOverlay.setVisibility(View.GONE);
        this.scrimOverlay.setClickable(false);
        this.scrimOverlay.setFocusable(false);
        this.scrimOverlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        rootLayout.addView(scrimOverlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
    }

    public boolean isActive() {
        return isBlurActive;
    }

    public void activate(List<Dialog> visibleDialogs) {
        if (!SharedConfig.blurInRecents) {
            return;
        }

        if (hideAnimator != null) {
            hideAnimator.cancel();
            hideAnimator = null;
        }

        if (isBlurActive) {
            ensureOverlayVisible();
            return;
        }
        isBlurActive = true;

        int baseBgColor = getThemeBackgroundColor();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            float radius = Math.min(MAX_BLUR_RADIUS_PX, Math.max(1f, AndroidUtilities.dpf2(BLUR_RADIUS_DP)));
            RenderEffect blurEffect = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP);
            applyRenderEffectToChildren(blurEffect);
            applyRenderEffectToDialogs(visibleDialogs, blurEffect);
            scrimOverlay.setBackgroundColor(ColorUtils.setAlphaComponent(baseBgColor, SCRIM_ALPHA_API31));
        } else {
            applyFallbackBlur(baseBgColor);
        }

        ensureOverlayVisible();
        rootLayout.invalidate();
    }

    public void deactivate(List<Dialog> visibleDialogs, boolean animated) {
        if (!isBlurActive) {
            return;
        }
        isBlurActive = false;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            applyRenderEffectToChildren(null);
            applyRenderEffectToDialogs(visibleDialogs, null);
        }

        if (hideAnimator != null) {
            hideAnimator.cancel();
            hideAnimator = null;
        }

        if (animated && scrimOverlay.getVisibility() == View.VISIBLE) {
            hideAnimator = scrimOverlay.animate()
                    .alpha(0f)
                    .setDuration(DEACTIVATE_FADE_MS)
                    .setInterpolator(new DecelerateInterpolator())
                    .setListener(new AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(Animator animation) {
                            hideAnimator = null;
                            if (!isBlurActive) {
                                scrimOverlay.setVisibility(View.GONE);
                                scrimOverlay.setAlpha(1f);
                                recycleFallbackBitmap();
                            }
                        }

                        @Override
                        public void onAnimationCancel(Animator animation) {
                            hideAnimator = null;
                        }
                    });
            hideAnimator.start();
        } else {
            scrimOverlay.setVisibility(View.GONE);
            scrimOverlay.setAlpha(1f);
            recycleFallbackBitmap();
        }

        rootLayout.invalidate();
    }

    public void onDestroy() {
        if (hideAnimator != null) {
            hideAnimator.cancel();
            hideAnimator = null;
        }
        recycleFallbackBitmap();
    }

    private void ensureOverlayVisible() {
        scrimOverlay.setAlpha(1f);
        if (scrimOverlay.getVisibility() != View.VISIBLE) {
            scrimOverlay.setVisibility(View.VISIBLE);
        }
        if (rootLayout.indexOfChild(scrimOverlay) != rootLayout.getChildCount() - 1) {
            scrimOverlay.bringToFront();
        }
    }

    private void applyRenderEffectToChildren(RenderEffect effect) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }
        int count = rootLayout.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = rootLayout.getChildAt(i);
            if (child != null && child != scrimOverlay) {
                child.setRenderEffect(effect);
            }
        }
    }

    private void applyRenderEffectToDialogs(List<Dialog> visibleDialogs, RenderEffect effect) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || visibleDialogs == null) {
            return;
        }
        for (int i = 0; i < visibleDialogs.size(); i++) {
            Dialog dialog = visibleDialogs.get(i);
            if (dialog != null && dialog.isShowing()) {
                Window window = dialog.getWindow();
                if (window != null) {
                    View decorView = window.getDecorView();
                    if (decorView != null) {
                        decorView.setRenderEffect(effect);
                        decorView.invalidate();
                    }
                }
            }
        }
    }

    private void applyFallbackBlur(int baseBgColor) {
        recycleFallbackBitmap();
        int width = rootLayout.getWidth();
        int height = rootLayout.getHeight();
        if (width > 0 && height > 0) {
            try {
                int scaledW = Math.max(1, width / 16);
                int scaledH = Math.max(1, height / 16);
                Bitmap bmp = Bitmap.createBitmap(scaledW, scaledH, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bmp);
                canvas.scale(1f / 16f, 1f / 16f);
                rootLayout.draw(canvas);
                Utilities.stackBlurBitmap(bmp, 4);
                fallbackBlurBitmap = bmp;

                BitmapDrawable drawable = new BitmapDrawable(context.getResources(), bmp);
                drawable.setColorFilter(new PorterDuffColorFilter(
                        ColorUtils.setAlphaComponent(baseBgColor, 175),
                        PorterDuff.Mode.SRC_OVER
                ));
                scrimOverlay.setBackground(drawable);
                return;
            } catch (Throwable e) {
                FileLog.e(e);
                recycleFallbackBitmap();
            }
        }
        scrimOverlay.setBackgroundColor(ColorUtils.setAlphaComponent(baseBgColor, SCRIM_ALPHA_FALLBACK));
    }

    private void recycleFallbackBitmap() {
        if (fallbackBlurBitmap != null) {
            scrimOverlay.setBackground(null);
            if (!fallbackBlurBitmap.isRecycled()) {
                fallbackBlurBitmap.recycle();
            }
            fallbackBlurBitmap = null;
        }
    }

    private int getThemeBackgroundColor() {
        try {
            return Theme.getColor(Theme.key_windowBackgroundWhite);
        } catch (Throwable ignore) {
            return Theme.isCurrentThemeDark() ? 0xff181818 : 0xffffffff;
        }
    }
}
