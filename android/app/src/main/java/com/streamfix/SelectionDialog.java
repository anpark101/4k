package com.streamfix;

import android.app.Activity;
import android.util.SparseBooleanArray;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.AbsListView;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import java.util.ArrayList;
import java.util.List;

/** Port of Cloudstream's SingleSelectionHelper.showDialog / showMultiDialog (bottom_selection_dialog.xml). */
public final class SelectionDialog {
    public interface Single { void onPick(int index); }
    public interface Multi { void onPick(List<Integer> indexes); }

    private SelectionDialog() {}

    public static void show(Activity act, List<String> items, int selectedIndex, String name, boolean showApply,
                            Runnable dismiss, Single callback) {
        List<Integer> sel = new ArrayList<>();
        sel.add(selectedIndex);
        build(act, items, sel, name, showApply, false, list -> { if (!list.isEmpty()) callback.onPick(list.get(0)); }, dismiss);
    }

    public static void showMulti(Activity act, List<String> items, List<Integer> selected, String name,
                                 Runnable dismiss, Multi callback) {
        build(act, items, selected, name, true, true, callback, dismiss);
    }

    private static void build(Activity act, List<String> items, List<Integer> selectedIndex, String name,
                              boolean showApply, boolean isMultiSelect, Multi callback, Runnable dismiss) {
        if (act == null || act.isFinishing()) return;
        View root = LayoutInflater.from(act).inflate(R.layout.bottom_selection_dialog, null, false);
        AlertDialog dialog = new AlertDialog.Builder(act, R.style.AlertDialogCustom).setView(root).create();
        dialog.show();

        boolean realShowApply = showApply || isMultiSelect;
        ListView listView = root.findViewById(R.id.listview1);
        TextView textView = root.findViewById(R.id.text1);
        View applyButton = root.findViewById(R.id.apply_btt);
        View cancelButton = root.findViewById(R.id.cancel_btt);
        View applyHolder = root.findViewById(R.id.apply_btt_holder);

        applyHolder.setVisibility(realShowApply ? View.VISIBLE : View.GONE);
        if (!realShowApply) {
            LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) listView.getLayoutParams();
            params.setMargins(params.leftMargin, params.topMargin, params.rightMargin, 0);
            listView.setLayoutParams(params);
        }
        textView.setText(name);
        textView.setVisibility(name == null || name.trim().isEmpty() ? View.GONE : View.VISIBLE);

        ArrayAdapter<String> adapter = new ArrayAdapter<>(act, R.layout.sort_bottom_single_choice);
        adapter.addAll(items);
        listView.setAdapter(adapter);
        listView.setChoiceMode(isMultiSelect ? AbsListView.CHOICE_MODE_MULTIPLE : AbsListView.CHOICE_MODE_SINGLE);
        int min = Integer.MAX_VALUE;
        for (int s : selectedIndex) {
            if (s >= 0 && s < items.size()) {
                listView.setItemChecked(s, true);
                min = Math.min(min, s);
            }
        }
        if (min != Integer.MAX_VALUE) listView.setSelection(min);

        dialog.setOnDismissListener(d -> { if (dismiss != null) dismiss.run(); });
        listView.setOnItemClickListener((parent, view, which, id) -> {
            if (realShowApply) {
                if (!isMultiSelect) listView.setItemChecked(which, true);
            } else {
                List<Integer> l = new ArrayList<>();
                l.add(which);
                callback.onPick(l);
                safeDismiss(dialog);
            }
        });
        if (realShowApply) {
            applyButton.setOnClickListener(v -> {
                List<Integer> list = new ArrayList<>();
                SparseBooleanArray checked = listView.getCheckedItemPositions();
                for (int i = 0; i < listView.getCount(); i++) if (checked != null && checked.get(i)) list.add(i);
                callback.onPick(list);
                safeDismiss(dialog);
            });
            cancelButton.setOnClickListener(v -> safeDismiss(dialog));
        }
    }

    static void safeDismiss(android.app.Dialog d) {
        try { d.dismiss(); } catch (Throwable ignored) {}
    }
}
