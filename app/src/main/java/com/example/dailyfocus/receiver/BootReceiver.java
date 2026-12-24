package com.example.dailyfocus.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import com.example.dailyfocus.data.TaskRepository;
import com.example.dailyfocus.utils.TaskHelper;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Alarmele nu supraviețuiesc restartului telefonului sau actualizării aplicației, iar cele
 * programate pe ora veche sună greșit după schimbarea orei / fusului orar. Le reprogramăm
 * de fiecare dată, altfel reminderele mor până la prima deschidere a aplicației.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final Set<String> ACTIONS = new HashSet<>(Arrays.asList(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            // AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED (API 31)
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"));

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!ACTIONS.contains(intent.getAction())) return;

        final PendingResult pendingResult = goAsync();
        TaskRepository.execute(() -> {
            try {
                WidgetUpdateReceiver.scheduleNextAlarm(context);
                TaskHelper.checkAndResetTasks(context, true);
                TaskHelper.rescheduleAllReminders(context);
                TaskHelper.updateWidget(context);
            } finally {
                pendingResult.finish();
            }
        });
    }
}
