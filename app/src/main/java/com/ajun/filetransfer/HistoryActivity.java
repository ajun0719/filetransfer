package com.ajun.filetransfer;

import android.os.Bundle;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public class HistoryActivity extends AppCompatActivity {

    private HistoryAdapter adapter;
    private TextView emptyView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_history);

        RecyclerView list = findViewById(R.id.rv_history);
        emptyView = findViewById(R.id.tv_no_history);

        adapter = new HistoryAdapter();
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(adapter);

        findViewById(R.id.iv_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_clear_history).setOnClickListener(v -> confirmClear());

        load();
    }

    private void load() {
        adapter.submit(HistoryStore.all(this));
        emptyView.setVisibility(adapter.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void confirmClear() {
        if (adapter.isEmpty()) {
            Toast.makeText(this, "暂无记录", Toast.LENGTH_SHORT).show();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("清空传输历史？")
                .setMessage("只会删除记录列表，已接收的文件不会被删除。")
                .setPositiveButton("清空", (dialog, which) -> {
                    HistoryStore.clear(this);
                    load();
                    Toast.makeText(this, "已清空", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
