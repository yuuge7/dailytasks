package com.example.dailyfocus.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskHistory;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Matematica de perioade, serii și remindere, cu dată și fus fixe. */
public class PeriodsTest {

    private TimeZone originalZone;

    @Before
    public void setUp() {
        originalZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Bucharest"));
    }

    @After
    public void tearDown() {
        TimeZone.setDefault(originalZone);
    }

    private static long at(int year, int month, int day, int hour, int minute) {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.set(year, month - 1, day, hour, minute);
        return cal.getTimeInMillis();
    }

    private static Task daily(int resetHour, int reminderHour, int reminderMinute) {
        Task t = new Task("t", true, resetHour, 0, false);
        t.hasReminder = true;
        t.reminderHour = reminderHour;
        t.reminderMinute = reminderMinute;
        return t;
    }

    @Test
    public void resetHourSurvivesSpringForward() {
        // 28 martie 2027: 03:00 -> 04:00, deci resetul de la 03:30 nu există în ziua aceea
        Task t = new Task("t", true, 3, 30, false);
        long p = at(2027, 3, 27, 3, 30);
        p = Periods.nextPeriodStart(t, p);
        p = Periods.nextPeriodStart(t, p);
        assertEquals(at(2027, 3, 29, 3, 30), p);
    }

    @Test
    public void reminderAtResetTimeStillFiresWhenAlreadyCompleted() {
        Task t = daily(8, 8, 0);
        t.periodStart = at(2026, 12, 24, 8, 0);
        t.isCompleted = true;
        assertEquals(at(2026, 12, 25, 8, 0), TaskHelper.nextReminderTime(t, at(2026, 12, 24, 12, 0)));
    }

    @Test
    public void reminderBeforeResetBelongsToTheOpenPeriod() {
        Task t = daily(10, 9, 0);
        t.periodStart = at(2026, 12, 24, 10, 0);
        long now = at(2026, 12, 24, 12, 0);
        assertEquals(at(2026, 12, 25, 9, 0), TaskHelper.nextReminderTime(t, now));
        t.isCompleted = true;
        assertEquals(at(2026, 12, 26, 9, 0), TaskHelper.nextReminderTime(t, now));
    }

    @Test
    public void everyNDaysRemindsOncePerPeriod() {
        Task t = daily(0, 20, 0);
        t.repeatDays = 3;
        t.periodStart = at(2026, 12, 24, 0, 0);
        assertEquals(at(2026, 12, 24, 20, 0), TaskHelper.nextReminderTime(t, at(2026, 12, 24, 10, 0)));
        assertEquals(at(2026, 12, 27, 20, 0), TaskHelper.nextReminderTime(t, at(2026, 12, 24, 20, 0)));
    }

    @Test
    public void weekdayReminderSkipsInactiveDays() {
        Task t = daily(0, 20, 0);
        t.daysOfWeekMask = 0b0010101; // Lu Mi Vi
        t.periodStart = at(2026, 12, 25, 0, 0); // vineri
        t.isCompleted = true;
        assertEquals(at(2026, 12, 28, 20, 0), TaskHelper.nextReminderTime(t, at(2026, 12, 25, 9, 0)));
    }

    @Test
    public void weekdayReminderBeforeResetStaysOnSelectedDays() {
        Task t = daily(9, 8, 0);
        t.daysOfWeekMask = 0b0010101; // Lu Mi Vi
        t.periodStart = at(2026, 12, 21, 9, 0); // luni
        // Nu marți: ultima strigare înainte să se închidă perioada, miercuri dimineață
        assertEquals(at(2026, 12, 23, 8, 0), TaskHelper.nextReminderTime(t, at(2026, 12, 21, 10, 0)));
        assertEquals(at(2026, 12, 25, 8, 0), TaskHelper.nextReminderTime(t, at(2026, 12, 23, 8, 0)));
    }

    @Test
    public void overdueReminderCountsOnlyInItsOwnPeriod() {
        Task t = daily(0, 20, 0);
        t.periodStart = at(2026, 12, 24, 0, 0);
        long due = at(2026, 12, 24, 20, 0);
        assertFalse(TaskHelper.isReminderDue(t, due, due - 1));
        assertTrue(TaskHelper.isReminderDue(t, due, due + 5 * 60 * 1000));
        assertFalse(TaskHelper.isReminderDue(t, at(2026, 12, 23, 20, 0), due));
        t.isCompleted = true;
        assertFalse(TaskHelper.isReminderDue(t, due, due + 1));
    }

    @Test
    public void silentWhenNothingToAnnounce() {
        long now = at(2026, 12, 24, 12, 0);
        Task frozen = daily(0, 20, 0);
        frozen.isFrozen = true;
        assertEquals(0, TaskHelper.nextReminderTime(frozen, now));

        Task once = new Task("o", false, 0, 0, false);
        once.hasReminder = true;
        assertEquals(at(2026, 12, 24, 20, 0), TaskHelper.nextReminderTime(once, now));
        once.isCompleted = true;
        assertEquals(0, TaskHelper.nextReminderTime(once, now));
    }

    @Test
    public void overdueCooldownFiresImmediately() {
        Task t = new Task("c", false, 0, 0, true);
        t.hasReminder = true;
        t.cooldownHours = 2;
        t.isCompleted = true;
        t.lastCompletionTimestamp = at(2026, 12, 24, 8, 0);
        assertEquals(at(2026, 12, 24, 10, 0), TaskHelper.nextReminderTime(t, at(2026, 12, 24, 9, 0)));
        long late = at(2026, 12, 24, 15, 0);
        assertEquals(late, TaskHelper.nextReminderTime(t, late));
    }

    @Test
    public void restDaysAreNotScheduled() {
        Task weekdays = new Task("w", true, 0, 0, false);
        weekdays.daysOfWeekMask = 0b0010101;
        assertTrue(Periods.isScheduledOn(weekdays, at(2026, 12, 25, 0, 0)));
        assertFalse(Periods.isScheduledOn(weekdays, at(2026, 12, 24, 0, 0)));

        Task everyThree = new Task("n", true, 0, 0, false);
        everyThree.repeatDays = 3;
        everyThree.periodStart = at(2026, 12, 24, 0, 0);
        assertTrue(Periods.isScheduledOn(everyThree, at(2026, 12, 21, 0, 0)));
        assertFalse(Periods.isScheduledOn(everyThree, at(2026, 12, 22, 0, 0)));
    }

    @Test
    public void streakCountsAcrossDstChange() {
        Task t = new Task("t", true, 0, 0, false);
        t.periodStart = at(2027, 3, 30, 0, 0);
        List<TaskHistory> history = new ArrayList<>();
        for (int day = 26; day <= 30; day++) history.add(new TaskHistory(1, "t", at(2027, 3, day, 0, 0)));
        int[] streaks = TaskHelper.recomputeStreaks(t, history, null, at(2027, 3, 30, 12, 0));
        assertEquals(5, streaks[0]);
        assertEquals(5, streaks[1]);
    }

    @Test
    public void rebasedKeysAreLocalMidnightsOfTheSameDate() {
        long bucharest = at(2026, 12, 24, 0, 0);
        TimeZone from = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"));
        assertEquals(at(2026, 12, 24, 0, 0), DayKeyZone.rebaseDayKey(bucharest, from));

        // Fus sursă necunoscut: cel mai apropiat miez de noapte
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        assertEquals(at(2026, 12, 24, 0, 0), DayKeyZone.rebaseDayKey(bucharest, null));
    }
}
