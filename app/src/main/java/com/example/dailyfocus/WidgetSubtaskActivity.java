package com.example.dailyfocus;

import android.app.AlertDialog;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import androidx.appcompat.app.AppCompatActivity;
import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskRepository;
import com.example.dailyfocus.utils.TaskHelper;

public class WidgetSubtaskActivity extends AppCompatActivity {

    private Task task;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        int taskId = getIntent().getIntExtra("TASK_ID", -1);
        if (taskId == -1) {
            finish();
            return;
        }

        TaskRepository.query(() -> TaskHelper.loadCurrent(this, taskId), loaded -> {
            if (isFinishing() || isDestroyed()) return;
            task = loaded;
            if (task == null || task.isCompleted || task.subtasks == null || task.subtasks.isEmpty()) {
                finish();
                return;
            }
            buildDialog();
        });
    }

    private void buildDialog() {
        LinearLayout rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setPadding(50, 40, 50, 40);

        ScrollView scrollView = new ScrollView(this);
        scrollView.addView(new SubtaskChecklist(this, task, saved -> {
            if (saved != null && !saved.isCompleted) return;
            TaskHelper.updateWidget(this);
            finish();
        }).view);
        rootLayout.addView(scrollView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        Button btnCheckAll = new Button(this);
        btnCheckAll.setText(R.string.widget_check_all);
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnParams.setMargins(0, 24, 0, 0);
        btnCheckAll.setLayoutParams(btnParams);

        btnCheckAll.setOnClickListener(v ->
                new AlertDialog.Builder(this)
                        .setTitle(R.string.check_all_title)
                        .setMessage(getString(R.string.widget_check_all_message, task.title))
                        .setPositiveButton(R.string.check_all_confirm, (dialog, which) ->
                                TaskRepository.executeThen(() -> {
                                    TaskHelper.completeTask(this, task);
                                }, () -> {
                                    TaskHelper.updateWidget(this);
                                    finish();
                                }))
                        .setNegativeButton(R.string.no, null)
                        .show());

        rootLayout.addView(btnCheckAll);

        new AlertDialog.Builder(this)
                .setTitle(task.title)
                .setView(rootLayout)
                .setPositiveButton(R.string.close, (dialog, which) -> {
                    TaskHelper.updateWidget(this);
                    finish();
                })
                .setOnCancelListener(dialog -> {
                    TaskHelper.updateWidget(this);
                    finish();
                })
                .show();
    }
}
