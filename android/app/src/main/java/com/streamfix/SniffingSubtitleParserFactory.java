package com.streamfix;

import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Consumer;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.text.CuesWithTiming;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.text.ssa.SsaParser;
import androidx.media3.extractor.text.subrip.SubripParser;
import androidx.media3.extractor.text.ttml.TtmlParser;
import androidx.media3.extractor.text.webvtt.WebvttParser;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Like Cloudstream's CustomSubtitleDecoderFactory: external subtitle files are identified by their
 * content (WEBVTT / [Script Info] / XML / SRT) instead of trusting the URL, because subtitle links
 * from providers rarely have a correct extension.
 */
@OptIn(markerClass = UnstableApi.class)
public class SniffingSubtitleParserFactory implements SubtitleParser.Factory {
    public static final String EXTERNAL_ID_PREFIX = "sfext_";
    private final DefaultSubtitleParserFactory fallback = new DefaultSubtitleParserFactory();

    private static boolean isExternal(Format f) {
        return f.id != null && f.id.contains(EXTERNAL_ID_PREFIX);
    }

    @Override
    public boolean supportsFormat(Format format) {
        return isExternal(format) || fallback.supportsFormat(format);
    }

    @Override
    public int getCueReplacementBehavior(Format format) {
        if (isExternal(format)) return Format.CUE_REPLACEMENT_BEHAVIOR_MERGE;
        return fallback.getCueReplacementBehavior(format);
    }

    @Override
    public SubtitleParser create(Format format) {
        if (isExternal(format)) return new Sniffing();
        return fallback.create(format);
    }

    static final class Sniffing implements SubtitleParser {
        private SubtitleParser real;

        private static SubtitleParser pick(byte[] data, int offset, int length) {
            int n = Math.min(length, 512);
            String head = new String(data, offset, n, StandardCharsets.UTF_8).trim();
            if (!head.isEmpty() && head.charAt(0) == '\uFEFF') head = head.substring(1).trim();
            String lower = head.toLowerCase(Locale.ROOT);
            if (lower.startsWith("webvtt")) return new WebvttParser();
            if (lower.startsWith("[script info]") || lower.contains("[v4+ styles]") || lower.contains("[v4 styles]"))
                return new SsaParser();
            if (lower.startsWith("<?xml") || lower.startsWith("<tt")) return new TtmlParser();
            return new SubripParser();
        }

        @Override
        public void parse(byte[] data, int offset, int length, OutputOptions outputOptions, Consumer<CuesWithTiming> output) {
            if (real == null) real = pick(data, offset, length);
            try {
                real.parse(data, offset, length, outputOptions, output);
            } catch (RuntimeException e) {
                // Last resort: try SRT then VTT
                if (!(real instanceof SubripParser)) {
                    real = new SubripParser();
                    real.parse(data, offset, length, outputOptions, output);
                } else {
                    real = new WebvttParser();
                    real.parse(data, offset, length, outputOptions, output);
                }
            }
        }

        @Override
        public void reset() {
            if (real != null) real.reset();
        }

        @Override
        public int getCueReplacementBehavior() {
            return Format.CUE_REPLACEMENT_BEHAVIOR_MERGE;
        }
    }
}
