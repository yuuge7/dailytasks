package com.example.dailyfocus.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;
import com.example.dailyfocus.MainActivity;
import com.example.dailyfocus.R;
import com.example.dailyfocus.WidgetConfirmActivity;
import com.example.dailyfocus.WidgetSubtaskActivity;
import com.example.dailyfocus.data.AppDatabase;
import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskRepository;
import com.example.dailyfocus.receiver.WidgetUpdateReceiver;
import com.example.dailyfocus.utils.TaskHelper;

public class TaskWidgetProvider extends AppWidgetProvider {

    public static final String ACTION_TOGGLE_TASK = "com.example.dailyfocus.ACTION_TOGGLE_TASK";
    public static final String EXTRA_TASK_ID = "com.example.dailyfocus.EXTRA_TASK_ID";

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        for (int appWidgetId : appWidgetIds) {
            RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_layout);

            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("EEEE, d MMMM", java.util.Locale.getDefault());
            String dateStr = sdf.format(new java.util.Date());
            dateStr = dateStr.substring(0, 1).toUpperCase(java.util.Locale.getDefault()) + dateStr.substring(1);
            views.setTextViewText(R.id.widgetDate, dateStr);

            Intent intent = new Intent(context, TaskWidgetService.class);
            views.setRemoteAdapter(R.id.widgetListView, intent);
            views.setEmptyView(R.id.widgetListView, R.id.empty_view);

            Intent appIntent = new Intent(context, MainActivity.class);
            PendingIntent appPendingIntent = PendingIntent.getActivity(context, 0, appIntent, PendingIntent.FLAG_IMMUTABLE);
            views.setOnClickPendingIntent(R.id.widgetTitle, appPendingIntent);
            views.setOnClickPendingIntent(R.id.widgetBtnAdd, appPendingIntent);

            Intent toggleIntent = new Intent(context, TaskWidgetProvider.class);
            toggleIntent.setAction(ACTION_TOGGLE_TASK);
            PendingIntent togglePendingIntent = PendingIntent.getBroadcast(context, 1, toggleIntent, PendingIntent.FLAG_MUTABLE);
            views.setPendingIntentTemplate(R.id.widgetListView, togglePendingIntent);

            appWidgetManager.updateAppWidget(appWidgetId, views);
        }
    }

    @Override
    public void onEnabled(Context context) {
        // Widget pus pe ecran înainte de prima deschidere a aplicației
        WidgetUpdateReceiver.scheduleNextAlarm(context);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);

        if (ACTION_TOGGLE_TASK.equals(intent.getAction())) {
            int taskId = intent.getIntExtra(EXTRA_TASK_ID, -1);
            if (taskId == -1) return;

            final PendingResult pendingResult = goAsync();
            TaskRepository.execute(() -> {
                try {
                    Task task = AppDatabase.getInstance(context).taskDao().getTaskById(taskId);
                    if (task == null) return;
                    boolean shownCompleted = task.isCompleted;
                    task = TaskHelper.loadCurrent(context, taskId);
                    if (task == null) return;
                    if (shownCompleted && !task.isCompleted) {
                        // Perioada s-a închis între timp: widget-ul arăta bifa veche. Doar îl
                        // împrospătăm, ca atingerea să nu bifeze din greșeală perioada nouă.
                        TaskHelper.updateWidget(context);
                        return;
                    }

                    if (task.isCompleted) {
                        // Task completat -> popup de confirmare pentru debifare
                        Intent confirmIntent = new Intent(context, WidgetConfirmActivity.class);
                        confirmIntent.putExtra("TASK_ID", task.id);
                        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                        context.startActivity(confirmIntent);
                    } else if (task.subtasks != null && !task.subtasks.isEmpty()) {
                        // Are subtask-uri -> popup-ul de subtask-uri
                        Intent subtaskIntent = new Intent(context, WidgetSubtaskActivity.class);
                        subtaskIntent.putExtra("TASK_ID", task.id);
                        subtaskIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                        context.startActivity(subtaskIntent);
                    } else {
                        // Task simplu -> bifează prin logica unică din TaskHelper
                        TaskHelper.completeTask(context, task);
                        TaskHelper.updateWidget(context);
                    }
                } finally {
                    pendingResult.finish();
                }
            });
        }
    }
}
