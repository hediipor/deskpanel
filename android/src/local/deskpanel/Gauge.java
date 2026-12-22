package local.deskpanel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.View;

/** A ring with a number inside, its name under it (the view's tag) and one line of detail. */
public final class Gauge extends View {
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface bold = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final Typeface narrow = Typeface.create("sans-serif-condensed", Typeface.NORMAL);
    private final RectF box = new RectF();
    private String value = "", unit = "", detail = "";
    private int percent, color, track, bright, dim;

    public Gauge(Context context, AttributeSet attributes) {
        super(context, attributes);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeCap(Paint.Cap.ROUND);
    }

    void colors(int color, int track, int bright, int dim) {
        this.color = color;
        this.track = track;
        this.bright = bright;
        this.dim = dim;
        invalidate();
    }

    void set(int percent, String value, String unit, String detail) {
        percent = Math.max(0, Math.min(100, percent));
        if (percent == this.percent && value.equals(this.value) && detail.equals(this.detail)) return;
        this.percent = percent;
        this.value = value;
        this.unit = unit;
        this.detail = detail;
        setContentDescription(getTag() + " " + value + " " + unit + ", " + detail);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float dp = getResources().getDisplayMetrics().density, sp = getResources().getDisplayMetrics().scaledDensity;
        float big = Math.max(1, Math.min(1.4f, getHeight() / (130 * dp))); // the Claude page has larger ones
        dp *= big;
        sp *= big;
        float width = getWidth(), middle = width / 2, line = 6 * dp, words = 36 * sp;
        float size = Math.min(width - 16 * dp, getHeight() - words - 20 * dp);
        float top = (getHeight() - size - words) / 2;
        box.set(middle - size / 2 + line / 2, top + line / 2, middle + size / 2 - line / 2, top + size - line / 2);
        ring.setStrokeWidth(line);
        ring.setColor(track);
        canvas.drawArc(box, 0, 360, false, ring);
        ring.setColor(color);
        if (percent > 0) canvas.drawArc(box, -90, 3.6f * percent, false, ring);

        text.setTextAlign(Paint.Align.LEFT);
        text.setTypeface(bold);
        text.setTextSize(12 * sp);
        float unitWidth = text.measureText(unit);
        text.setTextSize(18 * sp);
        float valueWidth = text.measureText(value);
        float room = size - 2 * line - 6 * dp;
        if (valueWidth + unitWidth > room) { // three digits and a unit: shrink the number, not the ring
            text.setTextSize(18 * sp * Math.max(0.6f, (room - unitWidth) / valueWidth));
            valueWidth = text.measureText(value);
        }
        float x = middle - (valueWidth + unitWidth) / 2, y = box.centerY() - (text.ascent() + text.descent()) / 2;
        text.setColor(bright);
        canvas.drawText(value, x, y, text);
        text.setTextSize(12 * sp);
        text.setColor(dim);
        canvas.drawText(unit, x + valueWidth, y, text);

        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(13 * sp);
        text.setColor(bright);
        canvas.drawText(String.valueOf(getTag()), middle, top + size + 17 * sp, text);
        text.setTypeface(narrow);
        text.setColor(dim);
        canvas.drawText(detail, middle, top + size + 33 * sp, text);
    }
}
