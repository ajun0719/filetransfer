package com.ajun.filetransfer;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

/** 在线设备列表。 */
public class DeviceAdapter extends RecyclerView.Adapter<DeviceAdapter.Holder> {

    public interface Listener {
        void onSendTo(TransferCenter.Device device);

        void onDeviceClick(TransferCenter.Device device);
    }

    private final List<TransferCenter.Device> items = new ArrayList<>();
    private final Listener listener;
    private String signature = "";

    public DeviceAdapter(Listener listener) {
        this.listener = listener;
    }

    public void submit(List<TransferCenter.Device> devices) {
        StringBuilder sb = new StringBuilder();
        if (devices != null) {
            for (TransferCenter.Device d : devices) {
                sb.append(d.id).append(':').append(d.name).append(':')
                        .append(d.self).append(':').append(d.ip).append(':')
                        .append(d.model).append('|');
            }
        }
        String current = sb.toString();
        if (current.equals(signature)) return;
        signature = current;
        items.clear();
        if (devices != null) items.addAll(devices);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_device, parent, false);
        return new Holder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        TransferCenter.Device d = items.get(position);
        holder.name.setText(d.self ? d.name + "（本机）" : d.name);
        holder.avatar.setText(initial(d.name));
        String meta;
        if (d.self) {
            String model = d.model == null ? "" : d.model.trim();
            boolean sameAsName = model.equalsIgnoreCase(d.name == null ? "" : d.name.trim());
            meta = (model.isEmpty() || sameAsName) ? "正在运行传输服务" : model + " · 正在运行传输服务";
        } else if (d.ip != null && !d.ip.isEmpty()) {
            meta = d.ip + " · 已连接";
        } else {
            meta = "已连接";
        }
        holder.meta.setText(meta);
        holder.send.setVisibility(d.self ? View.GONE : View.VISIBLE);
        holder.send.setOnClickListener(v -> {
            if (listener != null) listener.onSendTo(d);
        });
        holder.itemView.setOnClickListener(v -> {
            if (listener != null) listener.onDeviceClick(d);
        });
    }

    private String initial(String name) {
        if (name == null || name.isEmpty()) return "?";
        String trimmed = name.trim();
        return trimmed.substring(0, Math.min(1, trimmed.length())).toUpperCase();
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final TextView avatar;
        final TextView name;
        final TextView meta;
        final TextView send;

        Holder(@NonNull View itemView) {
            super(itemView);
            avatar = itemView.findViewById(R.id.tv_avatar);
            name = itemView.findViewById(R.id.tv_device_name);
            meta = itemView.findViewById(R.id.tv_device_meta);
            send = itemView.findViewById(R.id.btn_device_send);
        }
    }
}
