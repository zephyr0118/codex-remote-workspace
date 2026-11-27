package local.codex.remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

final class HomeIcon extends View {
    enum Kind { SEARCH, PLUS, REFRESH, PIN, STACK, FOLDER, CHAT, RIGHT, DOWN, MENU, CLOSE,
        CLOCK, INBOX, ARCHIVE, COMPUTER, MORE, COMPOSE }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final int size;
    private Kind kind;

    HomeIcon(Context context, int size) {
        super(context);
        this.size = size;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(1.8f);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void show(Kind next, int color) {
        boolean changed = kind != next;
        if (changed) {
            kind = next;
            updatePath();
        }
        if (changed || paint.getColor() != color) {
            paint.setColor(color);
            invalidate();
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.save();
        canvas.translate((getWidth() - size) / 2f, (getHeight() - size) / 2f);
        float scale = size / 24f;
        canvas.scale(scale, scale);
        canvas.drawPath(path, paint);
        canvas.restore();
    }

    private void updatePath() {
        path.reset();
        switch (kind) {
            case SEARCH -> {
                path.addCircle(10.2f, 10.2f, 5.7f, Path.Direction.CW);
                stroke(14.4f, 14.4f, 19.3f, 19.3f);
            }
            case PLUS -> {
                stroke(12, 5.5f, 12, 18.5f);
                stroke(5.5f, 12, 18.5f, 12);
            }
            case REFRESH -> {
                path.addArc(4.8f, 4.8f, 19.2f, 19.2f, -33, 300);
                stroke(19.4f, 4.9f, 19.4f, 9.2f, 15.1f, 9.2f);
            }
            case PIN -> {
                stroke(14.5f, 3.7f, 20.1f, 9.3f, 16.7f, 10.5f, 14.7f, 12.5f, 14.8f, 16.2f,
                    13.4f, 17.5f, 6.5f, 10.6f, 7.8f, 9.2f, 11.5f, 9.3f, 13.5f, 7.3f, 14.5f, 3.7f);
                stroke(10.3f, 13.7f, 4.5f, 19.5f);
            }
            case STACK -> {
                stroke(4, 7.1f, 12, 3.7f, 20, 7.1f, 12, 10.5f, 4, 7.1f);
                stroke(4, 12, 12, 15.4f, 20, 12);
                stroke(4, 16.8f, 12, 20.2f, 20, 16.8f);
            }
            case FOLDER -> stroke(4, 6, 9.2f, 6, 11.5f, 8.4f, 20, 8.4f, 20, 18.2f,
                4, 18.2f, 4, 6);
            case CHAT -> {
                path.moveTo(7, 5.3f);
                path.lineTo(17, 5.3f);
                path.quadTo(20, 5.3f, 20, 8.3f);
                path.lineTo(20, 14.4f);
                path.quadTo(20, 17.4f, 17, 17.4f);
                path.lineTo(10.2f, 17.4f);
                path.lineTo(6.3f, 20.4f);
                path.lineTo(6.3f, 17.3f);
                path.quadTo(4, 17, 4, 14.4f);
                path.lineTo(4, 8.3f);
                path.quadTo(4, 5.3f, 7, 5.3f);
            }
            case RIGHT -> stroke(9, 6, 15, 12, 9, 18);
            case DOWN -> stroke(6, 9, 12, 15, 18, 9);
            case MENU -> {
                stroke(4, 6.5f, 20, 6.5f);
                stroke(4, 12, 16, 12);
                stroke(4, 17.5f, 12, 17.5f);
            }
            case CLOSE -> {
                stroke(6.5f, 6.5f, 17.5f, 17.5f);
                stroke(17.5f, 6.5f, 6.5f, 17.5f);
            }
            case CLOCK -> {
                path.addCircle(12, 12, 8, Path.Direction.CW);
                stroke(12, 7.5f, 12, 12, 15, 14);
            }
            case INBOX -> {
                stroke(4, 13, 7, 6, 17, 6, 20, 13, 20, 18, 4, 18, 4, 13, 8, 13,
                    9.5f, 15, 14.5f, 15, 16, 13, 20, 13);
            }
            case ARCHIVE -> {
                stroke(4, 5, 20, 5, 20, 9, 4, 9, 4, 5);
                stroke(6, 9, 6, 19, 18, 19, 18, 9);
                stroke(10, 12.5f, 14, 12.5f);
            }
            case COMPUTER -> {
                stroke(4, 5, 20, 5, 20, 16, 4, 16, 4, 5);
                stroke(12, 16, 12, 19);
                stroke(8, 19, 16, 19);
            }
            case MORE -> {
                for (int x = 6; x <= 18; x += 6) path.addCircle(x, 12, .85f, Path.Direction.CW);
            }
            case COMPOSE -> {
                stroke(10, 5, 5, 5, 5, 19, 19, 19, 19, 14);
                stroke(11, 13, 12, 9, 18, 3, 21, 6, 15, 12, 11, 13);
            }
        }
    }

    private void stroke(float... points) {
        path.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
    }
}
