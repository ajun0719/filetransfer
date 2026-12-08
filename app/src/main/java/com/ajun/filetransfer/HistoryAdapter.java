package com.ajun.filetransfer;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

/** 传输历史列表，按日期分组。 */
public class HistoryAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_ITEM = 1;

    private final List<Object> rows = new ArrayList<>();

    public void submit(List<HistoryStore.Record> records) {
        rows.clear();
        String lastDay = null;
        if (records != null) {
            for (HistoryStore.Record r : records) {
                String day = HistoryStore.dayLabel(r.time);
                if (!day.equals(lastDay)) {
                    rows.add(day);
                    lastDay = day;
                }
                rows.add(r);
            }
        }
        notifyDataSetChanged();
    }

    public boolean isEmpty() {
        return rows.isEmpty();
    }

    @Override
    public int getItemViewType(int position) {
        return rows.get(position) instanceof String ? TYPE_HEADER : TYPE_ITEM;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        if (viewType == TYPE_HEADER) {
            View view = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_history_header, parent, false);
            return new HeaderHolder(view);
        }
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_history, parent, false);
        return new ItemHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        Object row = rows.get(position);
        if (holder instanceof HeaderHolder) {
            ((HeaderHolder) holder).text.setText(String.valueOf(row));
            return;
        }
        HistoryStore.Record record = (HistoryStore.Record) row;
        ItemHolder h = (ItemHolder) holder;
        h.glyph.setText(MimeTypes.glyph(record.name));
        h.name.setText(record.name);
        String action = record.direction == HistoryStore.IN ? "接收" : "发送";
        String peer = record.peer == null || record.peer.isEmpty() ? "" : " · " + record.peer;
        h.meta.setText(action + " · " + NetUtils.size(record.size) + peer);
        h.time.setText(HistoryStore.timeLabel(record.time));
    }

    @Override
    public int getItemCount() {
        return rows.size();
    }

    static class HeaderHolder extends RecyclerView.ViewHolder {
        final TextView text;

        HeaderHolder(@NonNull View itemView) {
            super(itemView);
            text = (TextView) itemView;
        }
    }

    static class ItemHolder extends RecyclerView.ViewHolder {
        final TextView glyph;
        final TextView name;
        final TextView meta;
        final TextView time;

        ItemHolder(@NonNull View itemView) {
            super(itemView);
            glyph = itemView.findViewById(R.id.tv_history_glyph);
            name = itemView.findViewById(R.id.tv_history_name);
            meta = itemView.findViewById(R.id.tv_history_meta);
            time = itemView.findViewById(R.id.tv_history_time);
        }
    }
}
