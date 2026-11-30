package com.streamfix;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.LineBackgroundSpan;

/** Port of Cloudstream's RoundedBackgroundColorSpan (rounded per-line subtitle background). */
public class RoundedBackgroundColorSpan implements LineBackgroundSpan {
    private final int backgroundColor;
    private final Layout.Alignment alignment;
    private final float padding;
    private final float radius;
    private final Paint paint = new Paint();

    public RoundedBackgroundColorSpan(int backgroundColor, Layout.Alignment alignment, float padding, float radius) {
        this.backgroundColor = backgroundColor;
        this.alignment = alignment == null ? Layout.Alignment.ALIGN_CENTER : alignment;
        this.padding = padding;
        this.radius = radius;
        paint.setColor(backgroundColor);
        paint.setAntiAlias(true);
    }

    @Override
    public void drawBackground(Canvas c, Paint p, int left, int right, int top, int baseline, int bottom,
                               CharSequence text, int start, int end, int lineNumber) {
        if (Color.alpha(backgroundColor) <= 0) return;
        float width = p.measureText(text, start, end);
        StaticLayout textLayout = StaticLayout.Builder
                .obtain(text, 0, text.length(), new TextPaint(p), Math.max(1, (int) width))
                .setAlignment(alignment)
                .setLineSpacing(0.0f, 1.0f)
                .setIncludePad(true)
                .build();
        float center = (left + right) * 0.5f;
        float textLeft;
        switch (alignment) {
            case ALIGN_NORMAL: textLeft = 0.0f; break;
            case ALIGN_OPPOSITE: textLeft = right - width; break;
            default: textLeft = center - width * 0.5f; break;
        }
        int line = Math.min(lineNumber, textLayout.getLineCount() - 1);
        float textTop = textLayout.getLineTop(line);
        float textBottom = textLayout.getLineBottom(line);
        c.drawRoundRect(textLeft - padding, textTop, textLeft + width + padding, textBottom, radius, radius, paint);
    }
}
