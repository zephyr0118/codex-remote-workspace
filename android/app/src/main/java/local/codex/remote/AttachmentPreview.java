package local.codex.remote;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Build;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

final class AttachmentPreview {
    final View view;

    private final LinearLayout preview;
    private final ImageView thumbnail;
    private final View document;
    private final TextView name;
    private final TextView details;
    private final TextView remove;
    private final Runnable defaultPreview;
    private final boolean removable;

    AttachmentPreview(Activity activity, Ui ui, Runnable onPreview, Runnable onRemove) {
        FrameLayout host = new FrameLayout(activity);
        ui.inset(host, 5, 5, 5, 3);
        view = host;
        defaultPreview = onPreview;
        removable = onRemove != null;

        LinearLayout card = ui.horizontal();
        card.setBackground(ui.shape(Ui.PANEL, 17, 0));
        host.addView(card, new FrameLayout.LayoutParams(-1, -2));

        preview = ui.horizontal();
        preview.setBackground(ui.ripple(Color.TRANSPARENT, 16));
        preview.setMinimumHeight(ui.dp(54));
        ui.inset(preview, 6, 5, 4, 5);
        card.addView(preview, ui.weight());

        FrameLayout tile = new FrameLayout(activity);
        tile.setBackground(ui.shape(Ui.CARD, 10, 0));
        tile.setClipToOutline(true);
        tile.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        preview.addView(tile, new LinearLayout.LayoutParams(ui.dp(42), ui.dp(42)));

        thumbnail = new ImageView(activity);
        thumbnail.setScaleType(ImageView.ScaleType.CENTER_CROP);
        tile.addView(thumbnail, new FrameLayout.LayoutParams(-1, -1));
        document = new DocumentIcon(activity);
        FrameLayout.LayoutParams iconBounds = new FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER);
        tile.addView(document, iconBounds);

        ui.hgap(preview, 9);
        LinearLayout labels = ui.vertical();
        name = ui.bold("", 14, Ui.TEXT);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        labels.addView(name, ui.whole());
        ui.gap(labels, 3);
        details = ui.text("", 12, Ui.MUTED);
        details.setMaxLines(1);
        details.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(details, ui.whole());
        preview.addView(labels, ui.weight());

        remove = ui.quietButton("×", removable ? onRemove : () -> {});
        remove.setTextColor(Ui.MUTED);
        remove.setTextSize(22);
        ui.inset(remove, 0, 0, 0, 0);
        card.addView(remove, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        clear();
    }

    void show(String filename, String description, Bitmap bitmap, boolean previewable) {
        show(filename, description, bitmap, previewable ? defaultPreview : null);
    }

    void show(String filename, String description, Bitmap bitmap, Runnable previewAction) {
        display(filename, description, bitmap);
        setPreviewAction(filename, description, previewAction);
        remove.setVisibility(removable ? View.VISIBLE : View.GONE);
        remove.setContentDescription("移除附件，" + filename);
    }

    void loading(String title) {
        display(title, "", null);
        setPreviewAction(title, "", null);
        remove.setVisibility(View.GONE);
    }

    private void setPreviewAction(String filename, String description, Runnable action) {
        boolean previewable = action != null;
        preview.setOnClickListener(previewable ? tapped -> action.run() : null);
        preview.setClickable(previewable);
        preview.setFocusable(previewable);
        preview.setContentDescription(previewable ? "预览附件，" + filename + "，" + description : null);
    }

    private void display(String filename, String description, Bitmap bitmap) {
        name.setText(filename);
        details.setText(description);
        details.setVisibility(description.codePoints().allMatch(Character::isWhitespace) ? View.GONE : View.VISIBLE);
        thumbnail.setImageBitmap(bitmap);
        thumbnail.setVisibility(bitmap == null ? View.GONE : View.VISIBLE);
        document.setVisibility(bitmap == null ? View.VISIBLE : View.GONE);
        view.setVisibility(View.VISIBLE);
    }

    void clear() {
        setPreviewAction("", "", null);
        thumbnail.setImageDrawable(null);
        view.setVisibility(View.GONE);
    }

    static void openImage(Activity activity, Ui ui, String filename, Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled() || activity.isFinishing() || activity.isDestroyed()) return;
        Dialog dialog = new Dialog(activity, android.R.style.Theme_Material_NoActionBar);
        LinearLayout screen = ui.vertical();
        screen.setBackgroundColor(Ui.BG);

        LinearLayout heading = ui.horizontal();
        ui.inset(heading, 5, 4, 16, 4);
        heading.addView(ui.icon(Ui.Symbol.BACK, "关闭图片预览", Ui.TEXT, Color.TRANSPARENT, dialog::dismiss));
        LinearLayout labels = ui.vertical();
        TextView title = ui.bold(filename, 16, Ui.TEXT);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        labels.addView(title, ui.whole());
        ui.gap(labels, 3);
        labels.addView(ui.text(bitmap.getWidth() + " × " + bitmap.getHeight(), 12, Ui.MUTED), ui.whole());
        heading.addView(labels, ui.weight());
        screen.addView(heading, ui.whole());

        ZoomImage image = new ZoomImage(activity, bitmap);
        image.setContentDescription(filename);
        image.setBackgroundColor(0xFF0B0C0E);
        screen.addView(image, ui.fill());

        LinearLayout toolbar = ui.horizontal();
        ui.inset(toolbar, 10, 5, 10, 5);
        toolbar.addView(ui.quietButton("缩小", () -> image.step(1f / 1.6f)), ui.weight());
        toolbar.addView(ui.quietButton("适合屏幕", image::fit), ui.weight());
        toolbar.addView(ui.quietButton("放大", () -> image.step(1.6f)), ui.weight());
        screen.addView(toolbar, ui.whole());

        Window window = dialog.getWindow();
        if (window != null) {
            window.setStatusBarColor(Ui.BG);
            window.setNavigationBarColor(Ui.BG);
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
                screen.setOnApplyWindowInsetsListener((target, insets) -> {
                    var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    target.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                    return insets;
                });
            }
        }
        dialog.setContentView(screen);
        dialog.show();
        if (window != null) window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
    }

    private static final class DocumentIcon extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path outline = new Path();

        DocumentIcon(Activity activity) {
            super(activity);
            paint.setColor(Ui.ACCENT);
            paint.setStrokeWidth(1.45f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
            outline.moveTo(6.5f, 3);
            outline.lineTo(14, 3);
            outline.lineTo(18.5f, 7.5f);
            outline.lineTo(18.5f, 21);
            outline.lineTo(6.5f, 21);
            outline.close();
            outline.moveTo(14, 3);
            outline.lineTo(14, 8);
            outline.lineTo(18.5f, 8);
        }

        @Override protected void onDraw(Canvas canvas) {
            int save = canvas.save();
            canvas.scale(getWidth() / 24f, getHeight() / 24f);
            canvas.drawPath(outline, paint);
            canvas.drawLine(9.5f, 12, 15.5f, 12, paint);
            canvas.drawLine(9.5f, 15.5f, 15.5f, 15.5f, paint);
            canvas.restoreToCount(save);
        }
    }

    private static final class ZoomImage extends ImageView {
        private static final float MAX_ZOOM = 8f;

        private final int imageWidth;
        private final int imageHeight;
        private final Matrix transform = new Matrix();
        private final ScaleGestureDetector pinch;
        private final GestureDetector gestures;
        private float fitScale;
        private float zoom = 1f;
        private float left;
        private float top;

        ZoomImage(Activity activity, Bitmap bitmap) {
            super(activity);
            setScaleType(ScaleType.MATRIX);
            setImageBitmap(bitmap);
            imageWidth = getDrawable().getIntrinsicWidth();
            imageHeight = getDrawable().getIntrinsicHeight();
            pinch = new ScaleGestureDetector(activity, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector gesture) {
                    magnify(gesture.getScaleFactor(), gesture.getFocusX(), gesture.getFocusY());
                    return true;
                }
            });
            pinch.setQuickScaleEnabled(false);
            gestures = new GestureDetector(activity, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent event) { return true; }

                @Override public boolean onScroll(MotionEvent start, MotionEvent end, float dx, float dy) {
                    if (pinch.isInProgress() || end.getPointerCount() != 1 || zoom <= 1f) return false;
                    left -= dx;
                    top -= dy;
                    apply();
                    return true;
                }

                @Override public boolean onDoubleTap(MotionEvent event) {
                    if (zoom > 1f) fit();
                    else magnify(2.5f, event.getX(), event.getY());
                    return true;
                }

                @Override public boolean onSingleTapConfirmed(MotionEvent event) { return performClick(); }
            });
        }

        @Override protected void onSizeChanged(int width, int height, int previousWidth, int previousHeight) {
            super.onSizeChanged(width, height, previousWidth, previousHeight);
            fit();
        }

        void fit() {
            fitScale = Math.min(getWidth() / (float) imageWidth, getHeight() / (float) imageHeight);
            if (fitScale <= 0f) return;
            zoom = 1f;
            left = top = 0f;
            apply();
        }

        void step(float factor) {
            magnify(factor, getWidth() * 0.5f, getHeight() * 0.5f);
        }

        private void magnify(float factor, float focusX, float focusY) {
            if (fitScale <= 0 || !Float.isFinite(factor) || factor <= 0f) return;
            float newZoom = Math.max(1f, Math.min(MAX_ZOOM, zoom * factor));
            float ratio = newZoom / zoom;
            left = focusX - (focusX - left) * ratio;
            top = focusY - (focusY - top) * ratio;
            zoom = newZoom;
            apply();
        }

        private void apply() {
            float scale = fitScale * zoom;
            float across = imageWidth * scale;
            float down = imageHeight * scale;
            left = clamp(left, getWidth(), across);
            top = clamp(top, getHeight(), down);
            transform.setScale(scale, scale);
            transform.postTranslate(left, top);
            setImageMatrix(transform);
        }

        private static float clamp(float start, int viewport, float extent) {
            if (extent <= viewport) return (viewport - extent) / 2f;
            return Math.max(viewport - extent, Math.min(0f, start));
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            pinch.onTouchEvent(event);
            gestures.onTouchEvent(event);
            return true;
        }

        @Override public boolean performClick() { return super.performClick(); }
    }
}
