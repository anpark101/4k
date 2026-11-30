package com.streamfix;

import android.content.Context;
import android.graphics.Color;
import android.os.Bundle;
import android.text.SpannableString;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.text.Cue;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.SubtitleView;

import com.jaredrummler.android.colorpicker.ColorPickerDialog;
import com.jaredrummler.android.colorpicker.ColorPickerDialogListener;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Port of Cloudstream's SubtitlesFragment (subtitle_settings.xml): same options, same lists,
 * same live preview, hold any row to reset it to default.
 */
public class SubtitlesActivity extends AppCompatActivity implements ColorPickerDialogListener {

    private SubtitleStyle state;
    private SubtitleView preview;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.subtitle_settings);
        state = SubtitleStyle.load(this);
        preview = findViewById(R.id.subtitle_text);

        TextView importText = findViewById(R.id.subs_import_text);
        importText.setText(getString(R.string.subs_import_text, SubtitleStyle.fontDir(this).getAbsolutePath()));

        updateState();

        setupColor(R.id.subs_text_color, 0);
        setupColor(R.id.subs_outline_color, 1);
        setupColor(R.id.subs_background_color, 2);
        setupColor(R.id.subs_window_color, 3);

        // Elevation: None + 10dp..400dp
        View elevation = findViewById(R.id.subs_subtitle_elevation);
        elevation.setOnClickListener(v -> {
            List<Integer> values = new ArrayList<>();
            List<String> names = new ArrayList<>();
            values.add(0);
            names.add(getString(R.string.none));
            for (int x = 1; x <= 40; x++) { values.add(x * 10); names.add((x * 10) + "dp"); }
            SelectionDialog.show(this, names, values.indexOf(state.elevation), ((TextView) v).getText().toString(), false, null, i -> {
                state.elevation = values.get(i);
                updateState();
            });
        });
        elevation.setOnLongClickListener(v -> { state.elevation = SubtitleStyle.DEF_SUBS_ELEVATION; resetToast(); return true; });

        // Background radius: None + 5px..50px
        View radius = findViewById(R.id.subs_background_radius);
        radius.setOnClickListener(v -> {
            List<Integer> values = new ArrayList<>();
            List<String> names = new ArrayList<>();
            values.add(null);
            names.add(getString(R.string.none));
            for (int x = 1; x <= 10; x++) { values.add(x * 5); names.add((x * 5) + "px"); }
            Integer cur = state.backgroundRadius == null ? null : (int) (float) state.backgroundRadius;
            SelectionDialog.show(this, names, values.indexOf(cur), ((TextView) v).getText().toString(), false, null, i -> {
                Integer val = values.get(i);
                state.backgroundRadius = val == null ? null : (float) (int) val;
                updateState();
            });
        });
        radius.setOnLongClickListener(v -> { state.backgroundRadius = null; resetToast(); return true; });

        // Alignment
        View align = findViewById(R.id.subs_subtitle_alignment);
        align.setOnClickListener(v -> {
            Integer[] vals = {null, SubtitleStyle.SSA_ALIGNMENT_BOTTOM_LEFT, SubtitleStyle.SSA_ALIGNMENT_BOTTOM_CENTER,
                    SubtitleStyle.SSA_ALIGNMENT_BOTTOM_RIGHT, SubtitleStyle.SSA_ALIGNMENT_MIDDLE_LEFT,
                    SubtitleStyle.SSA_ALIGNMENT_MIDDLE_CENTER, SubtitleStyle.SSA_ALIGNMENT_MIDDLE_RIGHT,
                    SubtitleStyle.SSA_ALIGNMENT_TOP_LEFT, SubtitleStyle.SSA_ALIGNMENT_TOP_CENTER, SubtitleStyle.SSA_ALIGNMENT_TOP_RIGHT};
            int[] labels = {R.string.automatic, R.string.bottom_left, R.string.bottom_center, R.string.bottom_right,
                    R.string.middle_left, R.string.middle_center, R.string.middle_right, R.string.top_left,
                    R.string.top_center, R.string.top_right};
            List<String> names = new ArrayList<>();
            for (int l : labels) names.add(getString(l));
            int cur = 0;
            for (int i = 0; i < vals.length; i++) {
                if ((vals[i] == null && state.alignment == null) || (vals[i] != null && vals[i].equals(state.alignment))) cur = i;
            }
            SelectionDialog.show(this, names, cur, ((TextView) v).getText().toString(), false, null, i -> {
                state.alignment = vals[i];
                updateState();
            });
        });
        align.setOnLongClickListener(v -> { state.alignment = null; resetToast(); return true; });

        // Edge type
        View edgeType = findViewById(R.id.subs_edge_type);
        edgeType.setOnClickListener(v -> {
            int[] vals = {CaptionStyleCompat.EDGE_TYPE_NONE, CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                    CaptionStyleCompat.EDGE_TYPE_DEPRESSED, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                    CaptionStyleCompat.EDGE_TYPE_RAISED};
            List<String> names = new ArrayList<>();
            names.add(getString(R.string.subtitles_none));
            names.add(getString(R.string.subtitles_outline));
            names.add(getString(R.string.subtitles_depressed));
            names.add(getString(R.string.subtitles_shadow));
            names.add(getString(R.string.subtitles_raised));
            int cur = 0;
            for (int i = 0; i < vals.length; i++) if (vals[i] == state.edgeType) cur = i;
            SelectionDialog.show(this, names, cur, ((TextView) v).getText().toString(), false, null, i -> {
                state.edgeType = vals[i];
                updateState();
            });
        });
        edgeType.setOnLongClickListener(v -> { state.edgeType = CaptionStyleCompat.EDGE_TYPE_OUTLINE; resetToast(); return true; });

        // Font size: Normal + 6sp..60sp
        View fontSize = findViewById(R.id.subs_font_size);
        fontSize.setOnClickListener(v -> {
            List<Float> vals = new ArrayList<>();
            List<String> names = new ArrayList<>();
            vals.add(null);
            names.add(getString(R.string.normal));
            for (int i = 6; i <= 60; i++) { vals.add((float) i); names.add(i + "sp"); }
            SelectionDialog.show(this, names, vals.indexOf(state.fixedTextSize), ((TextView) v).getText().toString(), false, null, i -> {
                state.fixedTextSize = vals.get(i);
                updateState();
            });
        });
        fontSize.setOnLongClickListener(v -> { state.fixedTextSize = null; resetToast(); return true; });

        // Edge size: Normal + 1px..60px
        View edgeSize = findViewById(R.id.subs_edge_size);
        edgeSize.setOnClickListener(v -> {
            List<Float> vals = new ArrayList<>();
            List<String> names = new ArrayList<>();
            vals.add(null);
            names.add(getString(R.string.normal));
            for (int i = 1; i <= 60; i++) { vals.add((float) i); names.add(i + "px"); }
            SelectionDialog.show(this, names, vals.indexOf(state.edgeSize), ((TextView) v).getText().toString(), false, null, i -> {
                state.edgeSize = vals.get(i);
                updateState();
            });
        });
        edgeSize.setOnLongClickListener(v -> { state.edgeSize = null; resetToast(); return true; });

        // Switches
        bindSwitch(R.id.subtitles_remove_bloat, state.removeBloat, (b, c) -> state.removeBloat = c);
        bindSwitch(R.id.subtitles_uppercase, state.upperCase, (b, c) -> { state.upperCase = c; updateState(); });
        bindSwitch(R.id.subtitles_remove_captions, state.removeCaptions, (b, c) -> state.removeCaptions = c);
        bindSwitch(R.id.subtitles_bold, state.bold, (b, c) -> { state.bold = c; updateState(); });
        bindSwitch(R.id.subtitles_italic, state.italic, (b, c) -> { state.italic = c; updateState(); });
        // Online subtitle downloads / language filter are Cloudstream-only features
        findViewById(R.id.subtitles_filter_sub_lang).setVisibility(View.GONE);
        findViewById(R.id.subs_download_languages).setVisibility(View.GONE);

        // Font
        View fontRow = findViewById(R.id.subs_font);
        fontRow.setOnClickListener(v -> {
            List<String> names = new ArrayList<>();
            names.add(getString(R.string.normal));
            Collections.addAll(names, SubtitleStyle.FONT_LABELS);
            List<File> saved = SubtitleStyle.getSavedFonts(this);
            for (File f : saved) names.add(f.getName());
            int cur = -1;
            for (int i = 0; i < saved.size(); i++) if (saved.get(i).getAbsolutePath().equals(state.typefaceFilePath)) cur = 1 + SubtitleStyle.FONT_KEYS.length + i;
            if (cur == -1) cur = state.font == null ? 0 : 1 + SubtitleStyle.fontIndex(state.font);
            SelectionDialog.show(this, names, cur, ((TextView) v).getText().toString(), false, null, i -> {
                int base = 1 + SubtitleStyle.FONT_KEYS.length;
                if (i == 0) { state.font = null; state.typefaceFilePath = null; }
                else if (i < base) { state.font = SubtitleStyle.FONT_KEYS[i - 1]; state.typefaceFilePath = null; }
                else { state.typefaceFilePath = saved.get(i - base).getAbsolutePath(); state.font = null; }
                updateState();
            });
        });
        fontRow.setOnLongClickListener(v -> { state.font = null; state.typefaceFilePath = null; resetToast(); return true; });

        // Auto-select language
        View autoLang = findViewById(R.id.subs_auto_select_language);
        autoLang.setOnClickListener(v -> {
            List<String> tags = new ArrayList<>();
            List<String> names = new ArrayList<>();
            tags.add(getString(R.string.none));
            names.add(getString(R.string.none));
            List<String[]> langs = new ArrayList<>();
            for (String iso : Locale.getISOLanguages()) {
                String n = new Locale(iso).getDisplayLanguage(Locale.ENGLISH);
                if (n != null && !n.isEmpty() && !n.equals(iso)) langs.add(new String[]{iso, n});
            }
            Collections.sort(langs, (a, b) -> a[1].compareToIgnoreCase(b[1]));
            for (String[] l : langs) { tags.add(l[0]); names.add(l[1]); }
            SelectionDialog.show(this, names, tags.indexOf(SubtitleStyle.getAutoSelectLanguage(this)),
                    ((TextView) v).getText().toString(), true, null, i -> SubtitleStyle.setAutoSelectLanguage(this, tags.get(i)));
        });
        autoLang.setOnLongClickListener(v -> { SubtitleStyle.setAutoSelectLanguage(this, "en"); resetToast(); return true; });

        findViewById(R.id.cancel_btt).setOnClickListener(v -> finish());
        findViewById(R.id.apply_btt).setOnClickListener(v -> {
            state.save(this);
            setResult(RESULT_OK);
            finish();
        });
    }

    private void bindSwitch(int id, boolean value, CompoundButton.OnCheckedChangeListener l) {
        CompoundButton sw = findViewById(id);
        sw.setChecked(value);
        sw.setOnCheckedChangeListener(l);
    }

    private void resetToast() {
        updateState();
        Toast.makeText(this, R.string.subs_default_reset_toast, Toast.LENGTH_SHORT).show();
    }

    private void setupColor(int viewId, int id) {
        View v = findViewById(viewId);
        v.setOnClickListener(x -> ColorPickerDialog.newBuilder()
                .setDialogId(id)
                .setShowAlphaSlider(true)
                .setColor(getColorFor(id))
                .show(this));
        v.setOnLongClickListener(x -> {
            setColor(id, null);
            Toast.makeText(this, R.string.subs_default_reset_toast, Toast.LENGTH_SHORT).show();
            return true;
        });
    }

    private int getColorFor(int id) {
        int color;
        switch (id) {
            case 0: color = state.foregroundColor; break;
            case 1: color = state.edgeColor; break;
            case 2: color = state.backgroundColor; break;
            case 3: color = state.windowColor; break;
            default: color = Color.TRANSPARENT;
        }
        return color == Color.TRANSPARENT ? Color.BLACK : color;
    }

    private void setColor(int id, Integer color) {
        int real = color != null ? color : SubtitleStyle.getDefColor(id);
        switch (id) {
            case 0: state.foregroundColor = real; break;
            case 1: state.edgeColor = real; break;
            case 2: state.backgroundColor = real; break;
            case 3: state.windowColor = real; break;
            default: break;
        }
        updateState();
    }

    private void updateState() {
        String text = getString(R.string.subtitles_example_text);
        SpannableString fixed = SpannableString.valueOf(state.upperCase ? text.toUpperCase(Locale.ROOT) : text);
        state.applyTo(preview);
        List<Cue> cues = new ArrayList<>();
        cues.add(state.applyStyle(new Cue.Builder().setText(fixed)).build());
        preview.setCues(cues);
    }

    @Override
    public void onColorSelected(int dialogId, int color) {
        setColor(dialogId, color);
    }

    @Override
    public void onDialogDismissed(int dialogId) {
    }

    /** Used by the player to open this screen. */
    public static android.content.Intent intent(Context c) {
        return new android.content.Intent(c, SubtitlesActivity.class);
    }
}
