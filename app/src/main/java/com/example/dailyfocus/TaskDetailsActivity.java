package com.example.dailyfocus;

import android.app.AlertDialog;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.arch.core.util.Function;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.example.dailyfocus.data.AppDatabase;
import com.example.dailyfocus.data.StreakFreeze;
import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskHistory;
import com.example.dailyfocus.data.TaskRepository;
import com.example.dailyfocus.utils.Periods;
import com.example.dailyfocus.utils.TaskHelper;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;

public class TaskDetailsActivity extends AppCompatActivity {
    private Task task;
    private AppDatabase db;
    private HistoryAdapter adapter;
    private final List<HistoryItem> historyList = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_task_details);
        SystemBars.padContent(this);

        int taskId = getIntent().getIntExtra("TASK_ID", -1);
        if (taskId == -1) {
            finish();
            return;
        }

        db = AppDatabase.getInstance(this);

        RecyclerView recyclerView = findViewById(R.id.historyRecyclerView);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        adapter = new HistoryAdapter(historyList);
        recyclerView.setAdapter(adapter);

        findViewById(R.id.btnClose).setOnClickListener(v -> finish());
        findViewById(R.id.btnRestore).setOnClickListener(v -> restoreStreak());
        findViewById(R.id.btnFreeze).setOnClickListener(v -> toggleFreeze());
        findViewById(R.id.btnResetStreak).setOnClickListener(v -> confirmResetStreak());

        TaskRepository.query(() -> TaskHelper.loadCurrent(this, taskId), this::showTask);
    }

    /** Afișează starea proaspătă a task-ului; null = a fost șters între timp. */
    private void showTask(Task loaded) {
        if (loaded == null) {
            finish();
            return;
        }
        task = loaded;
        TextView title = findViewById(R.id.detailTitle);
        title.setText(task.title);
        updateStreakLabel();
        loadHistory();
    }

    /** Rulează o acțiune pe serie, apoi afișează rezultatul și un mesaj. */
    private void applyAction(Callable<Task> action, Function<Task, String> message) {
        TaskRepository.query(action, updated -> {
            showTask(updated);
            if (updated != null) Toast.makeText(this, message.apply(updated), Toast.LENGTH_SHORT).show();
            TaskHelper.updateWidget(this);
        });
    }

    private void updateStreakLabel() {
        TextView streaks = findViewById(R.id.detailStreaks);
        streaks.setText(getString(task.isFrozen ? R.string.detail_streaks_frozen : R.string.detail_streaks,
                task.currentStreak, task.bestStreak));

        Button btnFreeze = findViewById(R.id.btnFreeze);
        btnFreeze.setText(task.isFrozen ? R.string.unfreeze_streak : R.string.freeze_streak);
        // Îngheţul are sens doar pentru serii care se pot rupe (task-uri zilnice)
        btnFreeze.setVisibility(task.isDaily ? View.VISIBLE : View.GONE);
        findViewById(R.id.btnResetStreak).setVisibility(
                (task.isDaily || task.isCooldown24h) ? View.VISIBLE : View.GONE);
    }

    private void loadHistory() {
        final Task task = this.task;
        TaskRepository.query(() -> {
            List<TaskHistory> history = db.taskDao().getHistoryForTask(task.id);
            List<StreakFreeze> freezes = db.taskDao().getFreezesForTask(task.id);
            // Ziua restaurabilă se calculează aici, pe thread-ul de background, ca să
            // avem deja răspunsul când decidem dacă butonul are ce să repare.
            long restorable = TaskHelper.restorableDayKey(
                    task, history, freezes, System.currentTimeMillis());
            return new HistorySnapshot(history, freezes, restorable);
        }, snapshot -> {
            historyList.clear();

            Set<Long> doneDays = new HashSet<>();
            for (TaskHistory h : snapshot.history) doneDays.add(h.dateTimestamp);

            Set<Long> frozenDays = new HashSet<>();
            for (StreakFreeze f : snapshot.freezes) frozenDays.add(f.dayKey);

            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, 0);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);

            SimpleDateFormat sdf = new SimpleDateFormat("EEEE, dd MMM", Locale.getDefault());
            for (int i = 0; i < 7; i++) {
                // Prin dayKey, ca în istoric: după o zi cu ora schimbată la miezul nopții,
                // calendarul poate rămâne la 01:00
                long currentDayMillis = Periods.dayKey(cal.getTimeInMillis());
                historyList.add(new HistoryItem(sdf.format(cal.getTime()),
                        doneDays.contains(currentDayMillis),
                        frozenDays.contains(currentDayMillis),
                        Periods.isScheduledOn(task, currentDayMillis)));
                cal.add(Calendar.DAY_OF_YEAR, -1);
            }
            adapter.notifyDataSetChanged();

            // Butonul apare doar când chiar există o zi de reparat: o zi îngheţată nu
            // a rupt nimic, deci nu mai oferim o restaurare care s-ar irosi pe ea.
            boolean isStreakTask = task.isDaily || task.isCooldown24h;
            findViewById(R.id.btnRestore).setVisibility(
                    (isStreakTask && snapshot.restorableDay != 0) ? View.VISIBLE : View.GONE);
        });
    }

    /** Ce are nevoie ecranul de istoric, citit dintr-o singură trecere prin DB. */
    private static class HistorySnapshot {
        final List<TaskHistory> history;
        final List<StreakFreeze> freezes;
        final long restorableDay;

        HistorySnapshot(List<TaskHistory> history, List<StreakFreeze> freezes, long restorableDay) {
            this.history = history;
            this.freezes = freezes;
            this.restorableDay = restorableDay;
        }
    }

    private void restoreStreak() {
        if (task == null) return;
        applyAction(() -> TaskHelper.restoreStreak(this, task),
                updated -> getString(R.string.restore_success, updated.currentStreak));
    }

    /** Îngheață seria (sau o dezgheață dacă era deja înghețată). */
    private void toggleFreeze() {
        if (task == null) return;
        if (task.isFrozen) {
            applyFreeze(false);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.freeze_title)
                .setMessage(getString(R.string.freeze_message, task.title))
                .setPositiveButton(R.string.freeze_confirm, (d, w) -> applyFreeze(true))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void applyFreeze(boolean frozen) {
        applyAction(() -> TaskHelper.setFrozen(this, task, frozen),
                updated -> getString(frozen ? R.string.freeze_success : R.string.unfreeze_success));
    }

    /** Resetare serie: neutru = resetează și recordul all-time. */
    private void confirmResetStreak() {
        if (task == null) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.reset_title)
                .setMessage(getString(R.string.reset_message, task.title))
                .setPositiveButton(R.string.reset_confirm, (d, w) -> applyResetStreak(false))
                .setNeutralButton(R.string.reset_with_best, (d, w) -> applyResetStreak(true))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void applyResetStreak(boolean alsoResetBest) {
        applyAction(() -> TaskHelper.resetStreak(this, task, alsoResetBest),
                updated -> getString(R.string.reset_success, updated.currentStreak));
    }

    static class HistoryItem {
        String dateStr;
        boolean isCompleted;
        // Zi sărită cu seria înghețată: nu e o completare, dar nici o zi pierdută.
        boolean isFrozen;
        // Zi în care task-ul nu era programat: nu e nici completată, nici ratată.
        boolean isScheduled;

        HistoryItem(String d, boolean c, boolean f, boolean s) {
            dateStr = d;
            isCompleted = c;
            isFrozen = f;
            isScheduled = s;
        }
    }

    static class HistoryAdapter extends RecyclerView.Adapter<HistoryAdapter.ViewHolder> {
        List<HistoryItem> list;

        HistoryAdapter(List<HistoryItem> list) {
            this.list = list;
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new ViewHolder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_history, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            HistoryItem item = list.get(position);
            holder.date.setText(item.dateStr);
            if (item.isCompleted) {
                holder.status.setText(R.string.history_done);
                holder.status.setTextColor(0xFF4CAF50);
            } else if (item.isFrozen) {
                // Ziua a fost acoperită de îngheţ — lanțul a trecut peste ea intact
                holder.status.setText(R.string.history_frozen);
                holder.status.setTextColor(0xFF29B6F6);
            } else if (!item.isScheduled) {
                holder.status.setText(R.string.history_rest);
                holder.status.setTextColor(0xFF9E9E9E);
            } else {
                holder.status.setText(R.string.history_missed);
                holder.status.setTextColor(0xFFF44336);
            }
        }

        @Override
        public int getItemCount() {
            return list.size();
        }

        static class ViewHolder extends RecyclerView.ViewHolder {
            TextView date, status;

            ViewHolder(View v) {
                super(v);
                date = v.findViewById(R.id.textDate);
                status = v.findViewById(R.id.textStatus);
            }
        }
    }
}
