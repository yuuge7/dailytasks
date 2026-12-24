package com.example.dailyfocus.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.NotificationManager;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.service.notification.StatusBarNotification;
import androidx.room.Room;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.example.dailyfocus.utils.Periods;
import com.example.dailyfocus.utils.TaskHelper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Regresii pe fluxurile care ating baza de date. Rulează pe emulator / dispozitiv. */
@RunWith(AndroidJUnit4.class)
public class RegressionTest {

    private static final String MIGRATION_DB = "migration_test_db";

    private Context context;
    private TaskDao dao;
    private TimeZone originalZone;

    @Before
    public void setUp() {
        originalZone = TimeZone.getDefault();
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        AppDatabase.getInstance(context).clearAllTables();
        dao = AppDatabase.getInstance(context).taskDao();
    }

    @After
    public void tearDown() {
        TimeZone.setDefault(originalZone);
        AppDatabase.getInstance(context).clearAllTables();
        context.deleteDatabase(MIGRATION_DB);
    }

    private static long dayKeyAgo(int days) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(Periods.dayKey(System.currentTimeMillis()));
        cal.add(Calendar.DAY_OF_YEAR, -days);
        return cal.getTimeInMillis();
    }

    /** Task zilnic cu reset la 00:00, completat în fiecare zi din [from..to] (zile în urmă). */
    private Task dailyTask(int periodDaysAgo, boolean completed, int streak, int... doneDaysAgo) {
        Task task = new Task("t", true, 0, 0, false);
        task.periodStart = dayKeyAgo(periodDaysAgo);
        task.isCompleted = completed;
        task.lastCompletionTimestamp = completed ? task.periodStart + 1000 : 0;
        task.currentStreak = streak;
        task.bestStreak = streak;
        task.id = (int) dao.insert(task);
        for (int d : doneDaysAgo) dao.insertHistory(new TaskHistory(task.id, "t", dayKeyAgo(d)));
        return dao.getTaskById(task.id);
    }

    @Test
    public void uncheckingStaleRowAfterResetKeepsYesterday() {
        // Lista a rămas deschisă peste miezul nopții și încă arată bifa de ieri
        Task stale = dailyTask(1, true, 3, 1, 2, 3);
        TaskHelper.toggleTask(context, stale);

        assertEquals(3, dao.getHistoryForTask(stale.id).size());
        assertEquals(3, dao.getTaskById(stale.id).currentStreak);
    }

    @Test
    public void completingStaleRowKeepsStreak() {
        Task stale = dailyTask(0, false, 2, 1, 2);
        // Bifat între timp din notificare / widget
        TaskHelper.completeTask(context, dao.getTaskById(stale.id));
        TaskHelper.completeTask(context, stale);

        assertEquals(3, dao.getTaskById(stale.id).currentStreak);
    }

    @Test
    public void failedImportLeavesDataUntouched() {
        dailyTask(0, false, 1, 1);
        Task a = new Task("a", false, 0, 0, false);
        Task b = new Task("b", false, 0, 0, false);
        a.id = 7;
        b.id = 7; // cheie duplicată -> insert eșuat la jumătatea importului
        try {
            TaskRepository.importBackup(context,
                    new BackupData(Arrays.asList(a, b), new ArrayList<>(), new ArrayList<>()));
        } catch (RuntimeException expected) {
            // importul are voie să eșueze, dar nu să piardă datele
        }
        assertEquals(1, dao.getTotalCount());
        assertEquals("t", dao.getAllTasks().get(0).title);
    }

    @Test
    public void importOfUnrelatedJsonDoesNotWipeData() {
        dailyTask(0, false, 1, 1);
        try {
            TaskRepository.importBackup(context, new BackupData()); // "{}"
        } catch (RuntimeException expected) {
            // respins
        }
        assertEquals(1, dao.getTotalCount());
    }

    @Test
    public void importedDeletedTaskIdIsNeverReused() {
        int orphanId = 100000;
        Task a = new Task("a", true, 0, 0, false);
        a.id = 1;
        TaskRepository.importBackup(context, new BackupData(
                new ArrayList<>(Arrays.asList(a)),
                new ArrayList<>(Arrays.asList(new TaskHistory(orphanId, "șters", dayKeyAgo(1)))),
                null));
        long newId = dao.insert(new Task("nou", true, 0, 0, false));
        assertTrue("id " + newId, newId > orphanId);
        assertEquals(1, dao.getTotalCount() - 1);
    }

    @Test
    public void importKeepsEveryNDaysAnchorAndStreak() {
        Task t = new Task("n", true, 0, 0, false);
        t.id = 1;
        t.repeatDays = 3;
        t.periodStart = dayKeyAgo(1);
        t.currentStreak = 2;
        t.bestStreak = 2;
        List<TaskHistory> history = new ArrayList<>();
        history.add(new TaskHistory(1, "n", dayKeyAgo(4)));
        history.add(new TaskHistory(1, "n", dayKeyAgo(7)));
        TaskRepository.importBackup(context,
                new BackupData(new ArrayList<>(Arrays.asList(t)), history, null));
        TaskHelper.recomputeAllFromHistory(context);

        Task loaded = dao.getTaskById(1);
        assertEquals(dayKeyAgo(1), loaded.periodStart);
        assertEquals(2, loaded.currentStreak);
    }

    @Test
    public void streakSurvivesTimezoneChange() {
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Bucharest"));
        TaskHelper.checkAndResetTasks(context);
        Task t = dailyTask(0, true, 3, 0, 1, 2);

        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        TaskHelper.checkAndResetTasks(context);
        TaskHelper.recomputeAllFromHistory(context);

        Task loaded = dao.getTaskById(t.id);
        assertEquals(3, loaded.currentStreak);
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(loaded.periodStart);
        assertEquals("resetul rămâne la 00:00 local", 0, cal.get(Calendar.HOUR_OF_DAY));
    }

    @Test
    public void uncheckingSecondCooldownCompletionKeepsFirst() {
        Task t = new Task("c", false, 0, 0, true);
        t.cooldownHours = 1;
        t.id = (int) dao.insert(t);
        TaskHelper.completeTask(context, dao.getTaskById(t.id));
        // Cooldown expirat, task din nou disponibil în aceeași zi
        Task again = dao.getTaskById(t.id);
        again.isCompleted = false;
        dao.update(again);
        TaskHelper.completeTask(context, dao.getTaskById(t.id));
        TaskHelper.uncompleteTask(context, dao.getTaskById(t.id));

        assertEquals(1, dao.getHistoryForTask(t.id).size());
        assertEquals(1, dao.getTaskById(t.id).currentStreak);
    }

    @Test
    public void cooldownRestoreRespectsManualReset() {
        Task t = new Task("c", false, 0, 0, true);
        t.streakResetAt = dayKeyAgo(0);
        assertEquals(0, TaskHelper.restorableDayKey(t, null, null, System.currentTimeMillis()));
    }

    @Test
    public void undoingACompletionRestoresTheRecord() {
        Task t = dailyTask(0, false, 5, 1, 2, 3, 4, 5);
        TaskHelper.completeTask(context, t);
        assertEquals(6, dao.getTaskById(t.id).bestStreak);
        TaskHelper.uncompleteTask(context, t);
        assertEquals(5, dao.getTaskById(t.id).bestStreak);
        assertEquals(5, dao.getTaskById(t.id).currentStreak);
    }

    @Test
    public void uncheckingOneSubtaskKeepsTheOthers() {
        Task t = dailyTask(0, false, 0);
        t.subtasks = new ArrayList<>(Arrays.asList(new Subtask("a"), new Subtask("b")));
        dao.update(t);
        TaskHelper.setSubtaskCompleted(context, t.id, 0, true);
        assertFalse(dao.getTaskById(t.id).isCompleted);
        TaskHelper.setSubtaskCompleted(context, t.id, 1, true);
        assertTrue(dao.getTaskById(t.id).isCompleted);
        assertEquals(1, dao.getHistoryForTask(t.id).size());

        TaskHelper.setSubtaskCompleted(context, t.id, 0, false);
        Task loaded = dao.getTaskById(t.id);
        assertFalse(loaded.isCompleted);
        assertFalse(loaded.subtasks.get(0).isCompleted);
        assertTrue(loaded.subtasks.get(1).isCompleted);
        assertEquals(0, dao.getHistoryForTask(t.id).size());
    }

    @Test
    public void partialSubtasksResetWithThePeriod() {
        Task t = dailyTask(1, false, 0);
        t.subtasks = new ArrayList<>(Arrays.asList(new Subtask("a"), new Subtask("b")));
        t.subtasks.get(0).isCompleted = true;
        dao.update(t);
        TaskHelper.checkAndResetTasks(context);
        assertFalse(dao.getTaskById(t.id).subtasks.get(0).isCompleted);
    }

    private static Task copyForEdit(Task t) {
        Task e = new Task(t.title, t.isDaily, t.resetHour, t.resetMinute, t.isCooldown24h);
        e.id = t.id;
        e.subtasks = t.subtasks;
        return e;
    }

    @Test
    public void editingFromAStaleDialogKeepsCompletion() {
        Task t = dailyTask(0, false, 1, 1);
        Task edited = copyForEdit(t);
        edited.title = "nou";
        TaskHelper.completeTask(context, t); // din notificare, cu dialogul deschis
        TaskHelper.editTask(context, edited);

        Task loaded = dao.getTaskById(t.id);
        assertEquals("nou", loaded.title);
        assertTrue(loaded.isCompleted);
        assertEquals(2, loaded.currentStreak);
    }

    @Test
    public void convertingAFrozenTaskUnfreezesIt() {
        Task t = dailyTask(0, false, 1, 1);
        t = TaskHelper.setFrozen(context, t, true);
        assertTrue(t.isFrozen);
        Task edited = copyForEdit(t);
        edited.isDaily = false;
        edited.isCooldown24h = true;
        assertFalse(TaskHelper.editTask(context, edited).isFrozen);
    }

    @Test
    public void missedDayBreaksStreakButFrozenDayDoesNot() {
        Task missed = dailyTask(1, false, 3, 2, 3, 4);
        Task frozen = dailyTask(1, false, 3, 2, 3, 4);
        frozen.isFrozen = true;
        frozen.frozenSince = dayKeyAgo(1) + 1000;
        dao.update(frozen);
        TaskHelper.checkAndResetTasks(context);
        assertEquals(0, dao.getTaskById(missed.id).currentStreak);
        assertEquals(3, dao.getTaskById(frozen.id).currentStreak);

        // Restaurarea leagă la loc lanțul celui ratat
        assertEquals(4, TaskHelper.restoreStreak(context, missed).currentStreak);
    }

    @Test
    public void backupFromAnotherTimezoneKeepsStreak() {
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"));
        List<TaskHistory> history = new ArrayList<>();
        for (int d = 1; d <= 4; d++) history.add(new TaskHistory(1, "x", dayKeyAgo(d)));
        Task t = new Task("x", true, 0, 0, false);
        t.id = 1;
        t.periodStart = dayKeyAgo(0);
        BackupData backup = new BackupData(new ArrayList<>(Arrays.asList(t)), history, null);
        backup.timeZone = "Pacific/Honolulu";

        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Bucharest"));
        TaskRepository.importBackup(context, backup);
        for (TaskHistory h : dao.getAllHistory()) {
            assertEquals(Periods.dayKey(h.dateTimestamp), h.dateTimestamp);
        }
        TaskHelper.recomputeAllFromHistory(context);
        assertEquals(4, dao.getTaskById(1).currentStreak);
    }

    @Test
    public void clockSetBackDoesNotLockTasks() {
        Task t = dailyTask(0, false, 0);
        t.periodStart = dayKeyAgo(-400);
        t.isCompleted = true;
        dao.update(t);
        TaskHelper.checkAndResetTasks(context);
        Task loaded = dao.getTaskById(t.id);
        assertEquals(dayKeyAgo(0), loaded.periodStart);
        assertFalse(loaded.isCompleted);
    }

    @Test
    public void uncheckingCooldownAfterTimezoneChangeDeletesItsOwnDay() {
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Bucharest"));
        TaskHelper.checkAndResetTasks(context); // fixează fusul cheilor
        Task t = new Task("c", false, 0, 0, true);
        t.cooldownHours = 200;
        t.isCompleted = true;
        // Completat ieri la 03:00 în București = alaltăieri seara la New York
        t.lastCompletionKey = dayKeyAgo(1);
        t.lastCompletionTimestamp = t.lastCompletionKey + 3 * 60 * 60 * 1000L;
        t.currentStreak = 2;
        t.id = (int) dao.insert(t);
        dao.insertHistory(new TaskHistory(t.id, "c", dayKeyAgo(2)));
        dao.insertHistory(new TaskHistory(t.id, "c", dayKeyAgo(1)));
        Calendar kept = Calendar.getInstance();
        kept.setTimeInMillis(dayKeyAgo(2));
        int keptDay = kept.get(Calendar.DAY_OF_MONTH);

        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        TaskHelper.uncompleteTask(context, t);

        List<TaskHistory> left = dao.getHistoryForTask(t.id);
        assertEquals(1, left.size());
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(left.get(0).dateTimestamp);
        assertEquals(keptDay, cal.get(Calendar.DAY_OF_MONTH));
    }

    @Test
    public void changingResetHourKeepsEveryNDaysCycle() {
        Task t = dailyTask(1, true, 2, 1, 4);
        t.repeatDays = 3;
        t.subtasks = new ArrayList<>(Arrays.asList(new Subtask("a")));
        t.subtasks.get(0).isCompleted = true;
        dao.update(t);
        Task edited = copyForEdit(t);
        edited.repeatDays = 3;
        edited.resetHour = 1;
        TaskHelper.editTask(context, edited);

        Task loaded = dao.getTaskById(t.id);
        assertTrue(loaded.isCompleted);
        assertTrue(loaded.subtasks.get(0).isCompleted);
        assertEquals(2, loaded.currentStreak);
        assertEquals(dayKeyAgo(1), Periods.dayKey(loaded.periodStart));
    }

    @Test
    public void futureDatedBackupsDoNotEvictTheOthers() throws Exception {
        dailyTask(0, false, 1, 1);
        java.io.File dir = new java.io.File(context.getExternalFilesDir(null), "backups");
        dir.mkdirs();
        long now = System.currentTimeMillis();
        for (java.io.File f : TaskRepository.listAutoBackups(context)) f.delete();
        for (int i = 0; i < 6; i++) {
            // Unul din viitor, celelalte de acum 1..5 zile
            java.io.File f = new java.io.File(dir, "auto_backup_test" + i + ".json");
            assertTrue(f.createNewFile());
            assertTrue(f.setLastModified(i == 0 ? now + 30 * Periods.DAY_MS : now - i * Periods.DAY_MS));
        }
        TaskRepository.maybeAutoBackup(context);
        assertEquals(7, TaskRepository.listAutoBackups(context).length);
        long newest = TaskRepository.listAutoBackups(context)[0].lastModified();
        assertTrue(newest <= System.currentTimeMillis());

        Thread.sleep(1100);
        TaskRepository.maybeAutoBackup(context);
        java.io.File[] after = TaskRepository.listAutoBackups(context);
        assertEquals("limita de unul pe zi", newest, after[0].lastModified());
        assertEquals("auto_backup_test0.json", after[6].getName());
        for (java.io.File f : after) f.delete();
    }

    @Test
    public void lateReminderIsShownInsteadOfLost() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .grantRuntimePermission(context.getPackageName(), "android.permission.POST_NOTIFICATIONS");
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.cancelAll();
        Task t = dailyTask(0, false, 0);
        t.hasReminder = true;
        dao.update(t);
        // Alarma trebuia să sune acum o clipă, dar sistemul a întârziat-o
        context.getSharedPreferences("pending_reminders", Context.MODE_PRIVATE).edit()
                .putLong(String.valueOf(t.id), System.currentTimeMillis() - 1).commit();
        TaskHelper.loadCurrent(context, t.id);
        assertTrue(hasNotification(manager, t.id));

        // O singură dată
        manager.cancelAll();
        TaskHelper.loadCurrent(context, t.id);
        assertFalse(hasNotification(manager, t.id));
    }

    private static boolean hasNotification(NotificationManager manager, int id) {
        android.os.SystemClock.sleep(500);
        for (StatusBarNotification n : manager.getActiveNotifications()) {
            if (n.getId() == id) return true;
        }
        return false;
    }

    @Test
    public void migratesFromVersion3() {
        context.deleteDatabase(MIGRATION_DB);
        SQLiteDatabase old = context.openOrCreateDatabase(MIGRATION_DB, Context.MODE_PRIVATE, null);
        old.execSQL("CREATE TABLE tasks (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, title TEXT,"
                + " isCompleted INTEGER NOT NULL, isDaily INTEGER NOT NULL, resetHour INTEGER NOT NULL,"
                + " resetMinute INTEGER NOT NULL, isCooldown24h INTEGER NOT NULL,"
                + " lastCompletionTimestamp INTEGER NOT NULL, currentStreak INTEGER NOT NULL,"
                + " hasReminder INTEGER NOT NULL, reminderHour INTEGER NOT NULL, reminderMinute INTEGER NOT NULL,"
                + " cooldownHours INTEGER NOT NULL DEFAULT 24, orderIndex INTEGER NOT NULL DEFAULT 0)");
        old.execSQL("CREATE TABLE task_history (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,"
                + " taskId INTEGER NOT NULL, dateTimestamp INTEGER NOT NULL,"
                + " FOREIGN KEY(taskId) REFERENCES tasks(id) ON DELETE CASCADE)");
        old.execSQL("CREATE INDEX index_task_history_taskId ON task_history(taskId)");
        old.execSQL("INSERT INTO tasks (title,isCompleted,isDaily,resetHour,resetMinute,isCooldown24h,"
                + "lastCompletionTimestamp,currentStreak,hasReminder,reminderHour,reminderMinute)"
                + " VALUES ('vechi',0,1,0,0,0,0,4,0,20,0)");
        old.setVersion(3);
        old.close();

        AppDatabase db = Room.databaseBuilder(context, AppDatabase.class, MIGRATION_DB)
                .addMigrations(AppDatabase.ALL_MIGRATIONS)
                .build();
        try {
            Task t = db.taskDao().getAllTasks().get(0);
            assertEquals("vechi", t.title);
            assertNotNull(t.subtasks);
            assertFalse(t.isFrozen);
            assertEquals(4, t.bestStreak);
        } finally {
            db.close();
        }
    }
}
