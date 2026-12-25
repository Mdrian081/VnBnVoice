package com.antigem.vnbn;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Shared dark gaming UI palette and lightweight Material-styled component builders.
 * Keeps the app zero-dependency and fast while giving every card crisp elevation,
 * neon cyan/violet accents, ripple feedback, and accessible touch targets (48dp+).
 */
final class VoiceUi {
    static final int BG = 0xFF090D16;
    static final int CARD = 0xFF121A2A;
    static final int CARD_ALT = 0xFF172135;
    static final int INPUT = 0xFF0E1524;
    static final int BORDER = 0xFF26334F;
    static final int BORDER_STRONG = 0xFF33476B;
    static final int CYAN = 0xFF22D3EE;
    static final int CYAN_DIM = 0x2622D3EE;
    static final int VIOLET = 0xFF8B5CF6;
    static final int VIOLET_DARK = 0xFF6D28D9;
    static final int VIOLET_DIM = 0x288B5CF6;
    static final int GREEN = 0xFF10B981;
    static final int GREEN_DIM = 0x2410B981;
    static final int AMBER = 0xFFF59E0B;
    static final int AMBER_DIM = 0x24F59E0B;
    static final int ROSE = 0xFFF43F5E;
    static final int ROSE_DIM = 0x24F43F5E;
    static final int TEXT = 0xFFF1F5F9;
    static final int TEXT_SEC = 0xFF94A3B8;
    static final int TEXT_MUTED = 0xFF64748B;

    private VoiceUi() {}

    static int dp(Context c, float v) {
        return Math.round(c.getResources().getDisplayMetrics().density * v);
    }

    static GradientDrawable roundRect(int fill, int stroke, int strokePx, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) d.setStroke(strokePx, stroke);
        return d;
    }

    static RippleDrawable rippleRect(int fill, int stroke, int strokePx, float radiusPx, int rippleColor) {
        GradientDrawable content = roundRect(fill, stroke, strokePx, radiusPx);
        GradientDrawable mask = roundRect(0xFFFFFFFF, 0, 0, radiusPx);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    static RippleDrawable rippleGradient(int c1, int c2, int stroke, int strokePx, float radiusPx, int rippleColor) {
        GradientDrawable content = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{c1, c2});
        content.setCornerRadius(radiusPx);
        if (strokePx > 0) content.setStroke(strokePx, stroke);
        GradientDrawable mask = roundRect(0xFFFFFFFF, 0, 0, radiusPx);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    static LinearLayout card(Context c) {
        LinearLayout ll = new LinearLayout(c);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackground(roundRect(CARD, BORDER, dp(c, 1), dp(c, 16)));
        int p = dp(c, 15);
        ll.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 12);
        ll.setLayoutParams(lp);
        return ll;
    }

    static LinearLayout cardHeader(Context c, String icon, String title, String badgeText, int badgeColor) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(c, 10);
        row.setLayoutParams(rlp);

        TextView tv = new TextView(c);
        tv.setText((icon == null || icon.isEmpty() ? "" : icon + "  ") + title);
        tv.setTextColor(TEXT);
        tv.setTextSize(15.5f);
        tv.setTypeface(null, Typeface.BOLD);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (badgeText != null && !badgeText.isEmpty()) {
            TextView b = pill(c, badgeText, (badgeColor & 0x00FFFFFF) | 0x24000000, badgeColor,
                    (badgeColor & 0x00FFFFFF) | 0x55000000);
            row.addView(b);
        }
        return row;
    }

    static TextView pill(Context c, String text, int bg, int fg, int stroke) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(11);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        tv.setBackground(roundRect(bg, stroke, dp(c, 1), dp(c, 999)));
        return tv;
    }

    static TextView actionButton(Context c, String text, int c1, int c2, int textColor, int stroke) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(14.5f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setMinimumHeight(dp(c, 48));
        tv.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
        tv.setBackground(rippleGradient(c1, c2, stroke, stroke == 0 ? 0 : dp(c, 1), dp(c, 12), 0x44FFFFFF));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    static TextView outlineButton(Context c, String text, int textColor, int bgColor, int strokeColor) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(13.5f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setMinimumHeight(dp(c, 48));
        tv.setPadding(dp(c, 12), dp(c, 10), dp(c, 12), dp(c, 10));
        tv.setBackground(rippleRect(bgColor, strokeColor, dp(c, 1), dp(c, 12), 0x3322D3EE));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    static TextView chip(Context c, String text, boolean active) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setMinimumHeight(dp(c, 48));
        tv.setPadding(dp(c, 10), dp(c, 8), dp(c, 10), dp(c, 8));
        styleChip(c, tv, active);
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    static void styleChip(Context c, TextView tv, boolean active) {
        if (active) {
            tv.setTextColor(CYAN);
            tv.setBackground(rippleRect(CYAN_DIM, CYAN, dp(c, 1.2f), dp(c, 10), 0x3322D3EE));
        } else {
            tv.setTextColor(TEXT_SEC);
            tv.setBackground(rippleRect(CARD_ALT, BORDER, dp(c, 1), dp(c, 10), 0x22FFFFFF));
        }
    }

    static TextView muted(Context c, String s, float sizeSp) {
        TextView tv = new TextView(c);
        tv.setText(s);
        tv.setTextColor(TEXT_SEC);
        tv.setTextSize(sizeSp);
        tv.setLineSpacing(dp(c, 2), 1.2f);
        return tv;
    }

    /**
     * Miniature landscape phone-frame preview showing the exact highlighted dialogue capture region.
     */
    static final class DialoguePreviewView extends View {
        private float x1 = 0.12f, x2 = 0.985f, y1 = 0.55f, y2 = 1.0f;
        private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint charPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint boxFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint boxStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        DialoguePreviewView(Context c) {
            super(c);
            framePaint.setColor(0xFF0A0F1D);
            borderPaint.setColor(BORDER_STRONG);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(dp(c, 1.2f));
            charPaint.setColor(0xFF1F2D4A);
            boxFillPaint.setColor(0x3622D3EE);
            boxStrokePaint.setColor(CYAN);
            boxStrokePaint.setStyle(Paint.Style.STROKE);
            boxStrokePaint.setStrokeWidth(dp(c, 1.8f));
            linePaint.setColor(0x66F1F5F9);
            linePaint.setStrokeWidth(dp(c, 2));
            linePaint.setStrokeCap(Paint.Cap.ROUND);
            labelPaint.setColor(CYAN);
            labelPaint.setTextSize(dp(c, 10));
            labelPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            labelPaint.setTextAlign(Paint.Align.CENTER);
        }

        void setRegion(float cx1, float cx2, float cy1, float cy2) {
            x1 = Math.max(0f, Math.min(0.9f, cx1));
            x2 = Math.max(x1 + 0.08f, Math.min(1f, cx2));
            y1 = Math.max(0f, Math.min(0.92f, cy1));
            y2 = Math.max(y1 + 0.08f, Math.min(1f, cy2));
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            int maxW = Math.min(w, dp(getContext(), 280));
            int h = Math.round(maxW * 0.44f);
            setMeasuredDimension(w, Math.max(dp(getContext(), 96), h));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float pad = dp(getContext(), 6);
            float availW = getWidth() - pad * 2;
            float availH = getHeight() - pad * 2;
            float targetW = Math.min(availW, availH * 2.05f);
            float targetH = Math.min(availH, targetW / 2.05f);
            float left = (getWidth() - targetW) / 2f;
            float top = (getHeight() - targetH) / 2f;
            float r = dp(getContext(), 10);

            rect.set(left, top, left + targetW, top + targetH);
            canvas.drawRoundRect(rect, r, r, framePaint);

            // Subtle game scene silhouette (head + shoulders)
            float cx = left + targetW * 0.5f;
            float headR = targetH * 0.13f;
            canvas.drawCircle(cx, top + targetH * 0.25f, headR, charPaint);
            rect.set(cx - headR * 2.1f, top + targetH * 0.39f, cx + headR * 2.1f, top + targetH * 0.78f);
            canvas.drawRoundRect(rect, dp(getContext(), 14), dp(getContext(), 14), charPaint);

            // Highlighted dialogue capture zone
            float bx1 = left + targetW * x1;
            float bx2 = left + targetW * x2;
            float by1 = top + targetH * y1;
            float by2 = top + targetH * y2;
            rect.set(bx1, by1, bx2, by2);
            float br = dp(getContext(), 5);
            canvas.drawRoundRect(rect, br, br, boxFillPaint);
            canvas.drawRoundRect(rect, br, br, boxStrokePaint);

            // Placeholder dialogue lines inside region
            float ly1 = by1 + (by2 - by1) * 0.38f;
            float ly2 = by1 + (by2 - by1) * 0.62f;
            float lPad = dp(getContext(), 10);
            if (bx2 - bx1 > lPad * 3 && by2 - by1 > dp(getContext(), 18)) {
                canvas.drawLine(bx1 + lPad, ly1, bx2 - lPad * 1.4f, ly1, linePaint);
                canvas.drawLine(bx1 + lPad, ly2, bx2 - lPad * 3.0f, ly2, linePaint);
            }

            // Percentage badge
            String lbl = Math.round(y1 * 100) + "%–" + Math.round(y2 * 100) + "%";
            float ty = by1 > top + dp(getContext(), 16) ? by1 - dp(getContext(), 4) : by2 + dp(getContext(), 12);
            canvas.drawText(lbl, (bx1 + bx2) / 2f, ty, labelPaint);

            // Phone frame border on top
            rect.set(left, top, left + targetW, top + targetH);
            canvas.drawRoundRect(rect, r, r, borderPaint);
        }
    }
}
