package local.deskpanel;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;

/** Pages side by side, each as wide as the screen. A swipe always ends on a whole page. */
public final class Pager extends HorizontalScrollView {
    static final int HOME = 2;

    interface Listener { void onPage(int page); }

    Listener listener;
    private int page = HOME, thrown;

    public Pager(Context context, AttributeSet attributes) { super(context, attributes); }

    int page() { return page; }

    void go(int to) {
        ViewGroup pages = (ViewGroup) getChildAt(0);
        to = Math.max(0, Math.min(pages.getChildCount() - 1, to));
        smoothScrollTo(to * getWidth(), 0);
        if (to == page) return;
        page = to;
        if (listener != null) listener.onPage(to);
    }

    @Override protected void onMeasure(int width, int height) {
        ViewGroup pages = (ViewGroup) getChildAt(0);
        for (int i = 0; i < pages.getChildCount(); i++) {
            View v = pages.getChildAt(i);
            ViewGroup.LayoutParams size = v.getLayoutParams();
            if (size.width == MeasureSpec.getSize(width)) continue;
            size.width = MeasureSpec.getSize(width);
            v.setLayoutParams(size);
        }
        super.onMeasure(width, height);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (changed) scrollTo(page * getWidth(), 0);
    }

    /** Sliders inside must react at once, or the pager would take their drags for swipes. */
    @Override public boolean shouldDelayChildPressedState() { return false; }

    @Override public void fling(int speed) { thrown = speed; } // onTouchEvent decides where it ends

    @Override public boolean onTouchEvent(MotionEvent e) {
        thrown = 0;
        boolean taken = super.onTouchEvent(e);
        int what = e.getActionMasked();
        if (what == MotionEvent.ACTION_UP || what == MotionEvent.ACTION_CANCEL) {
            float at = (float) getScrollX() / getWidth();
            go((int) (thrown > 0 ? Math.ceil(at) : thrown < 0 ? Math.floor(at) : Math.round(at)));
        }
        return taken;
    }
}
