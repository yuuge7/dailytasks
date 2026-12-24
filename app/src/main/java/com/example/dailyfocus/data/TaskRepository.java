package com.example.dailyfocus.data;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import com.example.dailyfocus.utils.DayKeyZone;
import com.google.gson.Gson;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Punct unic de acces asincron la baza de date + backup automat.
 * Toate operațiile DB rulează pe un singur thread de background;
 * rezultatele sunt livrate pe main thread.
 */
public class TaskRepository {

    public interface Callback<T> {
        void onResult(T result);
    }

    private static final String TAG = "TaskRepository";

    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final Handler main = new Handler(Looper.getMainLooper());

    // Păstrăm ultimele 7 backupuri automate, cel mult unul la 20 de ore
    private static final int AUTO_BACKUP_KEEP = 7;
    private static final long AUTO_BACKUP_MIN_INTERVAL_MS = 20 * 60 * 60 * 1000L;

    private TaskRepository() {}

    /** Rulează pe background, fără rezultat. O eroare e logată, nu oprește procesul. */
    public static void execute(Runnable work) {
        io.execute(() -> {
            try {
                work.run();
            } catch (Exception e) {
                Log.e(TAG, "Background work failed", e);
            }
        });
    }

    /** Rulează pe background, apoi livrează rezultatul pe main thread. */
    public static <T> void query(Callable<T> work, Callback<T> callback) {
        query(work, callback, null);
    }

    /** Ca mai sus, dar anunță și eșecul pe main thread, ca utilizatorul să afle de el. */
    public static <T> void query(Callable<T> work, Callback<T> callback, Runnable onError) {
        io.execute(() -> {
            T result;
            try {
                result = work.call();
            } catch (Exception e) {
                Log.e(TAG, "Background query failed", e);
                if (onError != null) main.post(onError);
                return;
            }
            main.post(() -> callback.onResult(result));
        });
    }

    /** Rulează pe background, apoi notifică main thread-ul (fără rezultat). */
    public static void executeThen(Runnable work, Runnable onMain) {
        io.execute(() -> {
            try {
                work.run();
            } catch (Exception e) {
                Log.e(TAG, "Background work failed", e);
            }
            main.post(onMain);
        });
    }

    // --- BACKUP AUTOMAT ---

    public static File backupDir(Context context) {
        File base = context.getExternalFilesDir(null);
        if (base == null) base = context.getFilesDir();
        File dir = new File(base, "backups");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /**
     * Backupurile automate existente, cel mai recent primul. Cele datate în viitor (ceasul a
     * fost dat înainte, apoi corectat) stau la coadă: altfel ar trece mereu drept cele mai
     * noi, ar anula limita de unul pe zi și ar împinge afară backupurile bune.
     */
    public static File[] listAutoBackups(Context context) {
        File[] files = backupDir(context).listFiles((d, name) -> name.endsWith(".json"));
        if (files == null) return new File[0];
        long now = System.currentTimeMillis();
        Arrays.sort(files, Comparator.comparing((File f) -> f.lastModified() > now)
                .thenComparing(Comparator.comparingLong(File::lastModified).reversed()));
        return files;
    }

    /** Serializează toate datele în JSON (de apelat pe background). */
    public static String exportJson(Context context) {
        AppDatabase db = AppDatabase.getInstance(context);
        // Cheile de zi și fusul exportat trebuie să se potrivească
        DayKeyZone.sync(context);
        BackupData backup = new BackupData(db.taskDao().getAllTasks(),
                db.taskDao().getAllHistory(), db.taskDao().getAllFreezes());
        backup.timeZone = TimeZone.getDefault().getID();
        return new Gson().toJson(backup);
    }

    /**
     * Scrie un backup automat dacă cel mai recent e mai vechi de ~o zi.
     * De apelat pe background (ex: la părăsirea aplicației).
     */
    public static void maybeAutoBackup(Context context) {
        try {
            File[] existing = listAutoBackups(context);
            long now = System.currentTimeMillis();
            if (existing.length > 0) {
                // Negativă doar dacă toate backupurile sunt din viitor: atunci scriem unul nou
                long age = now - existing[0].lastModified();
                if (age >= 0 && age < AUTO_BACKUP_MIN_INTERVAL_MS) return;
            }

            // O aplicație goală nu are ce salva, dar ar evacua treptat backupurile bune
            AppDatabase db = AppDatabase.getInstance(context);
            if (db.taskDao().getTotalCount() == 0 && db.taskDao().getAllHistory().isEmpty()) return;

            String stamp = new SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(new Date(now));
            File out = new File(backupDir(context), "auto_backup_" + stamp + ".json");
            // Scriem lângă și redenumim: un proces oprit la mijloc nu lasă un backup trunchiat
            // care să pară cel mai recent.
            File tmp = new File(out.getPath() + ".tmp");
            try (Writer writer = new OutputStreamWriter(
                    new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
                writer.write(exportJson(context));
            }
            if (!tmp.renameTo(out)) {
                tmp.delete();
                throw new IOException("Could not finalize " + out);
            }

            // Curățăm backupurile vechi
            File[] all = listAutoBackups(context);
            for (int i = AUTO_BACKUP_KEEP; i < all.length; i++) {
                all[i].delete();
            }
        } catch (Exception e) {
            Log.e(TAG, "Auto backup failed", e);
        }
    }

    /**
     * Aduce câmpurile de program în intervalele valide. JSON-ul de backup poate fi
     * editat manual, iar valori absurde (mască fără nicio zi validă, ritm 0) ar
     * strica matematica de perioade.
     */
    private static void sanitize(Task task) {
        task.daysOfWeekMask &= 0x7F; // doar biții Luni..Duminică
        if (task.repeatDays < 1) task.repeatDays = 1;
        if (task.cooldownHours < 1) task.cooldownHours = 24;
        if (task.resetHour < 0 || task.resetHour > 23) task.resetHour = 0;
        if (task.resetMinute < 0 || task.resetMinute > 59) task.resetMinute = 0;
        if (task.reminderHour < 0 || task.reminderHour > 23) task.reminderHour = 20;
        if (task.reminderMinute < 0 || task.reminderMinute > 59) task.reminderMinute = 0;
        if (task.title == null) task.title = "";
        if (task.isDaily) task.isCooldown24h = false;
        if (!task.isDaily) {
            task.isFrozen = false;
            task.frozenSince = 0;
        }
        if (task.periodStart < 0) task.periodStart = 0;
        if (task.streakResetAt < 0) task.streakResetAt = 0;
        if (task.lastCompletionTimestamp < 0) task.lastCompletionTimestamp = 0;
        if (task.lastCompletionKey < 0) task.lastCompletionKey = 0;
        if (task.currentStreak < 0) task.currentStreak = 0;
        if (task.bestStreak < 0) task.bestStreak = 0;
        if (task.subtasks == null) task.subtasks = new ArrayList<>();
        for (Iterator<Subtask> it = task.subtasks.iterator(); it.hasNext(); ) {
            Subtask s = it.next();
            if (s == null) it.remove();
            else if (s.title == null) s.title = "";
        }
    }

    /** Un JSON valid dar fără listă de task-uri (ex. alt fișier) nu e un backup. */
    public static boolean isValidBackup(BackupData backup) {
        return backup != null && backup.tasks != null && !backup.tasks.contains(null);
    }

    /**
     * Înlocuiește toate datele cu cele din backup (de apelat pe background).
     * Totul într-o tranzacție: dacă ceva eșuează, datele existente rămân neatinse.
     * Streak-urile sunt recalculate din istoric de apelant (TaskHelper.restoreBackup).
     */
    public static void importBackup(Context context, BackupData backup) {
        if (!isValidBackup(backup)) throw new IllegalArgumentException("Not a DailyFocus backup");

        AppDatabase db = AppDatabase.getInstance(context);
        TaskDao dao = db.taskDao();
        db.runInTransaction(() -> {
            dao.deleteAllTasks();
            dao.deleteAllHistory();
            dao.deleteAllFreezes();

            int maxTaskId = 0;
            for (Task t : backup.tasks) {
                sanitize(t);
                maxTaskId = Math.max(maxTaskId, (int) dao.insert(t));
            }
            if (backup.history != null) {
                for (TaskHistory h : backup.history) {
                    if (h == null) continue;
                    dao.insertHistory(h);
                    maxTaskId = Math.max(maxTaskId, h.taskId);
                }
            }
            if (backup.freezes != null) {
                for (StreakFreeze f : backup.freezes) {
                    if (f == null) continue;
                    dao.insertFreeze(f);
                    maxTaskId = Math.max(maxTaskId, f.taskId);
                }
            }
            reserveTaskIds(dao, maxTaskId);
            DayKeyZone.rebaseImported(db, backup.timeZone);
        });
        DayKeyZone.markSynced(context);
    }

    /**
     * Istoricul păstrează și task-uri șterse. Fără rezervare, un task nou ar putea primi
     * id-ul unuia șters și i-ar moșteni completările. AUTOINCREMENT ține minte cel mai
     * mare id folosit vreodată, deci e destul să-l inserăm și să-l ștergem.
     */
    private static void reserveTaskIds(TaskDao dao, int maxTaskId) {
        if (maxTaskId <= 0 || maxTaskId == Integer.MAX_VALUE || dao.getTaskById(maxTaskId) != null) return;
        Task placeholder = new Task("", false, 0, 0, false);
        placeholder.id = maxTaskId;
        dao.insert(placeholder);
        dao.delete(placeholder);
    }
}
