package com.example.dailyfocus;

import android.app.Activity;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import com.example.dailyfocus.data.Subtask;
import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskRepository;
import com.example.dailyfocus.utils.TaskHelper;
import java.util.ArrayList;
import java.util.List;

/**
 * Lista de subtask-uri bifabile din aplicație și din widget. Fiecare bifă se salvează pe loc,
 * apoi lista se aliniază la ce s-a salvat: dacă a rămas deschisă peste ora de reset, pașii
 * bifați ieri nu mai sunt făcuți, iar ecranul nu are voie să arate altceva.
 */
final class SubtaskChecklist {

    interface OnSaved {
        /** @param task rândul salvat, sau null dacă task-ul a fost șters între timp. */
        void onSaved(Task task);
    }

    final LinearLayout view;
    private final List<CheckBox> boxes = new ArrayList<>();
    private int pendingSaves = 0;

    SubtaskChecklist(Activity activity, Task task, OnSaved onSaved) {
        view = new LinearLayout(activity);
        view.setOrientation(LinearLayout.VERTICAL);

        for (int i = 0; i < task.subtasks.size(); i++) {
            Subtask sub = task.subtasks.get(i);
            int index = i;
            CheckBox cb = new CheckBox(activity);
            cb.setText(sub.title);
            cb.setChecked(sub.isCompleted);
            cb.setTextSize(16);
            cb.setPadding(0, 16, 0, 16);

            // Click, nu OnCheckedChange: alinierea de mai jos nu trebuie să salveze din nou
            cb.setOnClickListener(v -> {
                boolean checked = cb.isChecked();
                pendingSaves++;
                TaskRepository.query(
                        () -> TaskHelper.setSubtaskCompleted(activity, task.id, index, checked),
                        saved -> {
                            pendingSaves--;
                            show(saved);
                            onSaved.onSaved(saved);
                        },
                        () -> {
                            pendingSaves--;
                            cb.setChecked(!checked);
                        });
            });
            boxes.add(cb);
            view.addView(cb);
        }
    }

    private void show(Task saved) {
        // Cu alte bife încă în curs de salvare, rândul acesta e deja depășit
        if (saved == null || pendingSaves > 0 || saved.subtasks.size() != boxes.size()) return;
        for (int i = 0; i < boxes.size(); i++) {
            boxes.get(i).setChecked(saved.subtasks.get(i).isCompleted);
        }
    }
}
