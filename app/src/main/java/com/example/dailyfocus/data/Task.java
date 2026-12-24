package com.example.dailyfocus.data;

import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.PrimaryKey;
import java.util.ArrayList;
import java.util.List;

@Entity(tableName = "tasks")
public class Task {
    @PrimaryKey(autoGenerate = true)
    public int id;

    public String title;
    public boolean isCompleted;
    public boolean isDaily;
    public int resetHour;
    public int resetMinute;
    public boolean isCooldown24h;
    public long lastCompletionTimestamp;
    public int currentStreak;
    public boolean hasReminder;
    public int reminderHour;
    public int reminderMinute;

    @ColumnInfo(defaultValue = "24")
    public int cooldownHours = 24;

    @ColumnInfo(defaultValue = "1")
    public int repeatDays = 1;

    // Câmp pentru reordonare (Drag & Drop)
    @ColumnInfo(defaultValue = "0")
    public int orderIndex = 0;

    @ColumnInfo(defaultValue = "[]")
    public List<Subtask> subtasks;

    // Cea mai lungă serie atinsă vreodată
    @ColumnInfo(defaultValue = "0")
    public int bestStreak = 0;

    // Zile active pentru task-uri zilnice: bit 0 = Luni ... bit 6 = Duminică.
    // 0 = dezactivat (se folosește repeatDays).
    @ColumnInfo(defaultValue = "0")
    public int daysOfWeekMask = 0;

    // Începutul perioadei curente (momentul ultimului reset) pentru task-uri zilnice.
    // 0 = neinițializat; se calculează la prima verificare.
    @ColumnInfo(defaultValue = "0")
    public long periodStart = 0;

    // Serie înghețată: perioadele ratate cât timp e activ nu rup lanțul (vezi StreakFreeze).
    @ColumnInfo(defaultValue = "0")
    public boolean isFrozen = false;

    // Momentul în care s-a activat înghețarea; perioadele închise înainte nu sunt protejate.
    @ColumnInfo(defaultValue = "0")
    public long frozenSince = 0;

    // Ziua ultimei resetări manuale a seriei; istoricul dinaintea ei nu mai intră în streak.
    @ColumnInfo(defaultValue = "0")
    public long streakResetAt = 0;

    // Doar cooldown: ultima completare a căzut într-o zi deja înregistrată în istoric,
    // deci debifarea ei nu are voie să șteargă rândul completării anterioare.
    @ColumnInfo(defaultValue = "0")
    public boolean sameDayRepeat = false;

    // Doar cooldown: cheia din istoric a ultimei completări. Nu se poate reface din
    // lastCompletionTimestamp: în alt fus orar, același moment cade în altă zi.
    @ColumnInfo(defaultValue = "0")
    public long lastCompletionKey = 0;

    // Recordul de dinaintea ultimei completări, ca debifarea să-l poată pune la loc.
    // null = necunoscut (nimic de anulat).
    public Integer previousBestStreak;

    public Task(String title, boolean isDaily, int resetHour, int resetMinute, boolean isCooldown24h) {
        this.title = title;
        this.isDaily = isDaily;
        this.resetHour = resetHour;
        this.resetMinute = resetMinute;
        this.isCooldown24h = isCooldown24h;
        this.isCompleted = false;
        this.lastCompletionTimestamp = 0;
        this.currentStreak = 0;
        this.hasReminder = false;
        this.reminderHour = 20;
        this.reminderMinute = 0;
        this.cooldownHours = 24;
        this.orderIndex = 0;
        this.bestStreak = 0;
        this.daysOfWeekMask = 0;
        this.periodStart = 0;
        this.isFrozen = false;
        this.frozenSince = 0;
        this.streakResetAt = 0;
        this.sameDayRepeat = false;

        // Inițializăm lista goală ca să nu luăm eroare de NullPointerException
        this.subtasks = new ArrayList<>();
    }
}
