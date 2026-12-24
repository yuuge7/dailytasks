package com.example.dailyfocus;

import android.Manifest;
import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.util.Consumer;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.room.InvalidationTracker;
import com.example.dailyfocus.data.AppDatabase;
import com.example.dailyfocus.data.BackupData;
import com.example.dailyfocus.data.Subtask;
import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskRepository;
import com.example.dailyfocus.receiver.WidgetUpdateReceiver;
import com.example.dailyfocus.utils.TaskHelper;
import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.google.gson.Gson;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;

public class MainActivity extends AppCompatActivity {

    private static final int[] WEEKDAY_CHECKBOX_IDS = {
            R.id.chkDay0, R.id.chkDay1, R.id.chkDay2, R.id.chkDay3,
            R.id.chkDay4, R.id.chkDay5, R.id.chkDay6
    };

    private static final int MAX_REPEAT_DAYS = 3650;
    private static final int MAX_COOLDOWN_HOURS = 24 * 365;

    private AppDatabase db;
    private TaskAdapter adapter;
    private RecyclerView recyclerView;
    private ProgressBar progressBar;
    private TextView textStats;

    // Bifările din notificări și resetările periodice nu trec prin onResume: fără asta
    // lista ar arăta în continuare starea veche.
    private final InvalidationTracker.Observer taskObserver = new InvalidationTracker.Observer("tasks") {
        @Override
        public void onInvalidated(@NonNull Set<String> tables) {
            runOnUiThread(MainActivity.this::loadTasks);
        }
    };

    private final ActivityResultLauncher<String> exportLauncher = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/json"),
            uri -> {
                if (uri != null) {
                    exportData(uri);
                }
            }
    );

    private final ActivityResultLauncher<String[]> importLauncher = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(),
            uri -> {
                if (uri != null) {
                    importFromUri(uri);
                }
            }
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        SystemBars.padContent(this);

        db = AppDatabase.getInstance(this);

        recyclerView = findViewById(R.id.recyclerView);
        progressBar = findViewById(R.id.progressBar);
        textStats = findViewById(R.id.textStats);
        FloatingActionButton fab = findViewById(R.id.fabAdd);

        Button btnOpenReorder = findViewById(R.id.btnOpenReorder);
        if (btnOpenReorder != null) {
            btnOpenReorder.setOnClickListener(v ->
                    startActivity(new Intent(MainActivity.this, ReorderActivity.class)));
        }

        findViewById(R.id.btnExport).setOnClickListener(v -> exportLauncher.launch("daily_focus_backup.json"));
        findViewById(R.id.btnImport).setOnClickListener(v -> showImportSourceDialog());

        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        attachSwipeGestures();
        WidgetUpdateReceiver.scheduleNextAlarm(this);
        requestNotificationPermissionIfNeeded();

        fab.setOnClickListener(v -> showAddTaskDialog());

        LinearLayout layoutHeader = findViewById(R.id.layoutHeader);
        layoutHeader.setOnClickListener(v ->
                startActivity(new Intent(MainActivity.this, StatsActivity.class)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Singura logică de resetare este în TaskHelper — rulată async, apoi reîncărcăm lista
        TaskRepository.executeThen(() -> {
            if (TaskHelper.checkAndResetTasks(this)) TaskHelper.updateWidget(this);
        }, this::loadTasks);
    }

    @Override
    protected void onStart() {
        super.onStart();
        TaskRepository.execute(() -> db.getInvalidationTracker().addObserver(taskObserver));
    }

    @Override
    protected void onStop() {
        super.onStop();
        TaskRepository.execute(() -> db.getInvalidationTracker().removeObserver(taskObserver));
        TaskRepository.execute(() -> TaskRepository.maybeAutoBackup(getApplicationContext()));
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
    }

    // --- EXPORT / IMPORT ---

    private void exportData(android.net.Uri uri) {
        TaskRepository.query(() -> {
            String json = TaskRepository.exportJson(this);
            // "wt" trunchiază: altfel, peste un fișier mai lung rămâne coada celui vechi și
            // backupul devine JSON invalid
            try (OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                if (os == null) throw new IOException("No output stream for " + uri);
                os.write(json.getBytes(StandardCharsets.UTF_8));
            }
            return true;
        }, ok -> Toast.makeText(this, R.string.export_success, Toast.LENGTH_SHORT).show(),
                () -> Toast.makeText(this, R.string.export_error, Toast.LENGTH_LONG).show());
    }

    private void showImportSourceDialog() {
        String[] options = {
                getString(R.string.import_source_file),
                getString(R.string.import_source_auto)
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.import_title)
                .setItems(options, (dialog, which) -> {
                    if (which == 0) {
                        importLauncher.launch(new String[]{
                                "application/json", "application/octet-stream", "text/plain"});
                    } else {
                        showAutoBackupPicker();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showAutoBackupPicker() {
        TaskRepository.query(() -> TaskRepository.listAutoBackups(this), files -> {
            if (isFinishing() || isDestroyed()) return;
            if (files == null || files.length == 0) {
                Toast.makeText(this, R.string.no_auto_backups, Toast.LENGTH_SHORT).show();
                return;
            }
            SimpleDateFormat sdf = new SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault());
            String[] labels = new String[files.length];
            for (int i = 0; i < files.length; i++) {
                labels[i] = sdf.format(new Date(files[i].lastModified()));
            }
            new AlertDialog.Builder(this)
                    .setTitle(R.string.import_source_auto)
                    .setItems(labels, (dialog, which) -> importFromFile(files[which]))
                    .setNegativeButton(R.string.cancel, null)
                    .show();
        });
    }

    private void importFromUri(android.net.Uri uri) {
        readAndImport(() -> getContentResolver().openInputStream(uri));
    }

    private void importFromFile(File file) {
        readAndImport(() -> new FileInputStream(file));
    }

    private void readAndImport(Callable<InputStream> source) {
        TaskRepository.query(() -> {
            try (InputStream is = source.call()) {
                if (is == null) throw new IOException("Backup file is not readable");
                BackupData backup = new Gson().fromJson(
                        new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8)), BackupData.class);
                // Verificăm ÎNAINTE de confirmare: orice JSON se parsează, dar unul fără
                // task-uri ar goli aplicația
                if (!TaskRepository.isValidBackup(backup)) throw new IOException("Not a DailyFocus backup");
                return backup;
            }
        }, this::confirmAndImport, this::showImportError);
    }

    private void showImportError() {
        Toast.makeText(this, R.string.import_error, Toast.LENGTH_LONG).show();
    }

    private void confirmAndImport(BackupData backup) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.import_title)
                .setMessage(R.string.import_message)
                .setPositiveButton(R.string.import_confirm, (dialog, which) ->
                        TaskRepository.query(() -> {
                            TaskHelper.restoreBackup(this, backup);
                            return true;
                        }, ok -> {
                            loadTasks();
                            TaskHelper.updateWidget(this);
                            Toast.makeText(this, R.string.import_success, Toast.LENGTH_SHORT).show();
                        }, this::showImportError))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // --- LISTA DE TASK-URI ---

    private void loadTasks() {
        if (isDestroyed()) return;
        TaskRepository.query(() -> db.taskDao().getAllTasks(), tasks -> {
            if (adapter == null) {
                adapter = new TaskAdapter(tasks, new TaskAdapter.OnItemClickListener() {
                    @Override
                    public void onCheckClick(Task task) {
                        handleCheckClick(task);
                    }

                    @Override
                    public void onDeleteClick(Task task) {
                        confirmDelete(task);
                    }

                    @Override
                    public void onInfoClick(Task task) {
                        List<String> options = new ArrayList<>();
                        options.add(getString(R.string.edit_task));
                        // Istoricul există doar pentru task-uri repetitive
                        if (task.isDaily || task.isCooldown24h) options.add(getString(R.string.view_history));
                        // Îngheţul are sens doar pentru serii care se pot rupe
                        if (task.isDaily) {
                            options.add(getString(task.isFrozen
                                    ? R.string.unfreeze_streak : R.string.freeze_streak));
                        }
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle(task.title)
                                .setItems(options.toArray(new String[0]), (dialog, which) -> {
                                    String option = options.get(which);
                                    if (option.equals(getString(R.string.edit_task))) {
                                        showEditTaskDialog(task);
                                    } else if (option.equals(getString(R.string.view_history))) {
                                        Intent intent = new Intent(MainActivity.this, TaskDetailsActivity.class);
                                        intent.putExtra("TASK_ID", task.id);
                                        startActivity(intent);
                                    } else {
                                        toggleFreeze(task);
                                    }
                                }).show();
                    }

                    @Override
                    public void onTaskClick(Task task) {
                        if (task.subtasks != null && !task.subtasks.isEmpty()) {
                            showSubtasksCheckDialog(task);
                        } else {
                            showEditTaskDialog(task);
                        }
                    }
                });
                recyclerView.setAdapter(adapter);
            } else {
                adapter.updateList(tasks);
            }

            int total = tasks.size();
            int completed = 0;
            for (Task t : tasks) {
                if (t.isCompleted) completed++;
            }
            progressBar.setProgress(total > 0 ? (completed * 100) / total : 0);
            textStats.setText(getString(R.string.progress_stats, completed, total));
        });
    }

    private void handleCheckClick(Task task) {
        if (!task.isCompleted && task.subtasks != null && !task.subtasks.isEmpty()) {
            boolean allSubDone = true;
            for (Subtask s : task.subtasks) {
                if (!s.isCompleted) allSubDone = false;
            }
            if (!allSubDone) {
                new AlertDialog.Builder(this)
                        .setTitle(R.string.check_all_title)
                        .setMessage(R.string.check_all_message)
                        .setPositiveButton(R.string.check_all_confirm, (dialog, which) -> toggleAndReload(task))
                        .setNegativeButton(R.string.no, (dialog, which) -> loadTasks())
                        // Fără asta, după swipe + Înapoi rândul rămâne tras în afara ecranului
                        .setOnCancelListener(dialog -> loadTasks())
                        .show();
                return;
            }
        }
        toggleAndReload(task);
    }

    private void toggleAndReload(Task task) {
        TaskRepository.executeThen(() -> TaskHelper.toggleTask(this, task), () -> {
            loadTasks();
            TaskHelper.updateWidget(this);
        });
    }

    /** Îngheață seria din meniul rapid (dezghețarea nu are nevoie de confirmare). */
    private void toggleFreeze(Task task) {
        if (task.isFrozen) {
            applyFreeze(task, false);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.freeze_title)
                .setMessage(getString(R.string.freeze_message, task.title))
                .setPositiveButton(R.string.freeze_confirm, (dialog, which) -> applyFreeze(task, true))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void applyFreeze(Task task, boolean frozen) {
        TaskRepository.executeThen(() -> TaskHelper.setFrozen(this, task, frozen), () -> {
            Toast.makeText(this, frozen ? R.string.freeze_success : R.string.unfreeze_success,
                    Toast.LENGTH_SHORT).show();
            loadTasks();
            TaskHelper.updateWidget(this);
        });
    }

    private void confirmDelete(Task task) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.delete_title)
                .setMessage(getString(R.string.delete_message, task.title))
                .setPositiveButton(R.string.delete_confirm, (dialog, which) ->
                        TaskRepository.executeThen(() -> TaskHelper.deleteTask(this, task), () -> {
                            loadTasks();
                            TaskHelper.updateWidget(this);
                        }))
                .setNegativeButton(R.string.no, (dialog, which) -> loadTasks())
                .setOnCancelListener(dialog -> loadTasks())
                .show();
    }

    private void attachSwipeGestures() {
        // Swipe dreapta = bifează/debifează; swipe stânga = șterge (cu confirmare)
        ItemTouchHelper.SimpleCallback callback = new ItemTouchHelper.SimpleCallback(
                0, ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT) {
            @Override
            public boolean onMove(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh,
                                  @NonNull RecyclerView.ViewHolder target) {
                return false;
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
                int position = viewHolder.getAdapterPosition();
                if (adapter == null || position == RecyclerView.NO_POSITION) return;
                Task task = adapter.getTasks().get(position);
                if (direction == ItemTouchHelper.RIGHT) {
                    handleCheckClick(task);
                } else {
                    confirmDelete(task);
                }
            }

            @Override
            public void onChildDraw(@NonNull Canvas c, @NonNull RecyclerView rv,
                                    @NonNull RecyclerView.ViewHolder vh, float dX, float dY,
                                    int actionState, boolean isCurrentlyActive) {
                // Atenuăm cardul pe măsură ce e tras, ca feedback vizual
                vh.itemView.setAlpha(1f - Math.min(0.6f, Math.abs(dX) / vh.itemView.getWidth()));
                super.onChildDraw(c, rv, vh, dX, dY, actionState, isCurrentlyActive);
            }

            @Override
            public void clearView(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh) {
                vh.itemView.setAlpha(1f);
                super.clearView(rv, vh);
            }
        };
        new ItemTouchHelper(callback).attachToRecyclerView(recyclerView);
    }

    // --- DIALOGURI SUBTASK ---

    private void renderSubtasksInDialog(Context context, LinearLayout container, List<Subtask> list) {
        container.removeAllViews();
        for (int i = 0; i < list.size(); i++) {
            Subtask subtask = list.get(i);
            int index = i;

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, 8, 0, 8);

            TextView txt = new TextView(context);
            txt.setText(getString(R.string.subtask_bullet, subtask.title));
            txt.setTextSize(16);
            txt.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

            TextView btnDelete = new TextView(context);
            btnDelete.setText("❌");
            btnDelete.setContentDescription(getString(R.string.delete_subtask, subtask.title));
            btnDelete.setPadding(16, 0, 16, 0);
            btnDelete.setOnClickListener(v -> {
                list.remove(index);
                renderSubtasksInDialog(context, container, list);
            });

            row.addView(txt);
            row.addView(btnDelete);
            container.addView(row);
        }
    }

    private void showSubtasksCheckDialog(Task task) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle(task.title);

        LinearLayout container = new SubtaskChecklist(this, task, saved -> { }).view;
        container.setPadding(48, 24, 48, 24);

        ScrollView scrollView = new ScrollView(this);
        scrollView.addView(container);
        builder.setView(scrollView);
        builder.setPositiveButton(R.string.done, null);
        // Și la Înapoi / atingere în afară, nu doar la "Gata"
        builder.setOnDismissListener(dialog -> {
            loadTasks();
            TaskHelper.updateWidget(this);
        });
        builder.show();
    }

    // --- ADĂUGARE / EDITARE ---

    /** Număr pozitiv dintr-un câmp numeric; gol = valoarea implicită, prea mare = maximul. */
    private static int readPositive(EditText field, int defaultValue, int max) {
        String text = field.getText().toString().trim();
        if (text.isEmpty()) return defaultValue;
        try {
            return (int) Math.max(1, Math.min(max, Long.parseLong(text)));
        } catch (NumberFormatException e) {
            return max;
        }
    }

    /**
     * Afișează dialogul fără să-l închidă când titlul lipsește: butonul standard ar fi
     * aruncat în tăcere tot ce s-a completat.
     */
    private void showTaskDialog(AlertDialog.Builder builder, int positiveText, EditText inputTitle,
                                Consumer<String> onSave) {
        AlertDialog dialog = builder.setPositiveButton(positiveText, null)
                .setNegativeButton(R.string.cancel, null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String title = inputTitle.getText().toString().trim();
            if (title.isEmpty()) {
                inputTitle.setError(getString(R.string.task_name_required));
                inputTitle.requestFocus();
                return;
            }
            onSave.accept(title);
            dialog.dismiss();
        });
    }

    private int readWeekdayMask(View view) {
        int mask = 0;
        for (int i = 0; i < 7; i++) {
            CheckBox cb = view.findViewById(WEEKDAY_CHECKBOX_IDS[i]);
            if (cb != null && cb.isChecked()) mask |= (1 << i);
        }
        return mask;
    }

    private void writeWeekdayMask(View view, int mask) {
        for (int i = 0; i < 7; i++) {
            CheckBox cb = view.findViewById(WEEKDAY_CHECKBOX_IDS[i]);
            if (cb != null) cb.setChecked((mask & (1 << i)) != 0);
        }
    }

    private void showAddTaskDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        View view = getLayoutInflater().inflate(R.layout.dialog_add_task, null);

        EditText inputTitle = view.findViewById(R.id.editTitle);
        RadioGroup radioGroup = view.findViewById(R.id.radioGroupType);
        RadioButton radioDaily = view.findViewById(R.id.radioDaily);
        RadioButton radioCooldown = view.findViewById(R.id.radioCooldown);
        LinearLayout layoutResetTime = view.findViewById(R.id.layoutResetTime);
        Button btnPickResetTime = view.findViewById(R.id.btnPickResetTime);
        LinearLayout layoutCooldownTime = view.findViewById(R.id.layoutCooldownTime);
        EditText editCooldownHours = view.findViewById(R.id.editCooldownHours);
        Switch switchReminder = view.findViewById(R.id.switchReminder);
        LinearLayout layoutReminderTime = view.findViewById(R.id.layoutReminderTime);
        Button btnPickReminderTime = view.findViewById(R.id.btnPickReminderTime);
        TextView txtReminderInfo = view.findViewById(R.id.txtReminderInfo);
        EditText editRepeatDays = view.findViewById(R.id.editRepeatDays);
        LinearLayout layoutWeekdays = view.findViewById(R.id.layoutWeekdays);

        List<Subtask> tempSubtasks = new ArrayList<>();
        LinearLayout layoutSubtasksContainer = view.findViewById(R.id.layoutSubtasksContainer);
        EditText editSubtaskName = view.findViewById(R.id.editSubtaskName);
        Button btnAddSubtask = view.findViewById(R.id.btnAddSubtask);

        btnAddSubtask.setOnClickListener(v -> {
            String subName = editSubtaskName.getText().toString().trim();
            if (!subName.isEmpty()) {
                tempSubtasks.add(new Subtask(subName));
                renderSubtasksInDialog(this, layoutSubtasksContainer, tempSubtasks);
                editSubtaskName.setText("");
            }
        });

        final int[] resetHour = {0};
        final int[] resetMinute = {0};
        final int[] reminderHour = {20};
        final int[] reminderMinute = {0};

        radioGroup.setOnCheckedChangeListener((group, checkedId) -> {
            boolean daily = checkedId == R.id.radioDaily;
            layoutResetTime.setVisibility(daily ? View.VISIBLE : View.GONE);
            layoutWeekdays.setVisibility(daily ? View.VISIBLE : View.GONE);
            layoutCooldownTime.setVisibility(checkedId == R.id.radioCooldown ? View.VISIBLE : View.GONE);
            if (switchReminder.isChecked()) {
                if (checkedId == R.id.radioCooldown) {
                    layoutReminderTime.setVisibility(View.GONE);
                    txtReminderInfo.setVisibility(View.VISIBLE);
                } else {
                    layoutReminderTime.setVisibility(View.VISIBLE);
                    txtReminderInfo.setVisibility(View.GONE);
                }
            }
        });

        switchReminder.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked) {
                if (radioCooldown.isChecked()) {
                    layoutReminderTime.setVisibility(View.GONE);
                    txtReminderInfo.setVisibility(View.VISIBLE);
                } else {
                    layoutReminderTime.setVisibility(View.VISIBLE);
                    txtReminderInfo.setVisibility(View.GONE);
                }
            } else {
                layoutReminderTime.setVisibility(View.GONE);
                txtReminderInfo.setVisibility(View.GONE);
            }
        });

        btnPickResetTime.setOnClickListener(v -> new TimePickerDialog(this, (tv, h, m) -> {
            resetHour[0] = h;
            resetMinute[0] = m;
            btnPickResetTime.setText(String.format(Locale.US, "%02d:%02d", h, m));
        }, resetHour[0], resetMinute[0], true).show());

        btnPickReminderTime.setOnClickListener(v -> new TimePickerDialog(this, (tv, h, m) -> {
            reminderHour[0] = h;
            reminderMinute[0] = m;
            btnPickReminderTime.setText(String.format(Locale.US, "%02d:%02d", h, m));
        }, reminderHour[0], reminderMinute[0], true).show());

        builder.setView(view);
        showTaskDialog(builder, R.string.add, inputTitle, title -> {
            boolean isDaily = radioDaily.isChecked();
            boolean isCooldown = radioCooldown.isChecked();

            Task newTask = new Task(title, isDaily, isDaily ? resetHour[0] : 0, isDaily ? resetMinute[0] : 0, isCooldown);
            if (isDaily) {
                newTask.daysOfWeekMask = readWeekdayMask(view);
                newTask.repeatDays = readPositive(editRepeatDays, 1, MAX_REPEAT_DAYS);
                // Zilele specifice au prioritate față de "la N zile"
                if (newTask.daysOfWeekMask != 0) newTask.repeatDays = 1;
            }
            newTask.subtasks = tempSubtasks;

            if (isCooldown) {
                newTask.cooldownHours = readPositive(editCooldownHours, 24, MAX_COOLDOWN_HOURS);
            }

            if (switchReminder.isChecked()) {
                newTask.hasReminder = true;
                if (!isCooldown) {
                    newTask.reminderHour = reminderHour[0];
                    newTask.reminderMinute = reminderMinute[0];
                }
            }

            TaskRepository.executeThen(() -> TaskHelper.createTask(this, newTask), () -> {
                loadTasks();
                TaskHelper.updateWidget(this);
            });
        });
    }

    private void showEditTaskDialog(Task task) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle(R.string.edit_task);
        View view = getLayoutInflater().inflate(R.layout.dialog_add_task, null);

        EditText inputTitle = view.findViewById(R.id.editTitle);
        RadioGroup radioGroup = view.findViewById(R.id.radioGroupType);
        RadioButton radioDaily = view.findViewById(R.id.radioDaily);
        RadioButton radioCooldown = view.findViewById(R.id.radioCooldown);
        RadioButton radioOneTime = view.findViewById(R.id.radioOneTime);
        LinearLayout layoutResetTime = view.findViewById(R.id.layoutResetTime);
        Button btnPickResetTime = view.findViewById(R.id.btnPickResetTime);
        LinearLayout layoutCooldownTime = view.findViewById(R.id.layoutCooldownTime);
        EditText editCooldownHours = view.findViewById(R.id.editCooldownHours);
        Switch switchReminder = view.findViewById(R.id.switchReminder);
        LinearLayout layoutReminderTime = view.findViewById(R.id.layoutReminderTime);
        Button btnPickReminderTime = view.findViewById(R.id.btnPickReminderTime);
        TextView txtReminderInfo = view.findViewById(R.id.txtReminderInfo);
        EditText editRepeatDays = view.findViewById(R.id.editRepeatDays);
        LinearLayout layoutWeekdays = view.findViewById(R.id.layoutWeekdays);

        List<Subtask> tempSubtasks = new ArrayList<>();
        if (task.subtasks != null) {
            for (Subtask s : task.subtasks) {
                Subtask clone = new Subtask(s.title);
                clone.isCompleted = s.isCompleted;
                tempSubtasks.add(clone);
            }
        }

        LinearLayout layoutSubtasksContainer = view.findViewById(R.id.layoutSubtasksContainer);
        EditText editSubtaskName = view.findViewById(R.id.editSubtaskName);
        Button btnAddSubtask = view.findViewById(R.id.btnAddSubtask);
        renderSubtasksInDialog(this, layoutSubtasksContainer, tempSubtasks);

        btnAddSubtask.setOnClickListener(v -> {
            String subName = editSubtaskName.getText().toString().trim();
            if (!subName.isEmpty()) {
                tempSubtasks.add(new Subtask(subName));
                renderSubtasksInDialog(this, layoutSubtasksContainer, tempSubtasks);
                editSubtaskName.setText("");
            }
        });

        inputTitle.setText(task.title);

        if (task.isDaily) {
            radioDaily.setChecked(true);
            layoutResetTime.setVisibility(View.VISIBLE);
            layoutWeekdays.setVisibility(View.VISIBLE);
            btnPickResetTime.setText(String.format(Locale.US, "%02d:%02d", task.resetHour, task.resetMinute));
            editRepeatDays.setText(String.valueOf(task.repeatDays));
            writeWeekdayMask(view, task.daysOfWeekMask);
        } else if (task.isCooldown24h) {
            radioCooldown.setChecked(true);
            layoutCooldownTime.setVisibility(View.VISIBLE);
            editCooldownHours.setText(String.valueOf(task.cooldownHours));
        } else {
            radioOneTime.setChecked(true);
        }

        switchReminder.setChecked(task.hasReminder);
        if (task.hasReminder) {
            if (task.isCooldown24h) {
                txtReminderInfo.setVisibility(View.VISIBLE);
            } else {
                layoutReminderTime.setVisibility(View.VISIBLE);
                btnPickReminderTime.setText(String.format(Locale.US, "%02d:%02d", task.reminderHour, task.reminderMinute));
            }
        }

        final int[] newResetHour = {task.resetHour};
        final int[] newResetMinute = {task.resetMinute};
        final int[] newReminderHour = {task.reminderHour};
        final int[] newReminderMinute = {task.reminderMinute};

        radioGroup.setOnCheckedChangeListener((g, checkedId) -> {
            boolean daily = checkedId == R.id.radioDaily;
            layoutResetTime.setVisibility(daily ? View.VISIBLE : View.GONE);
            layoutWeekdays.setVisibility(daily ? View.VISIBLE : View.GONE);
            layoutCooldownTime.setVisibility(checkedId == R.id.radioCooldown ? View.VISIBLE : View.GONE);
            if (switchReminder.isChecked()) {
                layoutReminderTime.setVisibility(checkedId == R.id.radioCooldown ? View.GONE : View.VISIBLE);
                txtReminderInfo.setVisibility(checkedId == R.id.radioCooldown ? View.VISIBLE : View.GONE);
            }
        });

        switchReminder.setOnCheckedChangeListener((bv, isChecked) -> {
            layoutReminderTime.setVisibility(isChecked && !radioCooldown.isChecked() ? View.VISIBLE : View.GONE);
            txtReminderInfo.setVisibility(isChecked && radioCooldown.isChecked() ? View.VISIBLE : View.GONE);
        });

        btnPickResetTime.setOnClickListener(v -> new TimePickerDialog(this, (tv, h, m) -> {
            newResetHour[0] = h;
            newResetMinute[0] = m;
            btnPickResetTime.setText(String.format(Locale.US, "%02d:%02d", h, m));
        }, newResetHour[0], newResetMinute[0], true).show());

        btnPickReminderTime.setOnClickListener(v -> new TimePickerDialog(this, (tv, h, m) -> {
            newReminderHour[0] = h;
            newReminderMinute[0] = m;
            btnPickReminderTime.setText(String.format(Locale.US, "%02d:%02d", h, m));
        }, newReminderHour[0], newReminderMinute[0], true).show());

        builder.setView(view);
        showTaskDialog(builder, R.string.save, inputTitle, title -> {
            // Obiect separat: starea reală (bifă, serie) o ia TaskHelper din DB la salvare
            Task edited = new Task(title, radioDaily.isChecked(),
                    task.resetHour, task.resetMinute, radioCooldown.isChecked());
            edited.id = task.id;
            edited.subtasks = tempSubtasks;
            edited.repeatDays = task.repeatDays;
            edited.daysOfWeekMask = task.daysOfWeekMask;
            edited.cooldownHours = task.cooldownHours;

            if (edited.isDaily) {
                edited.daysOfWeekMask = readWeekdayMask(view);
                // Zilele specifice au prioritate față de "la N zile"
                edited.repeatDays = edited.daysOfWeekMask != 0
                        ? 1 : readPositive(editRepeatDays, 1, MAX_REPEAT_DAYS);
                edited.resetHour = newResetHour[0];
                edited.resetMinute = newResetMinute[0];
            }
            if (edited.isCooldown24h) {
                edited.cooldownHours = readPositive(editCooldownHours, 24, MAX_COOLDOWN_HOURS);
            }

            edited.hasReminder = switchReminder.isChecked();
            edited.reminderHour = newReminderHour[0];
            edited.reminderMinute = newReminderMinute[0];

            TaskRepository.executeThen(() -> TaskHelper.editTask(this, edited), () -> {
                loadTasks();
                TaskHelper.updateWidget(this);
            });
        });
    }
}
