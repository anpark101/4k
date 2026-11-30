package com.streamfix;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.style.StyleSpan;
import android.util.TypedValue;

import androidx.core.content.res.ResourcesCompat;
import androidx.media3.common.text.Cue;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.SubtitleView;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of Cloudstream's SaveCaptionStyle + SubtitlesFragment helpers
 * (ui/subtitles/SubtitlesFragment.kt and ui/player/CustomSubtitleDecoderFactory.kt).
 * Same fields, same defaults, same fonts, same cue styling.
 */
public class SubtitleStyle {
    public static final String SUBTITLE_KEY = "subtitle_settings";
    public static final String SUBTITLE_AUTO_SELECT_KEY = "subs_auto_select";
    public static final int DEF_SUBS_ELEVATION = 20;

    public static final int SSA_ALIGNMENT_BOTTOM_LEFT = 1;
    public static final int SSA_ALIGNMENT_BOTTOM_CENTER = 2;
    public static final int SSA_ALIGNMENT_BOTTOM_RIGHT = 3;
    public static final int SSA_ALIGNMENT_MIDDLE_LEFT = 4;
    public static final int SSA_ALIGNMENT_MIDDLE_CENTER = 5;
    public static final int SSA_ALIGNMENT_MIDDLE_RIGHT = 6;
    public static final int SSA_ALIGNMENT_TOP_LEFT = 7;
    public static final int SSA_ALIGNMENT_TOP_CENTER = 8;
    public static final int SSA_ALIGNMENT_TOP_RIGHT = 9;

    /** SubtitleFont enum of Cloudstream: key, resource, label */
    public static final String[] FONT_KEYS = {
            "Trebuchet", "Netflix", "Google", "Open", "Futura", "Consola", "Gotham", "Lucida",
            "STIX", "TimesNewRoman", "Verdana", "Ubuntu", "Comic", "Poppins"
    };
    public static final int[] FONT_RES = {
            R.font.trebuchet_ms, R.font.netflix_sans, R.font.google_sans, R.font.open_sans, R.font.futura,
            R.font.consola, R.font.gotham, R.font.lucida_grande, R.font.stix_general, R.font.times_new_roman,
            R.font.verdana, R.font.ubuntu_regular, R.font.comic_sans, R.font.poppins_regular
    };
    public static final String[] FONT_LABELS = {
            "Trebuchet MS", "Netflix Sans", "Google Sans", "Open Sans", "Futura", "Consola", "Gotham",
            "Lucida Grande", "STIX General", "Times New Roman", "Verdana", "Ubuntu", "Comic Sans", "Poppins"
    };

    private static final float DEFAULT_MARGIN = 0.05f; // Cue default margin used by media3
    private static final Pattern CAPTION_REGEX = Pattern.compile("(-\\s?|)[\\[({][\\S\\s]*?[])}]\\s*");
    private static final Pattern LOCATION_REGEX = Pattern.compile("\\{\\\\an(\\d+)\\}", Pattern.CASE_INSENSITIVE);
    private static final Pattern[] BLOAT_REGEX = {
            Pattern.compile("Support\\s+us\\s+and\\s+become\\s+VIP\\s+member\\s+to\\s+remove\\s+all\\s+ads\\s+from\\s+(www\\.|)OpenSubtitles(\\.org|)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("Please\\s+rate\\s+this\\s+subtitle\\s+at\\s+.*\\s+Help\\s+other\\s+users\\s+to\\s+choose\\s+the\\s+best\\s+subtitles", Pattern.CASE_INSENSITIVE),
            Pattern.compile("Contact\\s(www\\.|)OpenSubtitles(\\.org|)\\s+today", Pattern.CASE_INSENSITIVE),
            Pattern.compile("Advertise\\s+your\\s+product\\s+or\\s+brand\\s+here", Pattern.CASE_INSENSITIVE),
    };

    // ---- SaveCaptionStyle fields (defaults = Cloudstream's defaultSubtitleStyle) ----
    public int foregroundColor = Color.WHITE;
    public int backgroundColor = Color.TRANSPARENT;
    public int windowColor = Color.TRANSPARENT;
    public int edgeType = CaptionStyleCompat.EDGE_TYPE_OUTLINE;
    public int edgeColor = Color.BLACK;
    public String font = null;              // one of FONT_KEYS or null (= Normal)
    public String typefaceFilePath = null;  // imported .ttf/.otf
    public int elevation = DEF_SUBS_ELEVATION; // dp
    public Float fixedTextSize = null;      // sp
    public Float edgeSize = null;           // px
    public boolean removeCaptions = false;
    public boolean removeBloat = true;
    public boolean upperCase = false;
    public boolean bold = false;
    public boolean italic = false;
    public Float backgroundRadius = null;   // px
    public Integer alignment = null;        // SSA alignment

    public static int getDefColor(int id) {
        switch (id) {
            case 0: return Color.WHITE;
            case 1: return Color.BLACK;
            default: return Color.TRANSPARENT;
        }
    }

    public SubtitleStyle copy() {
        return fromJson(toJson());
    }

    // ---------------------------------------------------------------- persistence

    public String toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("foregroundColor", foregroundColor);
            o.put("backgroundColor", backgroundColor);
            o.put("windowColor", windowColor);
            o.put("edgeType", edgeType);
            o.put("edgeColor", edgeColor);
            if (font != null) o.put("font", font);
            if (typefaceFilePath != null) o.put("typefaceFilePath", typefaceFilePath);
            o.put("elevation", elevation);
            if (fixedTextSize != null) o.put("fixedTextSize", (double) fixedTextSize);
            if (edgeSize != null) o.put("edgeSize", (double) edgeSize);
            o.put("removeCaptions", removeCaptions);
            o.put("removeBloat", removeBloat);
            o.put("upperCase", upperCase);
            o.put("bold", bold);
            o.put("italic", italic);
            if (backgroundRadius != null) o.put("backgroundRadius", (double) backgroundRadius);
            if (alignment != null) o.put("alignment", (int) alignment);
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public static SubtitleStyle fromJson(String s) {
        SubtitleStyle st = new SubtitleStyle();
        if (s == null) return st;
        try {
            JSONObject o = new JSONObject(s);
            st.foregroundColor = o.optInt("foregroundColor", st.foregroundColor);
            st.backgroundColor = o.optInt("backgroundColor", st.backgroundColor);
            st.windowColor = o.optInt("windowColor", st.windowColor);
            st.edgeType = o.optInt("edgeType", st.edgeType);
            st.edgeColor = o.optInt("edgeColor", st.edgeColor);
            st.font = o.has("font") ? o.optString("font") : null;
            st.typefaceFilePath = o.has("typefaceFilePath") ? o.optString("typefaceFilePath") : null;
            st.elevation = o.optInt("elevation", st.elevation);
            st.fixedTextSize = o.has("fixedTextSize") ? (float) o.optDouble("fixedTextSize") : null;
            st.edgeSize = o.has("edgeSize") ? (float) o.optDouble("edgeSize") : null;
            st.removeCaptions = o.optBoolean("removeCaptions", false);
            st.removeBloat = o.optBoolean("removeBloat", true);
            st.upperCase = o.optBoolean("upperCase", false);
            st.bold = o.optBoolean("bold", false);
            st.italic = o.optBoolean("italic", false);
            st.backgroundRadius = o.has("backgroundRadius") ? (float) o.optDouble("backgroundRadius") : null;
            st.alignment = o.has("alignment") ? o.optInt("alignment") : null;
        } catch (Exception ignored) {
        }
        return st;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("streamfix", Context.MODE_PRIVATE);
    }

    public static SubtitleStyle load(Context c) {
        return fromJson(prefs(c).getString(SUBTITLE_KEY, null));
    }

    public void save(Context c) {
        prefs(c).edit().putString(SUBTITLE_KEY, toJson()).apply();
    }

    public static String getAutoSelectLanguage(Context c) {
        return prefs(c).getString(SUBTITLE_AUTO_SELECT_KEY, "en");
    }

    public static void setAutoSelectLanguage(Context c, String tag) {
        prefs(c).edit().putString(SUBTITLE_AUTO_SELECT_KEY, tag).apply();
    }

    public static File fontDir(Context c) {
        File ext = c.getExternalFilesDir(null);
        File dir = new File((ext != null ? ext : c.getFilesDir()).getAbsolutePath() + "/Fonts");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    public static List<File> getSavedFonts(Context c) {
        List<File> out = new ArrayList<>();
        File[] files = fontDir(c).listFiles();
        if (files == null) return out;
        for (File f : files) {
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (n.endsWith(".ttf") || n.endsWith(".otf")) out.add(f);
        }
        return out;
    }

    // ---------------------------------------------------------------- styling

    public static int fontIndex(String key) {
        if (key == null) return -1;
        for (int i = 0; i < FONT_KEYS.length; i++) if (FONT_KEYS[i].equals(key)) return i;
        return -1;
    }

    public Typeface typeface(Context ctx) {
        if (typefaceFilePath != null) {
            try {
                return Typeface.createFromFile(new File(typefaceFilePath));
            } catch (Exception ignored) {
            }
        }
        int idx = fontIndex(font);
        if (idx >= 0) {
            try {
                Typeface t = ResourcesCompat.getFont(ctx, FONT_RES[idx]);
                if (t != null) return t;
            } catch (Throwable ignored) {
            }
        }
        return Typeface.SANS_SERIF;
    }

    public CaptionStyleCompat toCaptionStyle(Context ctx) {
        return new CaptionStyleCompat(foregroundColor, backgroundColor, windowColor, edgeType, edgeColor, typeface(ctx));
    }

    /** setSubtitleViewStyle(view, data, applyElevation=false) */
    public void applyTo(SubtitleView view) {
        if (view == null) return;
        view.setStyle(toCaptionStyle(view.getContext()));
        view.setClipToPadding(false);
        view.setClipChildren(false);
        // Cloudstream defaults to 25sp (RoundedBackgroundColorSpan breaks on override sizes)
        float size = fixedTextSize != null ? fixedTextSize : 25.0f;
        view.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        view.setBottomPaddingFraction(0.0f);
        view.setApplyEmbeddedFontSizes(false);
    }

    /** Text pre-processing done by Cloudstream's CustomDecoder (remove bloat + uppercase), kept span-safe. */
    private SpannableStringBuilder preprocess(CharSequence text) {
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        if (removeBloat) {
            for (Pattern p : BLOAT_REGEX) {
                Matcher m = p.matcher(sb.toString());
                List<int[]> ranges = new ArrayList<>();
                while (m.find()) ranges.add(new int[]{m.start(), m.end()});
                for (int i = ranges.size() - 1; i >= 0; i--) sb.replace(ranges.get(i)[0], ranges.get(i)[1], "\n");
            }
        }
        if (upperCase) {
            for (int i = 0; i < sb.length(); i++) {
                char ch = sb.charAt(i);
                char up = Character.toUpperCase(ch);
                if (up != ch) sb.replace(i, i + 1, String.valueOf(up));
            }
        }
        return sb;
    }

    /** Cue.Builder.applyStyle(style) + fixSubtitleAlignment() from Cloudstream. */
    public Cue styleCue(Cue cue) {
        Cue.Builder b = cue.buildUpon();
        // {\anX} tags in vtt/srt
        CharSequence t = b.getText();
        if (t != null) {
            Matcher lm = LOCATION_REGEX.matcher(t);
            if (lm.find()) {
                try {
                    setSubtitleAlignment(b, Integer.parseInt(lm.group(1)));
                } catch (Exception ignored) {
                }
                SpannableStringBuilder sb = new SpannableStringBuilder(t);
                Matcher m2 = LOCATION_REGEX.matcher(sb.toString());
                List<int[]> ranges = new ArrayList<>();
                while (m2.find()) ranges.add(new int[]{m2.start(), m2.end()});
                for (int i = ranges.size() - 1; i >= 0; i--) sb.delete(ranges.get(i)[0], ranges.get(i)[1]);
                b.setText(sb);
            }
        }
        return applyStyle(b).build();
    }

    public Cue.Builder applyStyle(Cue.Builder b) {
        float es = edgeSize != null ? edgeSize : 0.0f;
        // 1. remove any subtitle size set by the subtitle file (like ass)
        b.setTextSize(Cue.DIMEN_UNSET, Cue.TYPE_UNSET);
        CharSequence text = b.getText();
        if (text != null) {
            SpannableStringBuilder sb = preprocess(text);
            // 2. apply edge
            if (es > 0.0f) sb.setSpan(new OutlineSpan(es), 0, sb.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            // 3. apply bold + italic
            int tf = bold && italic ? Typeface.BOLD_ITALIC : bold ? Typeface.BOLD : italic ? Typeface.ITALIC : Typeface.NORMAL;
            if (tf != Typeface.NORMAL) sb.setSpan(new StyleSpan(tf), 0, sb.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            // 4. apply radius
            float radius = backgroundRadius != null ? backgroundRadius : 0.0f;
            if (radius > 0.0f && backgroundColor != Color.TRANSPARENT) {
                Layout.Alignment a = b.getTextAlignment();
                sb.setSpan(new RoundedBackgroundColorSpan(backgroundColor, a != null ? a : Layout.Alignment.ALIGN_CENTER,
                        2.0f + radius * 0.5f, radius), 0, sb.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            // 5. remove captions but keep styling
            if (removeCaptions) {
                Matcher m = CAPTION_REGEX.matcher(sb.toString());
                List<int[]> ranges = new ArrayList<>();
                while (m.find()) ranges.add(new int[]{m.start(), m.end()});
                for (int i = ranges.size() - 1; i >= 0; i--) sb.delete(ranges.get(i)[0], ranges.get(i)[1]);
            }
            b.setText(sb);
        }
        // 6. set alignment
        return setSubtitleAlignment(b, alignment);
    }

    private static float defaultLineOrPosition(int anchor) {
        switch (anchor) {
            case Cue.ANCHOR_TYPE_START: return DEFAULT_MARGIN;
            case Cue.ANCHOR_TYPE_MIDDLE: return 0.5f;
            case Cue.ANCHOR_TYPE_END: return 1.0f - DEFAULT_MARGIN;
            default: return Cue.DIMEN_UNSET;
        }
    }

    public static Cue.Builder setSubtitleAlignment(Cue.Builder b, Integer alignment) {
        if (alignment == null) return b;
        int a = alignment;
        Integer line = null, pos = null;
        Layout.Alignment textAlign = null;
        switch (a) {
            case SSA_ALIGNMENT_BOTTOM_LEFT: case SSA_ALIGNMENT_BOTTOM_CENTER: case SSA_ALIGNMENT_BOTTOM_RIGHT:
                line = Cue.ANCHOR_TYPE_END; break;
            case SSA_ALIGNMENT_MIDDLE_LEFT: case SSA_ALIGNMENT_MIDDLE_CENTER: case SSA_ALIGNMENT_MIDDLE_RIGHT:
                line = Cue.ANCHOR_TYPE_MIDDLE; break;
            case SSA_ALIGNMENT_TOP_LEFT: case SSA_ALIGNMENT_TOP_CENTER: case SSA_ALIGNMENT_TOP_RIGHT:
                line = Cue.ANCHOR_TYPE_START; break;
            default: break;
        }
        switch (a) {
            case SSA_ALIGNMENT_BOTTOM_LEFT: case SSA_ALIGNMENT_MIDDLE_LEFT: case SSA_ALIGNMENT_TOP_LEFT:
                pos = Cue.ANCHOR_TYPE_START; textAlign = Layout.Alignment.ALIGN_NORMAL; break;
            case SSA_ALIGNMENT_BOTTOM_CENTER: case SSA_ALIGNMENT_MIDDLE_CENTER: case SSA_ALIGNMENT_TOP_CENTER:
                pos = Cue.ANCHOR_TYPE_MIDDLE; textAlign = Layout.Alignment.ALIGN_CENTER; break;
            case SSA_ALIGNMENT_BOTTOM_RIGHT: case SSA_ALIGNMENT_MIDDLE_RIGHT: case SSA_ALIGNMENT_TOP_RIGHT:
                pos = Cue.ANCHOR_TYPE_END; textAlign = Layout.Alignment.ALIGN_OPPOSITE; break;
            default: break;
        }
        if (line != null) {
            b.setLineAnchor(line);
            b.setLine(defaultLineOrPosition(line), Cue.LINE_TYPE_FRACTION);
        }
        if (pos != null) {
            b.setPositionAnchor(pos);
            b.setPosition(defaultLineOrPosition(pos));
        }
        if (textAlign != null) b.setTextAlignment(textAlign);
        return b;
    }

    public List<Cue> styleCues(List<Cue> cues) {
        List<Cue> out = new ArrayList<>(cues.size());
        for (Cue c : cues) {
            try {
                out.add(c.bitmap != null ? c : styleCue(c));
            } catch (Throwable t) {
                out.add(c);
            }
        }
        return out;
    }
}
