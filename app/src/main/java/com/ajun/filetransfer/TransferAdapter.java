package com.ajun.filetransfer;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 待接收 / 发送中的文件列表。 */
public class TransferAdapter extends RecyclerView.Adapter<TransferAdapter.Holder> {

    public static final int MODE_INBOX = 0;
    public static final int MODE_OUTBOX = 1;

    public interface Listener {
        void onAccept(TransferCenter.Transfer t);

        void onDecline(TransferCenter.Transfer t);

        void onClick(TransferCenter.Transfer t);
    }

    private final int mode;
    private final List<TransferCenter.Transfer> items = new ArrayList<>();
    private final Listener listener;
    private String knownSignature = "";

    public TransferAdapter(int mode, Listener listener) {
        this.mode = mode;
        this.listener = listener;
    }

    public void submit(List<TransferCenter.Transfer> transfers) {
        List<TransferCenter.Transfer> safe = transfers == null
                ? new ArrayList<>() : new ArrayList<>(transfers);
        StringBuilder signature = new StringBuilder();
        for (TransferCenter.Transfer t : safe) signature.append(t.id).append(',');
        String current = signature.toString();
        items.clear();
        items.addAll(safe);
        // 只有结构变化才整体重建，进度刷新做局部更新，避免列表闪烁
        if (!current.equals(knownSignature)) {
            knownSignature = current;
            notifyDataSetChanged();
        } else {
            for (int i = 0; i < items.size(); i++) {
                notifyItemChanged(i);
            }
        }
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_transfer, parent, false);
        return new Holder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        TransferCenter.Transfer t = items.get(position);
        holder.name.setText(t.name);
        holder.glyph.setText(MimeTypes.glyph(t.name));

        boolean progressVisible = false;
        String status = "";
        holder.accept.setVisibility(View.VISIBLE);
        holder.decline.setVisibility(View.VISIBLE);
        holder.pb.setIndeterminate(false);
        holder.pb.setProgress(0);

        if (mode == MODE_INBOX) {
            holder.accept.setVisibility(View.VISIBLE);
            holder.decline.setText("拒绝");
            StringBuilder meta = new StringBuilder();
            meta.append(NetUtils.size(t.size));
            if (t.fromName != null) meta.append(" · 来自 ").append(t.fromName);
            holder.meta.setText(meta.toString());

            if (t.saving) {
                holder.accept.setVisibility(View.GONE);
                holder.decline.setVisibility(View.GONE);
                progressVisible = true;
                holder.pb.setIndeterminate(false);
                holder.pb.setProgress(t.percent());
                status = "正在保存 " + t.percent() + "%";
            } else if (t.error != null) {
                status = "保存失败：" + t.error;
                progressVisible = true;
                holder.pb.setIndeterminate(false);
                holder.pb.setProgress(0);
            }
        } else {
            holder.accept.setVisibility(View.GONE);
            holder.decline.setText("撤销");
            StringBuilder meta = new StringBuilder();
            meta.append(NetUtils.size(t.size));
            if (t.toName != null) meta.append(" · 发给 ").append(t.toName);
            holder.meta.setText(meta.toString());

            if (t.delivered) {
                holder.decline.setVisibility(View.GONE);
                progressVisible = true;
                holder.pb.setIndeterminate(false);
                holder.pb.setProgress(100);
                status = "已送达";
            } else if (t.progress > 0) {
                progressVisible = true;
                holder.pb.setIndeterminate(false);
                holder.pb.setProgress(t.percent());
                String speed = t.speed > 0 ? " · " + NetUtils.speed(t.speed) : "";
                status = "下载中 " + t.percent() + "%" + speed;
            } else {
                holder.decline.setVisibility(View.VISIBLE);
                status = "等待对方接收";
                progressVisible = true;
                holder.pb.setIndeterminate(true);
            }
        }

        holder.progressRow.setVisibility(progressVisible ? View.VISIBLE : View.GONE);
        holder.status.setText(status);
        holder.status.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);

        holder.accept.setOnClickListener(v -> {
            if (listener != null) listener.onAccept(t);
        });
        holder.decline.setOnClickListener(v -> {
            if (listener != null) listener.onDecline(t);
        });
        holder.itemView.setOnClickListener(v -> {
            if (listener != null) listener.onClick(t);
        });
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final TextView glyph;
        final TextView name;
        final TextView meta;
        final TextView accept;
        final TextView decline;
        final View progressRow;
        final ProgressBar pb;
        final TextView status;

        Holder(@NonNull View itemView) {
            super(itemView);
            glyph = itemView.findViewById(R.id.tv_glyph);
            name = itemView.findViewById(R.id.tv_name);
            meta = itemView.findViewById(R.id.tv_meta);
            accept = itemView.findViewById(R.id.btn_accept);
            decline = itemView.findViewById(R.id.btn_decline);
            progressRow = itemView.findViewById(R.id.progress_row);
            pb = itemView.findViewById(R.id.pb_progress);
            status = itemView.findViewById(R.id.tv_status);
        }
    }
}
