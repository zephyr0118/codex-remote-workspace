package local.codex.remote;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

class Ui {
    static final int BG = 0xFFFAF9F6;
    static final int PANEL = 0xFFFFFFFF;
    static final int CARD = 0xFFF1F0EC;
    static final int LINE = 0xFFE5E2DB;
    static final int TEXT = 0xFF20242D;
    static final int MUTED = 0xFF555D69;
    static final int DIM = 0xFF646D78;
    static final int ACCENT = 0xFF354D80;
    static final int INK = 0xFFFFFFFF;
    static final int ALERT = 0xFF8A501A;
    static final int ERROR = 0xFFA13640;
    static final int CODE = 0xFF35445F;
    static final int BUBBLE = 0xFFE9EEF7;
    static final int SELECTED = 0xFFE8EDF7;
    private static final int SELECTED_BORDER = 0xFF788AB0;

    private static final Typeface NORMAL = Typeface.create("sans-serif", Typeface.NORMAL);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private final android.content.Context context;

    Ui(android.content.Context context) {
        this.context = context;
    }

    int dp(float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout horizontal() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    LinearLayout.LayoutParams whole() {
        return new LinearLayout.LayoutParams(-1, -2);
    }

    LinearLayout.LayoutParams stand() {
        return new LinearLayout.LayoutParams(-2, -2);
    }

    LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, -2, 1);
    }

    LinearLayout.LayoutParams fill() {
        return new LinearLayout.LayoutParams(-1, 0, 1);
    }

    TextView text(CharSequence string, float size, int color) {
        TextView view = new TextView(context);
        view.setTypeface(NORMAL);
        view.setText(string);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        view.setLineSpacing(dp(2), 1f);
        return view;
    }

    TextView bold(CharSequence string, float size, int color) {
        TextView view = text(string, size, color);
        view.setTypeface(MEDIUM);
        return view;
    }

    EditText input(String hint, int lines) {
        EditText field = new EditText(context);
        field.setTypeface(NORMAL);
        field.setTextSize(15);
        field.setTextColor(TEXT);
        field.setHintTextColor(DIM);
        field.setHint(hint);
        field.setSingleLine(lines == 1);
        field.setMaxLines(lines);
        field.setGravity((lines == 1 ? Gravity.CENTER_VERTICAL : Gravity.TOP) | Gravity.START);
        field.setMinHeight(dp(48));
        StateListDrawable fieldBackground = new StateListDrawable();
        fieldBackground.addState(new int[]{android.R.attr.state_focused}, shape(CARD, 14, SELECTED_BORDER));
        fieldBackground.addState(new int[0], shape(PANEL, 14, LINE));
        field.setBackground(fieldBackground);
        inset(field, 14, 11, 14, 11);
        return field;
    }

    TextView button(String label, boolean primary, Runnable action) {
        return button(label, primary ? INK : TEXT, primary ? ACCENT : CARD, primary ? 0 : LINE, action);
    }

    TextView quietButton(String label, Runnable action) {
        return button(label, MUTED, Color.TRANSPARENT, 0, action);
    }

    private TextView button(String label, int color, int fill, int border, Runnable action) {
        Button view = new Button(context);
        view.setAllCaps(false);
        view.setText(label);
        view.setTextSize(13);
        view.setTextColor(color);
        view.setTypeface(MEDIUM);
        view.setIncludeFontPadding(false);
        view.setStateListAnimator(null);
        view.setGravity(Gravity.CENTER);
        view.setMinimumHeight(dp(48));
        view.setMinHeight(dp(48));
        view.setMinimumWidth(dp(48));
        view.setMinWidth(dp(48));
        view.setBackground(ripple(fill, 14, border));
        inset(view, 14, 8, 14, 8);
        view.setClickable(true);
        view.setFocusable(true);
        view.setOnClickListener(clicked -> action.run());
        return view;
    }

    EditText chatComposer(String hint) {
        EditText field = new EditText(context) {
            @Override protected void onMeasure(int width, int height) {
                if (MeasureSpec.getMode(height) != MeasureSpec.EXACTLY) {
                    int limit = dp(getMaxLines() == 2 ? 80 : 116);
                    if (MeasureSpec.getMode(height) == MeasureSpec.AT_MOST) {
                        limit = Math.min(limit, MeasureSpec.getSize(height));
                    }
                    height = MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST);
                }
                super.onMeasure(width, height);
            }
        };
        field.setBackground(null);
        field.setSingleLine(false);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        // Changing inputType can reset the line limits.
        field.setMinLines(1);
        field.setMaxLines(4);
        field.setMinHeight(dp(48));
        field.setTypeface(NORMAL);
        field.setTextSize(16);
        field.setTextColor(TEXT);
        field.setHintTextColor(MUTED);
        field.setHint(hint);
        field.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        field.setHorizontallyScrolling(false);
        field.setIncludeFontPadding(false);
        field.setVerticalScrollBarEnabled(true);
        inset(field, 4, 12, 9, 12);
        return field;
    }

    enum Symbol { BACK, MENU, NEW_CHAT, MORE, CLOSE, ATTACH, SEND, STOP, CAMERA, PHOTO, FILE, COPY, MODEL }

    ImageButton icon(Symbol symbol, String description, int color, int fill, Runnable action) {
        ImageButton button = new ImageButton(context);
        button.setImageDrawable(new ControlIcon(symbol, color, dp(22)));
        button.setScaleType(ImageButton.ScaleType.CENTER);
        button.setBackground(ripple(fill, 24));
        button.setPadding(0, 0, 0, 0);
        button.setContentDescription(description);
        if (!description.isEmpty()) button.setTooltipText(description);
        button.setStateListAnimator(null);
        button.setMinimumWidth(dp(48));
        button.setMinimumHeight(dp(48));
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        button.setOnClickListener(clicked -> action.run());
        return button;
    }

    private static final class ControlIcon extends Drawable {
        private final Symbol symbol;
        private final int size;
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);

        ControlIcon(Symbol symbol, int color, int size) {
            this.symbol = symbol;
            this.size = size;
            ink.setColor(color);
            ink.setStrokeWidth(1.8f);
            ink.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override public void draw(Canvas canvas) {
            int layer = canvas.save();
            canvas.translate(getBounds().left, getBounds().top);
            canvas.scale(getBounds().width() / 24f, getBounds().height() / 24f);
            switch (symbol) {
                case BACK -> {
                    canvas.drawLine(14.5f, 6, 8.5f, 12, ink);
                    canvas.drawLine(8.5f, 12, 14.5f, 18, ink);
                }
                case MENU -> {
                    canvas.drawLine(4, 8, 20, 8, ink);
                    canvas.drawLine(4, 15, 15, 15, ink);
                }
                case NEW_CHAT -> {
                    ink.setStyle(Paint.Style.STROKE);
                    canvas.drawRoundRect(3.5f, 4.5f, 20.5f, 18, 4, 4, ink);
                    canvas.drawLine(8, 18, 6, 21, ink);
                    ink.setStyle(Paint.Style.FILL);
                    canvas.drawLine(12, 8, 12, 14.5f, ink);
                    canvas.drawLine(8.5f, 11.25f, 15.5f, 11.25f, ink);
                }
                case MORE -> {
                    for (int x = 6; x <= 18; x += 6) canvas.drawCircle(x, 12, 1.45f, ink);
                }
                case CLOSE -> {
                    canvas.drawLine(7, 7, 17, 17, ink);
                    canvas.drawLine(7, 17, 17, 7, ink);
                }
                case ATTACH -> {
                    canvas.drawLine(6, 12, 18, 12, ink);
                    canvas.drawLine(12, 6, 12, 18, ink);
                }
                case SEND -> {
                    canvas.drawLine(12, 18, 12, 6, ink);
                    canvas.drawLine(12, 6, 6.5f, 11.5f, ink);
                    canvas.drawLine(12, 6, 17.5f, 11.5f, ink);
                }
                case STOP -> canvas.drawRoundRect(6, 6, 18, 18, 2, 2, ink);
                case CAMERA, PHOTO, FILE, COPY -> {
                    ink.setStyle(Paint.Style.STROKE);
                    if (symbol == Symbol.CAMERA) {
                        canvas.drawRoundRect(3, 7, 21, 19, 2, 2, ink);
                        canvas.drawCircle(12, 13, 3, ink);
                        canvas.drawLine(8, 4, 16, 4, ink);
                    } else if (symbol == Symbol.PHOTO) {
                        canvas.drawRoundRect(3, 4, 21, 20, 2, 2, ink);
                        canvas.drawCircle(8.5f, 9, 1.4f, ink);
                        canvas.drawLine(6, 17, 12.5f, 12, ink);
                        canvas.drawLine(12.5f, 12, 18, 17, ink);
                    } else if (symbol == Symbol.FILE) {
                        canvas.drawRoundRect(5, 3, 19, 21, 2, 2, ink);
                        canvas.drawLine(8, 10, 16, 10, ink);
                        canvas.drawLine(8, 14, 14, 14, ink);
                    } else {
                        canvas.drawRoundRect(4, 8, 16, 20, 2, 2, ink);
                        canvas.drawLine(9, 4, 20, 4, ink);
                        canvas.drawLine(20, 4, 20, 15, ink);
                    }
                    ink.setStyle(Paint.Style.FILL);
                }
                case MODEL -> {
                    canvas.drawLine(4, 7, 20, 7, ink);
                    canvas.drawLine(4, 17, 20, 17, ink);
                    canvas.drawCircle(9, 7, 2.6f, ink);
                    canvas.drawCircle(15, 17, 2.6f, ink);
                }
            }
            canvas.restoreToCount(layer);
        }

        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
        @Override public void setAlpha(int alpha) { ink.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { ink.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    void selected(TextView view, boolean selected) {
        view.setTextColor(selected ? ACCENT : MUTED);
        view.setBackground(ripple(selected ? SELECTED : PANEL, 12, selected ? SELECTED_BORDER : 0));
        view.setSelected(selected);
    }

    GradientDrawable shape(int color, int radius, int stroke) {
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(color);
        fill.setCornerRadius(dp(radius));
        if (stroke != 0) fill.setStroke(dp(1), stroke);
        return fill;
    }

    RippleDrawable ripple(int color, int radius) {
        return ripple(color, radius, 0);
    }

    private RippleDrawable ripple(int color, int radius, int border) {
        int pressed = color == ACCENT ? 0x25FFFFFF : 0x24096A60;
        return new RippleDrawable(ColorStateList.valueOf(pressed),
            shape(color, radius, border), shape(Color.WHITE, radius, 0));
    }

    void inset(View view, int left, int top, int right, int bottom) {
        view.setPadding(dp(left), dp(top), dp(right), dp(bottom));
    }

    void gap(LinearLayout layout, int pixels) {
        View view = new View(context);
        layout.addView(view, new LinearLayout.LayoutParams(1, dp(pixels)));
    }

    void hgap(LinearLayout layout, int pixels) {
        View view = new View(context);
        layout.addView(view, new LinearLayout.LayoutParams(dp(pixels), 1));
    }

    void labelled(TextView button, String description) {
        if (Build.VERSION.SDK_INT >= 28) button.setAccessibilityHeading(false);
        button.setContentDescription(description);
    }
}
