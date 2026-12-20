package com.horizon.home;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

/** Full-screen artwork that cross-fades between titles over a subtle lower scrim. */
final class HeroWall extends FrameLayout implements Glass.Source {
    private final ImageView[] iv = new ImageView[2];
    private int front = -1;
    private final View lowerFade;

    HeroWall(Context c) {
        super(c);
        setBackgroundColor(Color.BLACK);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[] {0xFF06070C, 0xFF151A3A, 0xFF3A1D3F, 0xFF8A4A2A});
        View fallback = new View(c);
        fallback.setBackground(g);
        addView(fallback, new LayoutParams(U.MATCH, U.MATCH));
        for (int i = 0; i < 2; i++) {
            iv[i] = new ImageView(c);
            iv[i].setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv[i].setAlpha(0f);
            addView(iv[i], new LayoutParams(U.MATCH, U.MATCH));
        }
        lowerFade = new View(c);
        lowerFade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {0x00000000, 0x00000000, 0x00000000, 0x14000000, 0x40000000}));
        addView(lowerFade, new LayoutParams(U.MATCH, U.MATCH));
    }

    boolean hasImage() { return front >= 0; }

    void show(Bitmap b) {
        if (b == null) return;
        int next = front < 0 ? 0 : 1 - front;
        final ImageView n = iv[next];
        n.animate().cancel();
        n.setImageBitmap(b);
        n.bringToFront();
        lowerFade.bringToFront();
        n.setAlpha(0f);
        n.animate().alpha(1f).setDuration(front < 0 ? 500 : 420).start();
        final int old = front;
        front = next;
        if (old >= 0) {
            final ImageView o = iv[old];
            postDelayed(() -> {
                if (front != old) {
                    o.setAlpha(0f);
                    o.setImageDrawable(null); // let the old picture's memory go
                }
            }, 760);
        }
    }

    @Override
    public boolean capture(Bitmap dst, Canvas canvas) {
        if (getWidth() == 0) return false;
        canvas.drawColor(Color.BLACK);
        canvas.save();
        canvas.scale(dst.getWidth() / (float) getWidth(), dst.getHeight() / (float) getHeight());
        try {
            draw(canvas);
        } catch (Throwable t) {
            canvas.restore();
            return false;
        }
        canvas.restore();
        return true;
    }
}
