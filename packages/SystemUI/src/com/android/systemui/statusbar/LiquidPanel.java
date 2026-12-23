// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.statusbar;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.View;
import com.android.internal.graphics.drawable.BackgroundBlurDrawable;
import org.halcyon.liquid.Liquid;

/** Local blur region for a floating surface. Never blur the whole app behind the dialog. */
public final class LiquidPanel implements View.OnAttachStateChangeListener {
    private final View view;
    private final GradientDrawable original;
    private final int alpha;
    private final float radius;
    private Liquid glass;
    private LayerDrawable layer;
    private BackgroundBlurDrawable blur;

    public static void install(View view, int part) {
        if (view == null || !(view.getBackground() instanceof GradientDrawable)) return;
        new LiquidPanel(view, part);
    }

    private LiquidPanel(View host, int part) {
        view = host;
        original = (GradientDrawable) host.getBackground().mutate();
        alpha = original.getAlpha();
        radius = original.getCornerRadius();
        glass = Liquid.bind(view, part, radius / view.getResources().getDisplayMetrics().density,
                this::refresh);
        view.addOnAttachStateChangeListener(this);
        refresh();
    }

    @Override public void onViewAttachedToWindow(View v) { refresh(); }
    @Override public void onViewDetachedFromWindow(View v) { restore(); }

    private void replace(Drawable background) {
        int l = view.getPaddingLeft(), t = view.getPaddingTop();
        int r = view.getPaddingRight(), b = view.getPaddingBottom();
        view.setBackground(background);
        view.setPadding(l, t, r, b);
    }

    private void restore() {
        if (blur != null) blur.setBlurRadius(0);
        if (layer != null) {
            original.setAlpha(alpha);
            if (view.getBackground() == layer) replace(original);
        }
        layer = null;
        blur = null;
    }

    private void refresh() {
        if (glass == null) return;
        if (!glass.active() || !view.isAttachedToWindow()) {
            restore();
            return;
        }
        if (view.getBackground() != original && view.getBackground() != layer) return;
        try {
            if (layer == null || (blur == null) != (glass.blurRadius() == 0)) {
                restore();
                if (glass.blurRadius() > 0 && view.getViewRootImpl() != null) {
                    blur = view.getViewRootImpl().createBackgroundBlurDrawable();
                    blur.setCornerRadius(radius);
                    blur.setXfermode(null);
                }
                // Use a copy so the original callback, alpha and padding survive a toggle.
                GradientDrawable tint = new GradientDrawable();
                tint.setCornerRadius(radius);
                tint.setColor(original.getColor() != null ? original.getColor()
                        : android.content.res.ColorStateList.valueOf(0xff19222d));
                layer = new LayerDrawable(blur == null
                        ? new Drawable[]{tint, glass} : new Drawable[]{blur, tint, glass});
                replace(layer);
            }
            if (blur != null) blur.setBlurRadius(glass.blurRadius());
            int opacity = blur == null ? Math.max(86, glass.opacityPercent()) : glass.opacityPercent();
            layer.getDrawable(blur == null ? 0 : 1).setAlpha(alpha * opacity / 100);
        } catch (RuntimeException unavailable) {
            restore();
        }
    }
}
