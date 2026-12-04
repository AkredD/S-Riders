package io.sriders.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Shared Views and colors for the local library screens. */
final class Ui {
    enum Icon { BRAND, TODAY, RIDES, ROUTES, WORKOUTS, SETTINGS, ARCHIVE, STORAGE,
        DEVICES, INTEGRATIONS, ABOUT, NEXT, CHECK }

    final Context context;
    final boolean dark;
    final int surface;
    final int card;
    final int text;
    final int muted;
    final int line;
    final int accent;
    final int active;
    final int control;
    final int warn;
    final int ripple;

    Ui(Context context, boolean dark) {
        this.context = context;
        this.dark = dark;
        surface = dark ? 0xff1a1c1f : 0xfff7f9ef;
        card = dark ? 0xff25272a : 0xffe7eddf;
        text = dark ? 0xfff0f0ef : 0xff14261e;
        muted = dark ? 0xffb7b8b9 : 0xff43594c;
        line = dark ? 0xff484b4e : 0xffc5cebf;
        accent = dark ? 0xff9bc7ac : 0xff196b4c;
        active = dark ? 0xff383b3e : 0xffd3eaca;
        control = dark ? 0xff2d2f32 : 0xffd7e8d9;
        warn = dark ? 0xfff3b180 : 0xff8b380c;
        ripple = dark ? 0x309bc7ac : 0x26196b4c;
    }

    int dp(float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    LinearLayout row() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    TextView label(CharSequence value, float size, int color, boolean strong) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (strong) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    TextView heading(CharSequence value, float size) {
        TextView view = label(value, size, text, true);
        if (size >= 28) {
            view.setLetterSpacing(-0.035f);
            view.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        }
        if (Build.VERSION.SDK_INT >= 28) view.setAccessibilityHeading(true);
        return view;
    }

    void gap(LinearLayout parent, int size) {
        View gap = new View(context);
        gap.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        parent.addView(gap, new LinearLayout.LayoutParams(-1, dp(size)));
    }

    void divider(LinearLayout parent) {
        View rule = new View(context);
        rule.setBackgroundColor(line);
        rule.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        parent.addView(rule, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
    }

    GradientDrawable background(int fill, int border, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (border != Color.TRANSPARENT) shape.setStroke(dp(1), border);
        return shape;
    }

    RippleDrawable interactive(int fill, int border, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(ripple), background(fill, border, radius),
                background(Color.WHITE, Color.TRANSPARENT, radius));
    }

    Button action(CharSequence text, boolean primary, Runnable click) {
        Button button = new Button(context);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{muted, this.text}));
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(13), dp(10), dp(13), dp(10));
        button.setStateListAnimator(null);
        button.setBackground(interactive(primary ? control : Color.TRANSPARENT, primary ? accent : line, 7));
        button.setOnClickListener(v -> click.run());
        return button;
    }

    LinearLayout panel() {
        LinearLayout panel = column();
        panel.setBackground(background(card, line, 8));
        panel.setPadding(dp(14), dp(12), dp(14), dp(12));
        return panel;
    }

    View icon(Icon shape, int color) {
        return new IconView(context, shape, color);
    }

    void addIcon(LinearLayout parent, Icon icon, int color, int size, int endMargin) {
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(size), dp(size));
        iconParams.setMarginEnd(dp(endMargin));
        parent.addView(icon(icon, color), iconParams);
    }

    void entry(LinearLayout parent, CharSequence title, CharSequence summary, Icon leading,
            boolean selected, Runnable click) {
        parent.addView(entryView(title, summary, leading, selected, click), new LinearLayout.LayoutParams(-1, -2));
        divider(parent);
    }

    View entryView(CharSequence title, CharSequence summary, Icon leading, boolean selected, Runnable click) {
        return entryView(title, summary, leading, selected, null, click);
    }

    View entryView(CharSequence title, CharSequence summary, Icon leading, boolean selected, View chart, Runnable click) {
        LinearLayout view = new EntryView(context);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setMinimumHeight(dp(56));
        view.setPadding(dp(3), dp(10), dp(5), dp(10));
        view.setBackground(interactive(Color.TRANSPARENT, Color.TRANSPARENT, 4));
        if (leading != null) addIcon(view, leading, accent, 20, 12);
        LinearLayout labels = column();
        labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        labels.addView(label(title, 16, text, true));
        if (summary != null) labels.addView(label(summary, 13, muted, false));
        if (chart != null) {
            LinearLayout.LayoutParams chartParams = new LinearLayout.LayoutParams(-1, dp(36));
            chartParams.topMargin = dp(4);
            labels.addView(chart, chartParams);
        }
        view.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        addIcon(view, selected ? Icon.CHECK : Icon.NEXT, selected ? accent : muted, 20, 0);
        view.setContentDescription(summary == null ? title : title + "\n" + summary);
        view.setSelected(selected);
        view.setFocusable(true);
        view.setOnClickListener(v -> click.run());
        return view;
    }

    private static final class EntryView extends LinearLayout {
        EntryView(Context context) {
            super(context);
        }

        @Override public CharSequence getAccessibilityClassName() {
            return Button.class.getName();
        }
    }

    static final class NavigationItem extends LinearLayout {
        NavigationItem(Context context) {
            super(context);
        }

        @Override public CharSequence getAccessibilityClassName() {
            return Button.class.getName();
        }

        @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setSelected(isSelected());
        }
    }

    static final class MaxWidthColumn extends LinearLayout {
        private final int maximumWidth;

        MaxWidthColumn(Context context, int maximumWidth) {
            super(context);
            this.maximumWidth = maximumWidth;
            setOrientation(VERTICAL);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = Math.min(MeasureSpec.getSize(widthSpec), maximumWidth);
            if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) width = maximumWidth;
            super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
        }
    }

    private static final class IconView extends View {
        private final Icon icon;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        IconView(Context context, Icon icon, int color) {
            super(context);
            this.icon = icon;
            paint.setColor(color);
            paint.setStrokeWidth(1.7f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float scale = Math.min(getWidth(), getHeight()) / 24f;
            canvas.save();
            canvas.translate((getWidth() - 24 * scale) / 2f, (getHeight() - 24 * scale) / 2f);
            canvas.scale(scale, scale);
            paint.setStyle(Paint.Style.STROKE);
            switch (icon) {
                case BRAND:
                    paint.setStyle(Paint.Style.FILL);
                    outline(canvas, 1, 21, 12, 3, 18, 3, 7, 21, 1, 21);
                    outline(canvas, 11, 21, 19, 8, 23, 8, 15, 21, 11, 21);
                    break;
                case TODAY:
                    canvas.drawRoundRect(4, 5, 20, 20, 2, 2, paint);
                    outline(canvas, 4, 10, 20, 10);
                    outline(canvas, 8, 3, 8, 7);
                    outline(canvas, 16, 3, 16, 7);
                    break;
                case RIDES:
                    outline(canvas, 3, 18, 9, 7, 14, 14, 18, 8, 21, 18, 3, 18);
                    break;
                case ROUTES:
                    canvas.drawCircle(6, 5, 2, paint);
                    canvas.drawCircle(19, 19, 2, paint);
                    path.reset();
                    path.moveTo(6, 7);
                    path.lineTo(6, 14);
                    path.cubicTo(6, 19, 13, 19, 13, 14);
                    path.lineTo(13, 10);
                    path.cubicTo(13, 6, 19, 6, 19, 10);
                    path.lineTo(19, 17);
                    canvas.drawPath(path, paint);
                    break;
                case WORKOUTS:
                    outline(canvas, 2, 13, 7, 13, 10, 5, 14, 19, 17, 12, 22, 12);
                    break;
                case SETTINGS:
                    outline(canvas, 4, 6, 20, 6);
                    outline(canvas, 4, 12, 20, 12);
                    outline(canvas, 4, 18, 20, 18);
                    outline(canvas, 8, 3, 8, 9);
                    outline(canvas, 16, 9, 16, 15);
                    outline(canvas, 10, 15, 10, 21);
                    break;
                case ARCHIVE:
                    canvas.drawRoundRect(3, 4, 21, 8, 1, 1, paint);
                    outline(canvas, 5, 8, 5, 20, 19, 20, 19, 8);
                    outline(canvas, 10, 12, 14, 12);
                    break;
                case STORAGE:
                    canvas.drawRoundRect(3, 5, 21, 19, 2, 2, paint);
                    outline(canvas, 3, 14, 21, 14);
                    outline(canvas, 7, 16.5f, 9, 16.5f);
                    break;
                case DEVICES:
                    canvas.drawRoundRect(6, 3, 18, 21, 2, 2, paint);
                    outline(canvas, 9, 6, 15, 6);
                    outline(canvas, 11, 18, 13, 18);
                    break;
                case INTEGRATIONS:
                    canvas.drawCircle(6, 12, 2.5f, paint);
                    canvas.drawCircle(18, 6, 2.5f, paint);
                    canvas.drawCircle(18, 18, 2.5f, paint);
                    outline(canvas, 8.5f, 10.8f, 15.5f, 7.2f);
                    outline(canvas, 8.5f, 13.2f, 15.5f, 16.8f);
                    break;
                case ABOUT:
                    canvas.drawCircle(12, 12, 9, paint);
                    canvas.drawPoint(12, 8, paint);
                    outline(canvas, 12, 11, 12, 16);
                    break;
                case NEXT:
                    outline(canvas, 9.5f, 5, 16.5f, 12, 9.5f, 19);
                    break;
                case CHECK:
                    outline(canvas, 4.5f, 12, 9.5f, 17, 19.5f, 7);
                    break;
            }
            canvas.restore();
        }

        private void outline(Canvas canvas, float... coordinates) {
            path.reset();
            path.moveTo(coordinates[0], coordinates[1]);
            for (int i = 2; i < coordinates.length; i += 2) {
                path.lineTo(coordinates[i], coordinates[i + 1]);
            }
            canvas.drawPath(path, paint);
        }
    }
}
