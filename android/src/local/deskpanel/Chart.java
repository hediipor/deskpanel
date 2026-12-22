package local.deskpanel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/** The last minute and a half of one or two values. */
public final class Chart extends View {
    private static final int LENGTH = 61;
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private long[][] values;
    private int[] colors;
    private int grid, count;
    private long least;

    public Chart(Context context, AttributeSet attributes) {
        super(context, attributes);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeJoin(Paint.Join.ROUND);
    }

    /** The top of the chart is the highest value shown, but never less than this. */
    void setUp(int grid, long least, int... colors) {
        this.grid = grid;
        this.least = least;
        this.colors = colors;
        values = new long[colors.length][LENGTH];
    }

    void add(long... now) {
        for (int i = 0; i < now.length; i++) {
            System.arraycopy(values[i], 1, values[i], 0, LENGTH - 1);
            values[i][LENGTH - 1] = now[i];
        }
        count = Math.min(count + 1, LENGTH);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (values == null) return;
        float dp = getResources().getDisplayMetrics().density, width = getWidth(), height = getHeight() - 2 * dp;
        line.setStrokeWidth(dp);
        line.setColor(grid);
        for (int i = 0; i <= 2; i++) canvas.drawLine(0, dp + height * i / 2, width, dp + height * i / 2, line);
        long top = least;
        for (long[] row : values) for (long v : row) top = Math.max(top, v);
        line.setStrokeWidth(2 * dp);
        for (int i = 0; i < values.length && count > 1; i++) {
            path.rewind();
            for (int x = LENGTH - count; x < LENGTH; x++) {
                float px = width * x / (LENGTH - 1), py = dp + height * (1 - (float) values[i][x] / top);
                if (x == LENGTH - count) path.moveTo(px, py);
                else path.lineTo(px, py);
            }
            line.setColor(colors[i]);
            canvas.drawPath(path, line);
            path.lineTo(width, dp + height);
            path.lineTo(width * (LENGTH - count) / (LENGTH - 1), dp + height);
            path.close();
            fill.setColor(colors[i] & 0xFFFFFF | 0x2A000000);
            canvas.drawPath(path, fill);
        }
    }
}
