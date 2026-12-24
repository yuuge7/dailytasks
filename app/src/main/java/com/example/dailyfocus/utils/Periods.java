package com.example.dailyfocus.utils;

import com.example.dailyfocus.data.Task;
import java.util.Calendar;

/**
 * Toată matematica de perioade într-un singur loc.
 *
 * O "perioadă" este intervalul în care un task zilnic poate fi completat o singură dată:
 *  - repeatDays == 1, fără mască: de la ora de reset până a doua zi la ora de reset;
 *  - repeatDays > 1: N zile de la ultimul punct de reset;
 *  - daysOfWeekMask != 0: de la ora de reset a unei zile active până la ora de reset
 *    a următoarei zile active (zilele inactive aparțin perioadei precedente).
 *
 * Istoricul este cheiat pe miezul nopții al zilei în care a ÎNCEPUT perioada,
 * astfel încât o completare la 01:00 pentru un task cu reset la 04:00 se
 * înregistrează pe ziua calendaristică corectă.
 */
public final class Periods {

    public static final long DAY_MS = 24 * 60 * 60 * 1000L;

    private Periods() {}

    /** Miezul nopții al zilei din care face parte timestamp-ul. */
    public static long dayKey(long timestamp) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(timestamp);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    /** bit 0 = Luni ... bit 6 = Duminică. */
    public static boolean maskHasDay(int mask, Calendar cal) {
        int dow = cal.get(Calendar.DAY_OF_WEEK); // SUNDAY=1 ... SATURDAY=7
        int bit = (dow == Calendar.SUNDAY) ? 6 : dow - Calendar.MONDAY; // Luni=0 ... Duminică=6
        return (mask & (1 << bit)) != 0;
    }

    /** Punctul de reset (resetHour:resetMinute) al zilei în care cade timestamp-ul. */
    private static Calendar resetPointOfDay(Task task, long timestamp) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(timestamp);
        cal.set(Calendar.HOUR_OF_DAY, task.resetHour);
        cal.set(Calendar.MINUTE, task.resetMinute);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal;
    }

    /**
     * Începutul perioadei curente calculat direct din "acum".
     * Pentru repeatDays > 1 nu poate reconstitui ancora — folosit doar la
     * inițializare sau când ritmul nou nu are ce ancoră păstra.
     */
    public static long currentPeriodStart(Task task, long now) {
        Calendar cal = resetPointOfDay(task, now);
        if (cal.getTimeInMillis() > now) {
            cal.add(Calendar.DAY_OF_YEAR, -1);
        }
        if (task.daysOfWeekMask != 0) {
            // Mergem înapoi până la cea mai recentă zi activă (max o săptămână)
            for (int i = 0; i < 7 && !maskHasDay(task.daysOfWeekMask, cal); i++) {
                cal.add(Calendar.DAY_OF_YEAR, -1);
            }
        }
        return cal.getTimeInMillis();
    }

    /**
     * Avansează o zi în direcția dată până când cade pe o zi activă din mască.
     * Se oprește după o săptămână întreagă: o mască validă are cel puțin o zi din 7,
     * iar una coruptă (ex. dintr-un backup editat manual) ar bloca altfel aplicația.
     */
    private static void stepToMaskDay(Task task, Calendar cal, int step) {
        for (int i = 0; i < 7; i++) {
            cal.add(Calendar.DAY_OF_YEAR, step);
            if (maskHasDay(task.daysOfWeekMask, cal)) return;
        }
    }

    private static Calendar stepForward(Task task, long timestamp) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(timestamp);
        if (task.daysOfWeekMask != 0) {
            stepToMaskDay(task, cal, 1);
        } else {
            cal.add(Calendar.DAY_OF_YEAR, Math.max(1, task.repeatDays));
        }
        return cal;
    }

    /**
     * Următorul punct de reset după periodStart. Avansează întotdeauna cel puțin o zi.
     * Ora se fixează din nou la fiecare pas: dacă un reset a căzut în ora sărită la
     * trecerea la ora de vară, următoarele nu rămân decalate.
     */
    public static long nextPeriodStart(Task task, long periodStart) {
        return resetPointOfDay(task, stepForward(task, periodStart).getTimeInMillis()).getTimeInMillis();
    }

    /** Cheia (miezul nopții) zilei programate următoare. */
    public static long nextScheduledDayKey(Task task, long dayKey) {
        return dayKey(stepForward(task, dayKey).getTimeInMillis());
    }

    /** Punctul de reset cel mai apropiat de timestamp (corectează decalaje sub 12 ore). */
    public static long nearestResetPoint(Task task, long timestamp) {
        Calendar cal = resetPointOfDay(task, timestamp);
        cal.add(Calendar.DAY_OF_YEAR, -1);
        long best = cal.getTimeInMillis();
        for (int i = 0; i < 2; i++) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
            long candidate = cal.getTimeInMillis();
            if (Math.abs(candidate - timestamp) < Math.abs(best - timestamp)) best = candidate;
        }
        return best;
    }

    /** Prima apariție a orei date (HH:mm) la sau după timestamp. */
    public static long firstTimeAtOrAfter(long timestamp, int hour, int minute) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(timestamp);
        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, minute);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() < timestamp) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
            cal.set(Calendar.HOUR_OF_DAY, hour);
            cal.set(Calendar.MINUTE, minute);
        }
        return cal.getTimeInMillis();
    }

    /** Ziua dată, la ora de reset a task-ului. */
    public static long resetPointOn(Task task, long timestamp) {
        return resetPointOfDay(task, timestamp).getTimeInMillis();
    }

    /**
     * Reminderul perioadei: prima apariție a orei alese după începutul ei. Cu zile alese,
     * trebuie să cadă pe una dintre ele: la un reminder mai devreme decât resetul, prima
     * apariție e a doua zi, când task-ul poate să nu fie programat.
     */
    public static long reminderTime(Task task, long periodStart) {
        long time = firstTimeAtOrAfter(periodStart, task.reminderHour, task.reminderMinute);
        if (task.daysOfWeekMask == 0) return time;

        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(time);
        if (maskHasDay(task.daysOfWeekMask, cal)) return time;
        stepToMaskDay(task, cal, 1);
        return firstTimeAtOrAfter(dayKey(cal.getTimeInMillis()), task.reminderHour, task.reminderMinute);
    }

    /** Cheia (miezul nopții) zilei programate anterioare — pentru mersul înapoi prin streak. */
    public static long previousScheduledDayKey(Task task, long dayKey) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(dayKey);
        if (task.daysOfWeekMask != 0) {
            stepToMaskDay(task, cal, -1);
        } else {
            cal.add(Calendar.DAY_OF_YEAR, -Math.max(1, task.repeatDays));
        }
        return cal.getTimeInMillis();
    }

    /** Se asigură că periodStart este inițializat pentru task-uri zilnice. */
    public static void ensurePeriodStart(Task task, long now) {
        if (task.isDaily && task.periodStart == 0) {
            // Pentru task-uri existente completate, ancorăm pe ziua completării ca să nu
            // pierdem o perioadă la migrare; altfel pe perioada curentă.
            long anchor = (task.isCompleted && task.lastCompletionTimestamp > 0)
                    ? task.lastCompletionTimestamp : now;
            task.periodStart = currentPeriodStart(task, anchor);
        }
    }

    /**
     * Cheia de istoric pentru starea curentă a task-ului:
     * ziua în care a început perioada curentă (task zilnic) sau ziua momentului dat.
     */
    public static long historyKey(Task task, long timestamp) {
        if (task.isDaily) {
            ensurePeriodStart(task, timestamp);
            return dayKey(task.periodStart);
        }
        return dayKey(timestamp);
    }

    /**
     * În ziua dată începea o perioadă a task-ului? Zilele inactive (mască) și cele din
     * interiorul unui ciclu de N zile nu sunt "ratate".
     */
    public static boolean isScheduledOn(Task task, long dayKey) {
        if (!task.isDaily) return true;
        if (task.daysOfWeekMask != 0) {
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(dayKey);
            return maskHasDay(task.daysOfWeekMask, cal);
        }
        if (task.repeatDays <= 1 || task.periodStart == 0) return true;
        long cursor = dayKey(task.periodStart);
        while (cursor > dayKey) cursor = previousScheduledDayKey(task, cursor);
        return cursor == dayKey;
    }
}
