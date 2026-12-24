package com.example.dailyfocus.utils;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;
import com.example.dailyfocus.R;
import com.example.dailyfocus.data.AppDatabase;
import com.example.dailyfocus.data.BackupData;
import com.example.dailyfocus.data.StreakFreeze;
import com.example.dailyfocus.data.Subtask;
import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskHistory;
import com.example.dailyfocus.data.TaskRepository;
import com.example.dailyfocus.receiver.NotificationReceiver;
import com.example.dailyfocus.widget.TaskWidgetProvider;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Singura sursă de adevăr pentru resetări, completări și streak-uri.
 * Toate metodele care ating baza de date trebuie apelate de pe un thread de background
 * (vezi TaskRepository).
 *
 * Ecranele, widget-ul și notificările țin copii ale task-urilor care pot fi vechi. De aceea
 * orice modificare primește doar CE vrea utilizatorul, recitește rândul din DB, închide
 * perioadele expirate și abia apoi scrie — totul într-o tranzacție. Metodele întorc rândul
 * proaspăt, sau null dacă task-ul a fost șters între timp.
 */
public class TaskHelper {

    private static final String TAG = "TaskHelper";

    /** Toleranță peste care un moment "din viitor" înseamnă ceas dat înapoi, nu fus schimbat. */
    private static final long FUTURE_TOLERANCE_MS = 2 * Periods.DAY_MS;

    private interface Mutation {
        void apply(Task task, long now);
    }

    /** Recitește task-ul, îl aduce la zi, aplică modificarea și reprogramează reminderul. */
    private static Task mutate(Context context, int taskId, Mutation mutation) {
        DayKeyZone.sync(context);
        AppDatabase db = AppDatabase.getInstance(context);
        long now = System.currentTimeMillis();
        Task result = db.runInTransaction((Callable<Task>) () -> {
            Task task = db.taskDao().getTaskById(taskId);
            if (task == null) return null;
            rollOver(db, task, now);
            mutation.apply(task, now);
            db.taskDao().update(task);
            return task;
        });
        if (result != null) scheduleTaskNotification(context, result);
        return result;
    }

    /** Rândul curent din DB, cu perioadele expirate deja închise. */
    public static Task loadCurrent(Context context, int taskId) {
        return mutate(context, taskId, (task, now) -> { });
    }

    public static boolean checkAndResetTasks(Context context) {
        return checkAndResetTasks(context, false);
    }

    /**
     * Verifică și resetează task-urile expirate. Întoarce true dacă s-a schimbat ceva.
     * Reprogramează notificările task-urilor resetate.
     *
     * @param notifyUnlocked anunță task-urile cooldown redevenite disponibile. Notificarea
     *        se dă aici, nu în alarma ei: oricare verificare ajunge prima resetează task-ul
     *        și anulează alarma, iar anunțul s-ar pierde.
     */
    public static boolean checkAndResetTasks(Context context, boolean notifyUnlocked) {
        DayKeyZone.sync(context);
        AppDatabase db = AppDatabase.getInstance(context);
        long now = System.currentTimeMillis();

        List<Task> changed = db.runInTransaction((Callable<List<Task>>) () -> {
            List<Task> updated = new ArrayList<>();
            for (Task task : db.taskDao().getAllTasks()) {
                if (rollOver(db, task, now)) {
                    db.taskDao().update(task);
                    updated.add(task);
                }
            }
            return updated;
        });

        for (Task task : changed) {
            scheduleTaskNotification(context, task);
            if (notifyUnlocked && task.isCooldown24h && task.hasReminder) {
                NotificationReceiver.showCooldownReady(context, task);
            }
        }
        return !changed.isEmpty();
    }

    private static boolean rollOver(AppDatabase db, Task task, long now) {
        if (task.isDaily) return rollDailyPeriod(db, task, now);
        if (task.isCooldown24h && task.isCompleted
                && (now >= cooldownEnd(task) || task.lastCompletionTimestamp > now + FUTURE_TOLERANCE_MS)) {
            task.isCompleted = false;
            resetSubtasks(task);
            return true;
        }
        return false;
    }

    /** Momentul în care un task cooldown completat redevine disponibil. */
    public static long cooldownEnd(Task task) {
        return task.lastCompletionTimestamp + task.cooldownHours * 60L * 60L * 1000L;
    }

    private static void resetSubtasks(Task task) {
        if (task.subtasks != null) {
            for (Subtask s : task.subtasks) s.isCompleted = false;
        }
    }

    /**
     * Avansează perioada task-ului zilnic până la cea curentă, aplicând regulile de
     * streak. Folosit atât de verificarea periodică cât și de completare, ca o bifare
     * imediat după miezul perioadei (înainte să ruleze alarma de reset) să nu fie
     * înregistrată pe perioada veche.
     *
     * Dacă task-ul e îngheţat, perioadele ratate se salvează ca StreakFreeze în loc să
     * rupă seria — astfel recalculul din istoric ajunge la același rezultat.
     */
    private static boolean rollDailyPeriod(AppDatabase db, Task task, long now) {
        boolean hadPeriodStart = task.periodStart != 0;
        Periods.ensurePeriodStart(task, now);
        boolean changed = !hadPeriodStart;

        if (task.periodStart > now + FUTURE_TOLERANCE_MS) {
            // Ceasul a fost o vreme în viitor: altfel task-ul ar rămâne blocat până atunci
            alignToSchedule(db, task, now);
            changed = true;
        }

        long next = Periods.nextPeriodStart(task, task.periodStart);
        while (now >= next) {
            boolean completedInClosingPeriod = task.isCompleted;
            task.isCompleted = false;
            // Și bifele parțiale: o perioadă nouă pornește cu toți pașii nefăcuți
            resetSubtasks(task);
            long closingDay = Periods.dayKey(task.periodStart);
            if (!completedInClosingPeriod && db.taskDao().countHistory(task.id, closingDay) == 0) {
                // Îngheţul acoperă doar perioade încă deschise când a fost activat,
                // ca să nu salveze retroactiv zile deja pierdute.
                if (task.isFrozen && next > task.frozenSince) {
                    db.taskDao().insertFreeze(new StreakFreeze(task.id, closingDay));
                } else if (db.taskDao().countFreeze(task.id, closingDay) == 0) {
                    // Perioadă închisă fără completare și fără îngheţ -> streak pierdut.
                    // Verificăm în DB, nu doar flagul: ziua poate fi deja acoperită de un
                    // îngheţ salvat la dezgheţare sau adus dintr-un backup.
                    task.currentStreak = 0;
                }
            }
            task.periodStart = next;
            next = Periods.nextPeriodStart(task, task.periodStart);
            changed = true;
        }
        return changed;
    }

    /**
     * Îngheață / dezgheață seria unui task zilnic. Cât timp e îngheţat, zilele ratate
     * nu rup lanțul și reminderele sunt oprite; bifările cresc seria ca de obicei.
     */
    public static Task setFrozen(Context context, Task seen, boolean frozen) {
        AppDatabase db = AppDatabase.getInstance(context);
        // mutate() închide perioadele expirate cu starea de ÎNAINTE de schimbare: înghețarea
        // nu salvează retroactiv zile deja pierdute, iar dezghețarea nu pierde zilele
        // acoperite cât timp îngheţul era activ.
        return mutate(context, seen.id, (task, now) -> {
            if (!task.isDaily || task.isFrozen == frozen) return;

            // Dezghețarea nu retrage protecția perioadei în care s-a activat îngheţul:
            // altfel un îngheţ pornit și oprit în aceeași zi n-ar salva nimic, iar ziua
            // s-ar pierde la următoarea închidere de perioadă.
            // Condiția periodStart <= frozenSince distinge cele două cazuri:
            //  - îngheţ pornit în perioada curentă  -> ziua a fost protejată intenționat;
            //  - perioadă începută deja sub îngheţ  -> dezghețarea înseamnă "reiau azi",
            //    deci ziua se bifează normal, fără zi gratis.
            if (!frozen && !task.isCompleted
                    && task.frozenSince > 0 && task.periodStart <= task.frozenSince) {
                db.taskDao().insertFreeze(new StreakFreeze(task.id, Periods.dayKey(task.periodStart)));
            }

            task.isFrozen = frozen;
            task.frozenSince = frozen ? now : 0;
        });
    }

    /**
     * Resetează seria: completările dinaintea perioadei curente nu mai intră în streak.
     * Istoricul și heatmap-ul rămân neatinse — se mută doar punctul de start al lanțului.
     * Dacă perioada curentă e deja bifată, seria repornește de la 1 (nu de la 0), ca
     * valoarea afișată să fie aceeași și după un recalcul din istoric.
     *
     * @param alsoResetBest true = recordul all-time repornește și el de la seria nouă.
     */
    public static Task resetStreak(Context context, Task seen, boolean alsoResetBest) {
        AppDatabase db = AppDatabase.getInstance(context);
        return mutate(context, seen.id, (task, now) -> {
            task.streakResetAt = Periods.dayKey(task.isDaily ? task.periodStart : now);

            // Înghețurile de dinainte de reset nu mai pot lega nimic
            db.taskDao().deleteFreezesBefore(task.id, task.streakResetAt);

            int previousBest = task.bestStreak;
            applyStreaksFromHistory(db, task, now);
            if (alsoResetBest) task.bestStreak = task.currentStreak;
            else task.bestStreak = Math.max(previousBest, task.bestStreak);
        });
    }

    /**
     * Restaurează streak-ul: marchează ziua care a rupt lanțul ca fiind completată, apoi
     * recalculează seria din istoric, deci revine întreagă, nu doar +1.
     */
    public static Task restoreStreak(Context context, Task seen) {
        AppDatabase db = AppDatabase.getInstance(context);
        return mutate(context, seen.id, (task, now) -> {
            long missingDay = restorableDayKey(task,
                    db.taskDao().getHistoryForTask(task.id),
                    db.taskDao().getFreezesForTask(task.id), now);
            if (missingDay == 0) return; // lanțul e deja întreg
            db.taskDao().insertHistory(new TaskHistory(task.id, task.title, missingDay));
            applyStreaksFromHistory(db, task, now);
        });
    }

    /**
     * Marchează task-ul ca terminat. Incrementează streak-ul o singură dată per perioadă
     * (indexul unic pe istoric garantează asta chiar și la bifare-debifare repetată).
     */
    public static Task completeTask(Context context, Task seen) {
        return setCompleted(context, seen.id, true);
    }

    /**
     * Debifează task-ul. Decrementează streak-ul doar dacă exista o completare
     * înregistrată pentru perioada curentă (altfel debifarea după un reset ar fura un streak).
     */
    public static Task uncompleteTask(Context context, Task seen) {
        return setCompleted(context, seen.id, false);
    }

    /** Inversează starea pe care o VEDE utilizatorul, nu pe cea la care a ajuns între timp DB-ul. */
    public static Task toggleTask(Context context, Task seen) {
        return setCompleted(context, seen.id, !seen.isCompleted);
    }

    private static Task setCompleted(Context context, int taskId, boolean completed) {
        AppDatabase db = AppDatabase.getInstance(context);
        Task result = mutate(context, taskId, (task, now) -> {
            if (task.isCompleted == completed) return;
            if (completed) {
                markCompleted(db, task, now);
            } else {
                markUncompleted(db, task);
                resetSubtasks(task);
            }
        });
        if (completed) NotificationReceiver.dismiss(context, taskId);
        return result;
    }

    /**
     * Bifează / debifează un singur subtask. Ultimul bifat completează task-ul; debifarea
     * unuia redeschide task-ul fără să le piardă pe celelalte.
     */
    public static Task setSubtaskCompleted(Context context, int taskId, int index, boolean completed) {
        AppDatabase db = AppDatabase.getInstance(context);
        Task result = mutate(context, taskId, (task, now) -> {
            if (task.subtasks == null || index < 0 || index >= task.subtasks.size()) return;
            task.subtasks.get(index).isCompleted = completed;

            boolean allDone = true;
            for (Subtask s : task.subtasks) allDone &= s.isCompleted;

            if (allDone && !task.isCompleted) markCompleted(db, task, now);
            else if (!allDone && task.isCompleted) markUncompleted(db, task);
        });
        if (result != null && result.isCompleted) NotificationReceiver.dismiss(context, taskId);
        return result;
    }

    private static void markCompleted(AppDatabase db, Task task, long now) {
        task.isCompleted = true;
        task.lastCompletionTimestamp = now;
        if (task.subtasks != null) {
            for (Subtask s : task.subtasks) s.isCompleted = true;
        }

        if (task.isDaily || task.isCooldown24h) {
            long key = Periods.historyKey(task, now);
            long rowId = db.taskDao().insertHistory(new TaskHistory(task.id, task.title, key));
            task.lastCompletionKey = task.isDaily ? 0 : key;
            task.sameDayRepeat = !task.isDaily && rowId == -1;
            task.previousBestStreak = null;
            if (rowId != -1) {
                // Perioada nu era încă înregistrată -> streak crește
                task.previousBestStreak = task.bestStreak;
                task.currentStreak++;
                if (task.currentStreak > task.bestStreak) task.bestStreak = task.currentStreak;
            }
        }
    }

    private static void markUncompleted(AppDatabase db, Task task) {
        if (task.isDaily || (task.isCooldown24h && !task.sameDayRepeat)) {
            // Cheia perioadei în care s-a făcut completarea
            long key = !task.isDaily && task.lastCompletionKey > 0
                    ? task.lastCompletionKey
                    : Periods.historyKey(task, task.lastCompletionTimestamp);
            int deleted = db.taskDao().deleteHistory(task.id, key);
            if (deleted > 0 && task.currentStreak > 0) {
                task.currentStreak--;
                // O bifă pusă din greșeală nu are voie să lase în urmă un record nemeritat
                if (task.previousBestStreak != null) {
                    task.bestStreak = Math.max(task.previousBestStreak, task.currentStreak);
                }
            }
        }
        task.previousBestStreak = null;
        task.lastCompletionKey = 0;
        task.sameDayRepeat = false;
        task.isCompleted = false;
    }

    // --- CREARE / EDITARE / ȘTERGERE ---

    public static void createTask(Context context, Task task) {
        DayKeyZone.sync(context);
        AppDatabase db = AppDatabase.getInstance(context);
        db.runInTransaction(() -> {
            task.orderIndex = db.taskDao().nextOrderIndex();
            Periods.ensurePeriodStart(task, System.currentTimeMillis());
            task.id = (int) db.taskDao().insert(task);
        });
        scheduleTaskNotification(context, task);
    }

    /**
     * Salvează câmpurile din dialogul de editare. Starea (bifă, serie, perioadă) se ia din DB,
     * nu din {@code edited}, care poate fi deschis de mult.
     */
    public static Task editTask(Context context, Task edited) {
        AppDatabase db = AppDatabase.getInstance(context);
        return mutate(context, edited.id, (task, now) -> {
            boolean wasStreakTask = task.isDaily || task.isCooldown24h;
            boolean wasDaily = task.isDaily;
            boolean typeChanged = task.isDaily != edited.isDaily
                    || task.isCooldown24h != edited.isCooldown24h;
            boolean scheduleChanged = typeChanged || (edited.isDaily
                    && (task.resetHour != edited.resetHour || task.resetMinute != edited.resetMinute
                    || task.repeatDays != edited.repeatDays
                    || task.daysOfWeekMask != edited.daysOfWeekMask));

            if (task.reminderHour != edited.reminderHour || task.reminderMinute != edited.reminderMinute) {
                // Reminderul de la ora veche nu mai interesează, chiar dacă întârzie
                forgetReminder(context, task.id);
            }

            task.title = edited.title;
            task.isDaily = edited.isDaily;
            task.isCooldown24h = edited.isCooldown24h;
            task.resetHour = edited.resetHour;
            task.resetMinute = edited.resetMinute;
            task.repeatDays = edited.repeatDays;
            task.daysOfWeekMask = edited.daysOfWeekMask;
            task.cooldownHours = edited.cooldownHours;
            task.hasReminder = edited.hasReminder;
            task.reminderHour = edited.reminderHour;
            task.reminderMinute = edited.reminderMinute;
            task.subtasks = mergeSubtasks(task.subtasks, edited.subtasks);

            if (!task.isDaily) {
                // Doar task-urile zilnice se pot dezgheța din UI; un îngheţ rămas aici ar opri
                // reminderele pentru totdeauna.
                task.isFrozen = false;
                task.frozenSince = 0;
            }

            if (!scheduleChanged) return;
            if (wasDaily && task.isDaily && task.daysOfWeekMask == 0 && task.repeatDays > 1) {
                // La N zile, ziua de start e ancora ciclului: mutată pe azi, ar șterge o bifă
                // încă valabilă și ar scoate istoricul din ritm. Schimbăm doar ora.
                task.periodStart = Periods.resetPointOn(task, task.periodStart);
                rollDailyPeriod(db, task, now);
            } else if (task.isDaily) {
                long start = Periods.currentPeriodStart(task, now);
                if (!wasStreakTask && task.isCompleted && task.lastCompletionTimestamp >= start) {
                    // "O singură dată" nu scrie istoric; păstrăm bifa de azi la conversie
                    db.taskDao().insertHistory(new TaskHistory(task.id, task.title, Periods.dayKey(start)));
                }
                alignToSchedule(db, task, now);
            }
            if (task.isDaily || task.isCooldown24h) {
                // Istoricul a fost scris pe vechiul ritm: recalculăm seria acum, ca valoarea
                // afișată să corespundă noului program de la bun început, nu să se
                // prăbușească mai târziu fără explicație.
                applyStreaksFromHistory(db, task, now);
            }
        });
    }

    /** Lista editată, cu bifele actuale din DB pentru subtask-urile păstrate (după titlu). */
    private static List<Subtask> mergeSubtasks(List<Subtask> current, List<Subtask> edited) {
        List<Subtask> remaining = current == null ? new ArrayList<>() : new ArrayList<>(current);
        List<Subtask> merged = new ArrayList<>();
        if (edited == null) return merged;
        for (Subtask e : edited) {
            Subtask subtask = new Subtask(e.title);
            for (int i = 0; i < remaining.size(); i++) {
                if (Objects.equals(e.title, remaining.get(i).title)) {
                    subtask.isCompleted = remaining.remove(i).isCompleted;
                    break;
                }
            }
            merged.add(subtask);
        }
        return merged;
    }

    /**
     * Mută task-ul zilnic pe perioada curentă a programului său. Bifa rămâne doar dacă
     * istoricul are completare pentru perioada respectivă — altfel cele două s-ar contrazice.
     */
    private static void alignToSchedule(AppDatabase db, Task task, long now) {
        task.periodStart = Periods.currentPeriodStart(task, now);
        boolean done = db.taskDao().countHistory(task.id, Periods.dayKey(task.periodStart)) > 0;
        if (done != task.isCompleted && task.subtasks != null) {
            for (Subtask s : task.subtasks) s.isCompleted = done;
        }
        task.isCompleted = done;
        task.sameDayRepeat = false;
    }

    /** Șterge task-ul; istoricul lui rămâne în statistici. */
    public static void deleteTask(Context context, Task task) {
        AppDatabase db = AppDatabase.getInstance(context);
        db.runInTransaction(() -> {
            db.taskDao().deleteFreezesForTask(task.id);
            db.taskDao().delete(task);
        });
        task.hasReminder = false;
        scheduleTaskNotification(context, task); // anulează alarma
        NotificationReceiver.dismiss(context, task.id);
    }

    /**
     * Ziua pe care butonul "Restaurează Streak-ul" trebuie să o completeze: prima zi
     * programată neacoperită, mergând înapoi din perioada curentă.
     *
     * Zilele îngheţate leagă deja lanțul, deci nu ele l-au rupt — le sărim. Altfel
     * restaurarea s-ar consuma pe o zi deja acoperită, gaura reală ar rămâne deschisă
     * și seria nu s-ar mai reconecta niciodată.
     *
     * Peste zilele completate NU trecem: dacă prima zi neîngheţată din urmă e bifată,
     * lanțul e întreg și nu există nimic de restaurat (asta ține restaurarea la o
     * singură zi de grație, nu la reconstruirea întregului istoric).
     *
     * @return cheia zilei de completat, sau 0 dacă nu e nimic de restaurat.
     */
    public static long restorableDayKey(Task task, List<TaskHistory> history,
                                        List<StreakFreeze> freezes, long now) {
        Set<Long> doneDays = new HashSet<>();
        if (history != null) {
            for (TaskHistory h : history) doneDays.add(h.dateTimestamp);
        }

        long cutoff = task.streakResetAt > 0 ? Periods.dayKey(task.streakResetAt) : Long.MIN_VALUE;

        if (!task.isDaily) {
            // Cooldown: seria e numărul total de completări, deci ziua lipsă e pur și simplu ieri.
            // Scădem o zi calendaristică, nu 24h fixe — la trecerea la ora de vară/iarnă
            // ziua are 23 sau 25 de ore și cheia nu ar mai pica pe miezul nopții.
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(Periods.dayKey(now));
            cal.add(Calendar.DAY_OF_YEAR, -1);
            long yesterday = cal.getTimeInMillis();
            // O zi dinaintea resetării manuale n-ar intra în serie, deci n-are ce repara
            return (yesterday < cutoff || doneDays.contains(yesterday)) ? 0 : yesterday;
        }

        Set<Long> frozenDays = new HashSet<>();
        if (freezes != null) {
            for (StreakFreeze f : freezes) frozenDays.add(f.dayKey);
        }

        Periods.ensurePeriodStart(task, now);

        // Perioada curentă e încă deschisă — se bifează normal, nu se restaurează.
        long cursor = Periods.previousScheduledDayKey(task, Periods.dayKey(task.periodStart));

        // Fiecare pas consumă o zi îngheţată distinctă, deci bucla se oprește garantat.
        for (int i = 0; i <= frozenDays.size() && cursor >= cutoff; i++) {
            if (!frozenDays.contains(cursor)) {
                return doneDays.contains(cursor) ? 0 : cursor;
            }
            cursor = Periods.previousScheduledDayKey(task, cursor);
        }
        return 0;
    }

    /**
     * Recalculează streak-ul curent și cel mai bun streak din istoric.
     * Folosit la restaurarea din backup, la butonul "Restore Streak" și la resetare.
     * Întoarce {streakCurent, streakMaxim}.
     *
     * Zilele îngheţate leagă lanțul dar NU se numără — o serie înghețată își păstrează
     * valoarea, nu crește. Completările dinaintea lui {@code task.streakResetAt} sunt
     * ignorate (resetare manuală), dar rămân în istoric și în heatmap.
     *
     * Pentru task-uri cooldown păstrăm semantica existentă: streak-ul este numărul
     * total de completări (nu se pierde la pauze).
     */
    public static int[] recomputeStreaks(Task task, List<TaskHistory> historyAsc,
                                         List<StreakFreeze> freezes, long now) {
        // Reset manual: tot ce e mai vechi decât ziua resetării nu mai intră în lanț
        long cutoff = task.streakResetAt > 0 ? Periods.dayKey(task.streakResetAt) : Long.MIN_VALUE;

        Set<Long> keys = new HashSet<>();
        if (historyAsc != null) {
            for (TaskHistory h : historyAsc) {
                if (h.dateTimestamp >= cutoff) keys.add(h.dateTimestamp);
            }
        }

        if (task.isCooldown24h && !task.isDaily) {
            int n = keys.size();
            return new int[]{n, n};
        }

        if (keys.isEmpty()) {
            return new int[]{0, 0};
        }

        Set<Long> frozen = new HashSet<>();
        if (freezes != null) {
            for (StreakFreeze f : freezes) {
                if (f.dayKey >= cutoff) frozen.add(f.dayKey);
            }
        }
        // Lanțul = zile completate + zile acoperite de îngheţ
        Set<Long> chain = new HashSet<>(keys);
        chain.addAll(frozen);

        Periods.ensurePeriodStart(task, now);
        long currentKey = Periods.dayKey(task.periodStart);

        // Streak curent: pornim de la perioada curentă; dacă azi nu e încă bifat,
        // streak-ul rămâne viu dacă perioada anterioară e completată sau înghețată.
        int current = 0;
        long cursor = currentKey;
        if (!chain.contains(cursor)) {
            cursor = Periods.previousScheduledDayKey(task, cursor);
        }
        while (cursor >= cutoff && chain.contains(cursor)) {
            if (keys.contains(cursor)) current++;
            cursor = Periods.previousScheduledDayKey(task, cursor);
        }

        // Cel mai bun streak: cea mai lungă secvență de zile programate consecutive
        int best = 0;
        Set<Long> visited = new HashSet<>();
        for (long key : chain) {
            if (visited.contains(key)) continue;
            // Ne întoarcem la începutul secvenței din care face parte ziua
            long start = key;
            while (chain.contains(Periods.previousScheduledDayKey(task, start))) {
                start = Periods.previousScheduledDayKey(task, start);
            }
            int run = 0;
            long c = start;
            while (chain.contains(c)) {
                visited.add(c);
                if (keys.contains(c)) run++;
                c = Periods.nextScheduledDayKey(task, c);
            }
            if (run > best) best = run;
        }

        return new int[]{current, Math.max(best, current)};
    }

    /** Recalculează seria din istoric și îngheţuri; recordul nu scade niciodată. */
    private static void applyStreaksFromHistory(AppDatabase db, Task task, long now) {
        int[] streaks = recomputeStreaks(task,
                db.taskDao().getHistoryForTask(task.id),
                db.taskDao().getFreezesForTask(task.id), now);
        task.currentStreak = streaks[0];
        task.bestStreak = Math.max(task.bestStreak, streaks[1]);
        task.previousBestStreak = null;
    }

    /**
     * Import complet: înlocuiește datele, reconstruiește seriile și aduce totul la zi.
     * Aruncă excepție dacă backupul e invalid, caz în care datele existente rămân neatinse.
     */
    public static void restoreBackup(Context context, BackupData backup) {
        AppDatabase db = AppDatabase.getInstance(context);
        List<Task> previous = db.taskDao().getAllTasks();
        db.runInTransaction(() -> {
            TaskRepository.importBackup(context, backup);
            recomputeAllFromHistory(context);
        });
        // Alarmele și notificările task-urilor înlocuite nu mai au la ce se referi
        for (Task old : previous) {
            old.hasReminder = false;
            scheduleTaskNotification(context, old);
            NotificationReceiver.dismiss(context, old.id);
        }
        checkAndResetTasks(context);
        rescheduleAllReminders(context);
    }

    /**
     * Rulat după importul unui backup: reconstruiește streak-urile din istoric, ca seria să
     * revină la valoarea reală, nu la 1. periodStart se păstrează: pentru "la N zile" e
     * singura ancoră a ciclului, iar fără ea cheile din istoric n-ar mai cădea pe ritm.
     */
    public static void recomputeAllFromHistory(Context context) {
        AppDatabase db = AppDatabase.getInstance(context);
        long now = System.currentTimeMillis();
        for (Task task : db.taskDao().getAllTasks()) {
            if (!(task.isDaily || task.isCooldown24h)) continue;
            if (task.periodStart > now + FUTURE_TOLERANCE_MS) task.periodStart = 0;
            Periods.ensurePeriodStart(task, now);
            applyStreaksFromHistory(db, task, now);
            db.taskDao().update(task);
        }
    }

    // --- NOTIFICĂRI ---

    private static SharedPreferences pendingReminders(Context context) {
        return context.getSharedPreferences("pending_reminders", Context.MODE_PRIVATE);
    }

    private static void forgetReminder(Context context, int taskId) {
        pendingReminders(context).edit().remove(String.valueOf(taskId)).apply();
    }

    /** Un reminder ajuns la termen mai are rost? Cel al unei perioade deja închise, nu. */
    static boolean isReminderDue(Task task, long scheduledAt, long now) {
        return scheduledAt > 0 && scheduledAt <= now
                && task.hasReminder && !task.isCooldown24h && !task.isCompleted && !task.isFrozen
                && (!task.isDaily || scheduledAt >= task.periodStart);
    }

    /**
     * Programează (sau anulează) alarma de reminder pentru un task.
     *
     * Fără permisiunea de alarme exacte, Android poate întârzia alarma cu minute bune.
     * Reprogramarea ei în acest interval ar pierde reminderul, așa că ținem minte momentul
     * programat, iar dacă a trecut fără să fi sunat îl afișăm acum. Tot pe aici trece și
     * alarma propriu-zisă, deci un reminder apare o singură dată.
     */
    public static void scheduleTaskNotification(Context context, Task task) {
        long now = System.currentTimeMillis();
        String reminderKey = String.valueOf(task.id);
        if (isReminderDue(task, pendingReminders(context).getLong(reminderKey, 0), now)) {
            NotificationReceiver.showReminder(context, task);
        }

        AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        Intent intent = new Intent(context, NotificationReceiver.class);
        intent.putExtra(NotificationReceiver.EXTRA_TASK_ID, task.id);
        PendingIntent pendingIntent = PendingIntent.getBroadcast(context, task.id, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        long triggerTime = nextReminderTime(task, now);
        if (triggerTime == 0) {
            alarmManager.cancel(pendingIntent);
            forgetReminder(context, task.id);
            return;
        }
        pendingReminders(context).edit().putLong(reminderKey, triggerTime).apply();

        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerTime, pendingIntent);
            } else {
                // Fără permisiunea de alarme exacte: aproximativ, dar trece și prin Doze
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerTime, pendingIntent);
            }
        } catch (SecurityException e) {
            Log.w(TAG, "Could not schedule reminder", e);
        }
    }

    /**
     * Când trebuie să sune următorul reminder, sau 0 dacă nu e nimic de anunțat.
     *
     * Pentru task-uri zilnice există un reminder per perioadă (vezi Periods.reminderTime).
     * Un task deja bifat primește direct reminderul perioadei URMĂTOARE —
     * dacă am aștepta resetul ca să-l programăm, un reminder la ora resetului (sau la
     * câteva minute după) ar fi mereu ratat.
     */
    public static long nextReminderTime(Task task, long now) {
        // Serie înghețată = pauză: nu mai insistăm cu remindere
        if (!task.hasReminder || task.isFrozen) return 0;

        if (task.isCooldown24h) {
            return task.isCompleted ? Math.max(now, cooldownEnd(task)) : 0;
        }
        if (!task.isDaily) {
            return task.isCompleted ? 0
                    : Periods.firstTimeAtOrAfter(now + 1, task.reminderHour, task.reminderMinute);
        }

        Periods.ensurePeriodStart(task, now);
        long period = task.isCompleted
                ? Periods.nextPeriodStart(task, task.periodStart) : task.periodStart;
        long trigger = Periods.reminderTime(task, period);
        while (trigger <= now) {
            period = Periods.nextPeriodStart(task, period);
            trigger = Periods.reminderTime(task, period);
        }
        return trigger;
    }

    /** Reprogramează toate reminderele (după boot sau import). */
    public static void rescheduleAllReminders(Context context) {
        AppDatabase db = AppDatabase.getInstance(context);
        for (Task task : db.taskDao().getAllTasks()) {
            if (task.hasReminder) scheduleTaskNotification(context, task);
        }
    }

    // --- WIDGET ---

    public static void updateWidget(Context context) {
        try {
            AppWidgetManager appWidgetManager = AppWidgetManager.getInstance(context);
            ComponentName thisWidget = new ComponentName(context, TaskWidgetProvider.class);
            int[] appWidgetIds = appWidgetManager.getAppWidgetIds(thisWidget);

            // Invalidează cache-ul listei și o obligă să reîncarce elementele din DB
            appWidgetManager.notifyAppWidgetViewDataChanged(appWidgetIds, R.id.widgetListView);

            Intent intent = new Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE);
            intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, appWidgetIds);
            intent.setPackage(context.getPackageName());
            context.sendBroadcast(intent);
        } catch (Exception e) {
            Log.w(TAG, "Widget update failed", e);
        }
    }
}
