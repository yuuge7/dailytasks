package com.example.dailyfocus;

import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.example.dailyfocus.data.AppDatabase;
import com.example.dailyfocus.data.Task;
import com.example.dailyfocus.data.TaskRepository;
import com.example.dailyfocus.utils.TaskHelper;
import java.util.ArrayList;
import java.util.List;

public class ReorderActivity extends AppCompatActivity {

    private AppDatabase db;
    private final List<Task> tasks = new ArrayList<>();
    private ReorderAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_reorder);
        setTitle(R.string.reorder_title);
        SystemBars.padContent(this);

        db = AppDatabase.getInstance(this);

        RecyclerView recyclerView = findViewById(R.id.recyclerViewReorder);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));

        adapter = new ReorderAdapter();
        recyclerView.setAdapter(adapter);

        TaskRepository.query(() -> db.taskDao().getAllTasksForReordering(), loaded -> {
            tasks.clear();
            tasks.addAll(loaded);
            adapter.notifyDataSetChanged();
        });

        ItemTouchHelper.SimpleCallback itemTouchHelperCallback = new ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0) {
            @Override
            public boolean onMove(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder, @NonNull RecyclerView.ViewHolder target) {
                int fromPosition = viewHolder.getAdapterPosition();
                int toPosition = target.getAdapterPosition();
                if (fromPosition == RecyclerView.NO_POSITION || toPosition == RecyclerView.NO_POSITION) return false;

                Task item = tasks.remove(fromPosition);
                tasks.add(toPosition, item);
                adapter.notifyItemMoved(fromPosition, toPosition);
                return true;
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) { }

            @Override
            public void clearView(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder) {
                super.clearView(recyclerView, viewHolder);
                // Când lăsăm task-ul, salvăm imediat noua ordine
                final List<Task> snapshot = new ArrayList<>(tasks);
                TaskRepository.executeThen(() -> db.runInTransaction(() -> {
                    for (int i = 0; i < snapshot.size(); i++) {
                        db.taskDao().updateOrder(snapshot.get(i).id, i);
                    }
                }), () -> TaskHelper.updateWidget(ReorderActivity.this));
            }
        };

        new ItemTouchHelper(itemTouchHelperCallback).attachToRecyclerView(recyclerView);

        findViewById(R.id.btnSaveOrder).setOnClickListener(v -> finish());
    }

    // Mini-adaptor vizual pentru ecranul de reordonare (arată doar numele)
    private class ReorderAdapter extends RecyclerView.Adapter<ReorderAdapter.ViewHolder> {
        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            TextView textView = new TextView(parent.getContext());
            textView.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            textView.setPadding(32, 32, 32, 32);
            textView.setTextSize(18);
            textView.setBackgroundResource(android.R.drawable.list_selector_background);
            return new ViewHolder(textView);
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            holder.textView.setText(getString(R.string.reorder_row, tasks.get(position).title));
        }

        @Override
        public int getItemCount() {
            return tasks.size();
        }

        class ViewHolder extends RecyclerView.ViewHolder {
            TextView textView;
            ViewHolder(View itemView) {
                super(itemView);
                textView = (TextView) itemView;
            }
        }
    }
}
