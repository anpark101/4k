package com.streamfix;

import android.text.TextPaint;
import android.text.style.CharacterStyle;

/** Port of Cloudstream's OutlineSpan (source: https://github.com/androidx/media/pull/1840). */
public class OutlineSpan extends CharacterStyle {
    private final float outlineWidth;

    public OutlineSpan(float outlineWidth) {
        this.outlineWidth = outlineWidth;
    }

    @Override
    public void updateDrawState(TextPaint tp) {
        if (tp != null) tp.setStrokeWidth(outlineWidth);
    }
}
