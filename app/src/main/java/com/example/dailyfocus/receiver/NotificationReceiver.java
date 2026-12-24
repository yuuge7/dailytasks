package com.example.dailyfocus.receiver;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import com.example.dailyfocus.MainActivity;
import com.example.dailyfocus.R;
import com.example.dailyfocus.data.AppDatabase;
import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskRepository;
import com.example.dailyfocus.utils.TaskHelper;

public class NotificationReceiver extends BroadcastReceiver {

    public static final String CHANNEL_ID = "daily_focus_reminders";
    public static final String EXTRA_TASK_ID = "extra_task_id";
    public static final String ACTION_COMPLETE_TASK = "com.example.dailyfocus.ACTION_COMPLETE_FROM_NOTIFICATION";

    @Override
    public void onReceive(Context context, Intent intent) {
        int taskId = intent.getIntExtra(EXTRA_TASK_ID, -1);
        if (taskId == -1) return;

        final PendingResult pendingResult = goAsync();
        final boolean isCompleteAction = ACTION_COMPLETE_TASK.equals(intent.getAction());

        TaskRepository.execute(() -> {
            try {
                if (isCompleteAction) {
                    // Butonul "Bifează" din notificare (închide și notificarea)
                    Task task = AppDatabase.getInstance(context).taskDao().getTaskById(taskId);
                    if (task != null) TaskHelper.completeTask(context, task);
                    else dismiss(context, taskId);
                } else {
                    // Întâi aducem perioadele la zi: la ora resetului task-ul poate părea încă
                    // bifat. Tot de aici se anunță și task-urile cooldown redevenite disponibile.
                    TaskHelper.checkAndResetTasks(context, true);
                    Task task = AppDatabase.getInstance(context).taskDao().getTaskById(taskId);
                    if (task == null) return;

                    // Afișează reminderul ajuns la termen și programează următoarea alarmă
                    TaskHelper.scheduleTaskNotification(context, task);
                }
                TaskHelper.updateWidget(context);
            } finally {
                pendingResult.finish();
            }
        });
    }

    /** Reamintește de un task nefăcut. */
    public static void showReminder(Context context, Task task) {
        show(context, task,
                context.getString(R.string.notif_reminder_title, task.title),
                context.getString(R.string.notif_reminder_body));
    }

    /** Anunță că un task cooldown poate fi făcut din nou. */
    public static void showCooldownReady(Context context, Task task) {
        show(context, task,
                context.getString(R.string.notif_cooldown_title, task.title),
                context.getString(R.string.notif_cooldown_body, task.cooldownHours));
    }

    /** Închide notificarea unui task bifat sau șters între timp. */
    public static void dismiss(Context context, int taskId) {
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        manager.cancel(taskId);
    }

    private static void show(Context context, Task task, String title, String body) {
        NotificationManager notificationManager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, context.getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_HIGH
            );
            notificationManager.createNotificationChannel(channel);
        }

        Intent appIntent = new Intent(context, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                context, task.id, appIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        // Buton "Bifează" direct din notificare, fără a deschide aplicația
        Intent completeIntent = new Intent(context, NotificationReceiver.class);
        completeIntent.setAction(ACTION_COMPLETE_TASK);
        completeIntent.putExtra(EXTRA_TASK_ID, task.id);
        PendingIntent completePending = PendingIntent.getBroadcast(
                context, task.id, completeIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        notificationManager.notify(task.id, new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .addAction(android.R.drawable.checkbox_on_background,
                        context.getString(R.string.notif_action_complete), completePending)
                .build());
    }
}
