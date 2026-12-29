package com.redisplay.client;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;

/** V3 wordmark coordinates match the original 5884 x 935 artwork. */
final class WaitingView extends View {
    private static final int ORANGE = 0xffff4a12;
    private static final int RED = 0xffed1c24;
    private final Drawable mark;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final PathInterpolator snap = new PathInterpolator(.7f, 0, .2f, 1);
    private final ArgbEvaluator colors = new ArgbEvaluator();
    private final ValueAnimator blink = ValueAnimator.ofFloat(0, 510);
    private Drawable message;
    private boolean error;
    private float elapsed;
    private final Runnable pulse = new Runnable() {
        @Override public void run() {
            if (isShown() && !error && ValueAnimator.areAnimatorsEnabled()) {
                blink.start();
                postDelayed(this, 4600);
            }
        }
    };

    WaitingView(Context context) {
        super(context);
        setBackgroundColor(Color.BLACK);
        mark = context.getDrawable(R.drawable.waiting_mark);
        blink.setDuration(510);
        blink.setInterpolator(new LinearInterpolator());
        blink.addUpdateListener(a -> {
            elapsed = (Float) a.getAnimatedValue();
            invalidate();
        });
        setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        setStatus(R.string.waiting);
    }

    private Drawable problem;

    void setProblem(int hint) {
        setStatus(R.string.connection_failed);
        int art = hint == R.string.host_driver ? R.drawable.status_host_driver :
            hint == R.string.host_display ? R.drawable.status_host_display :
            hint == R.string.host_encoder ? R.drawable.status_host_encoder :
            hint == R.string.host_decoder ? R.drawable.status_host_decoder : R.drawable.status_host_problem;
        problem = getContext().getDrawable(art);
        setContentDescription("ReDisplay. " + getResources().getString(R.string.connection_failed)
            + ". " + getResources().getString(hint));
        layoutArt(getWidth(), getHeight());
        invalidate();
    }

    void setStatus(int text) {
        problem = null;
        error = text != R.string.waiting;
        int drawable = !error ? R.drawable.status_waiting :
                text == R.string.disconnected ? R.drawable.status_disconnected : R.drawable.status_connection_failed;
        message = getContext().getDrawable(drawable);
        setContentDescription("ReDisplay. " + getResources().getString(text));
        layoutArt(getWidth(), getHeight());
        schedule(isShown());
        invalidate();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        schedule(visible);
    }

    private void schedule(boolean visible) {
        removeCallbacks(pulse);
        blink.cancel();
        elapsed = 0;
        if (visible && !error && ValueAnimator.areAnimatorsEnabled()) postDelayed(pulse, 4600);
    }

    @Override protected void onDetachedFromWindow() {
        schedule(false);
        super.onDetachedFromWindow();
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        layoutArt(w, h);
    }

    private void layoutArt(int w, int h) {
        int side = Math.min(w, h);
        int width = Math.round(side * .668914f);
        int height = Math.round(width * 935f / 5884);
        int x = (w - width) / 2, y = (h - height) / 2;
        mark.setBounds(x, y, x + width, y + height);
        float em = Math.max(12 * getResources().getDisplayMetrics().density, side * .021f);
        int mw = Math.min(Math.round(w * .9f), Math.round(em * message.getIntrinsicWidth() /
                (100 * getResources().getDisplayMetrics().density)));
        int mh = Math.round(mw * (float) message.getIntrinsicHeight() / message.getIntrinsicWidth());
        int mx = (w - mw) / 2, my = Math.round(h * .922f - em * .71f - mh / 2f);
        message.setBounds(mx, my, mx + mw, my + mh);
        if (problem != null) {
            // Preserve the original status artwork and baseline, even in portrait.
            int pw = Math.min(Math.round(w * .86f), Math.round(em * .8f * problem.getIntrinsicWidth() /
                (100 * getResources().getDisplayMetrics().density)));
            int ph = Math.round(pw * (float) problem.getIntrinsicHeight() / problem.getIntrinsicWidth());
            int px = (w - pw) / 2, py = Math.round(my + mh + em * .56f);
            problem.setBounds(px, py, px + pw, py + ph);
        }
    }

    private void dot(Canvas canvas, float top, float ms) {
        float t = Math.max(0, Math.min(1, ms / 460));
        float squeeze = t < .4f ? snap.getInterpolation(t / .4f) :
                1 - snap.getInterpolation((t - .4f) / .6f);
        paint.setColor((Integer) colors.evaluate(squeeze, ORANGE, 0xff0c0c0c));
        float dx = 155 * .12f * squeeze, dy = 155 * .34f * squeeze;
        canvas.drawRect(1393 - dx, top + dy, 1548 + dx, top + 155 - dy, paint);
    }

    @Override protected void onDraw(Canvas canvas) {
        mark.draw(canvas);
        message.draw(canvas);
        if (problem != null) problem.draw(canvas);
        canvas.save();
        canvas.translate(mark.getBounds().left, mark.getBounds().top);
        canvas.scale(mark.getBounds().width() / 5884f, mark.getBounds().height() / 935f);
        if (error) {
            // Same slot and outer edges as the colon. No font punctuation.
            paint.setColor(RED);
            canvas.drawRect(1393, 37, 1548, 493, paint);
            canvas.drawRect(1393, 565, 1548, 720, paint);
        } else {
            dot(canvas, 37, elapsed);
            dot(canvas, 565, elapsed - 50);
        }
        canvas.restore();
    }
}
