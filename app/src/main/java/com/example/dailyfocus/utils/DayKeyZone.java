package com.example.dailyfocus.utils;

import android.content.Context;
import android.content.SharedPreferences;
import com.example.dailyfocus.data.AppDatabase;
import com.example.dailyfocus.data.StreakFreeze;
import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskDao;
import com.example.dailyfocus.data.TaskHistory;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

/**
 * Cheile de zi (istoric, îngheţuri) sunt miezul nopții LOCAL, în milisecunde. Când se
 * schimbă fusul orar, aceeași zi calendaristică are altă cheie: fără conversie seria
 * s-ar pierde, harta activității s-ar goli și resetul s-ar face la altă oră.
 *
 * Aici mutăm toate cheile dintr-un fus în altul, păstrând ziua calendaristică.
 */
public final class DayKeyZone {

    private static final String PREFS = "day_key_zone";
    private static final String KEY_ZONE = "zone_id";
    private static final long HALF_DAY_MS = Periods.DAY_MS / 2;

    private DayKeyZone() {}

    /** Convertește datele dacă fusul s-a schimbat de la ultima verificare (pe background). */
    public static void sync(Context context) {
        String current = TimeZone.getDefault().getID();
        String saved = prefs(context).getString(KEY_ZONE, null);
        if (current.equals(saved)) return;

        AppDatabase db = AppDatabase.getInstance(context);
        db.runInTransaction(() -> rebaseAll(db, zoneOrNull(saved)));
        markSynced(context);
    }

    /** Pentru un backup proaspăt importat; zoneId null = backup vechi, fus necunoscut. */
    public static void rebaseImported(AppDatabase db, String zoneId) {
        rebaseAll(db, zoneOrNull(zoneId));
    }

    public static void markSynced(Context context) {
        prefs(context).edit().putString(KEY_ZONE, TimeZone.getDefault().getID()).commit();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static TimeZone zoneOrNull(String id) {
        if (id == null) return null;
        // getTimeZone întoarce GMT pentru un id necunoscut — nu vrem să ghicim așa
        TimeZone zone = TimeZone.getTimeZone(id);
        return zone.getID().equals(id) ? zone : null;
    }

    private static void rebaseAll(AppDatabase db, TimeZone from) {
        TaskDao dao = db.taskDao();

        // Ștergem și reinserăm: un UPDATE rând cu rând s-ar putea ciocni cu o cheie încă
        // neconvertită (fusuri aflate la exact 24h distanță).
        List<TaskHistory> history = dao.getAllHistory();
        dao.deleteAllHistory();
        for (TaskHistory h : history) {
            h.dateTimestamp = rebaseDayKey(h.dateTimestamp, from);
            dao.insertHistory(h);
        }

        List<StreakFreeze> freezes = dao.getAllFreezes();
        dao.deleteAllFreezes();
        for (StreakFreeze f : freezes) {
            f.dayKey = rebaseDayKey(f.dayKey, from);
            dao.insertFreeze(f);
        }

        for (Task task : dao.getAllTasks()) {
            if (task.streakResetAt > 0) task.streakResetAt = rebaseDayKey(task.streakResetAt, from);
            if (task.lastCompletionKey > 0) {
                task.lastCompletionKey = rebaseDayKey(task.lastCompletionKey, from);
            }
            if (task.isDaily && task.periodStart > 0) {
                task.periodStart = Periods.nearestResetPoint(task, rebaseWallClock(task.periodStart, from));
            }
            dao.update(task);
        }
    }

    /**
     * Aceeași zi calendaristică, în fusul curent. Pornim de la prânz ca o cheie ușor
     * decalată să cadă tot pe ziua ei; fără fus sursă alegem cel mai apropiat miez de noapte.
     */
    static long rebaseDayKey(long key, TimeZone from) {
        return Periods.dayKey(rebaseWallClock(key + HALF_DAY_MS, from));
    }

    /** Aceeași dată și oră de pe ceas, citite în {@code from} și scrise în fusul curent. */
    private static long rebaseWallClock(long timestamp, TimeZone from) {
        if (from == null) return timestamp;
        Calendar source = Calendar.getInstance(from);
        source.setTimeInMillis(timestamp);
        Calendar target = Calendar.getInstance();
        target.clear();
        target.set(source.get(Calendar.YEAR), source.get(Calendar.MONTH), source.get(Calendar.DAY_OF_MONTH),
                source.get(Calendar.HOUR_OF_DAY), source.get(Calendar.MINUTE), 0);
        return target.getTimeInMillis();
    }
}
