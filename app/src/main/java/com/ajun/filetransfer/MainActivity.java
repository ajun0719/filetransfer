package com.ajun.filetransfer;

import android.Manifest;
import android.content.ClipData;
import android.app.Dialog;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.common.BitMatrix;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 主界面。
 * 界面数据直接来自 {@link TransferCenter}（进程内共享），不再向自己的 HTTP 服务轮询，
 * 因此界面刷新更快、更省电，也不会出现「服务器有数据但界面不显示」的不一致。
 */
public class MainActivity extends AppCompatActivity implements TransferCenter.Listener {

    private static final int REQ_PICK_FILES = 1001;
    private static final int REQ_NOTIFICATION = 1002;
    private static final int REQ_STORAGE = 1003;

    private TransferCenter center;
    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView tvStatusBadge, tvHeroTitle, tvAddress, tvDeviceCount, tvInboxCount,
            tvOutboxCount, tvNoDevices, tvNoInbox, tvNoOutbox, tvSavePath, btnAcceptAll;
    private QrView ivQr;
    private com.google.android.material.button.MaterialButton btnToggle, btnCopy, btnSend;
    private RecyclerView rvDevices, rvInbox, rvOutbox;

    private DeviceAdapter deviceAdapter;
    private TransferAdapter inboxAdapter, outboxAdapter;

    private String lastQrContent;
    private String lastQrError;
    private long lastQrAttemptAt;
    private int qrRetries;
    private boolean qrErrorNotified;
    private com.google.zxing.common.BitMatrix qrMatrix;
    private String pendingTargetId;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            try {
                render();
            } catch (Throwable e) {
                android.util.Log.e("MainActivity", "界面刷新异常", e);
            }
            // 即使某次刷新出错也要继续，否则界面会停在旧状态
            main.postDelayed(this, 900);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        center = TransferCenter.get(this);
        initViews();
        initAdapters();
        initListeners();
        requestNeededPermissions();
        render();
        main.postDelayed(this::maybeShowGuide, 700);
    }

    private void initViews() {
        tvStatusBadge = findViewById(R.id.tv_status_badge);
        tvHeroTitle = findViewById(R.id.tv_hero_title);
        tvAddress = findViewById(R.id.tv_address);
        tvDeviceCount = findViewById(R.id.tv_device_count);
        tvInboxCount = findViewById(R.id.tv_inbox_count);
        tvOutboxCount = findViewById(R.id.tv_outbox_count);
        tvNoDevices = findViewById(R.id.tv_no_devices);
        tvNoInbox = findViewById(R.id.tv_no_inbox);
        tvNoOutbox = findViewById(R.id.tv_no_outbox);
        tvSavePath = findViewById(R.id.tv_save_path);
        btnAcceptAll = findViewById(R.id.btn_accept_all);
        ivQr = findViewById(R.id.iv_qr);
        btnToggle = findViewById(R.id.btn_toggle);
        btnCopy = findViewById(R.id.btn_copy);
        btnSend = findViewById(R.id.btn_send);
        rvDevices = findViewById(R.id.rv_devices);
        rvInbox = findViewById(R.id.rv_inbox);
        rvOutbox = findViewById(R.id.rv_outbox);

        tvSavePath.setText("保存到：下载/" + center.folderName());

        // 未启动时显示品牌色的人形占位图
        ivQr.setPlaceholder(R.drawable.ic_person, ContextCompat.getColor(this, R.color.brand));
    }

    private void initAdapters() {
        deviceAdapter = new DeviceAdapter(new DeviceAdapter.Listener() {
            @Override
            public void onSendTo(TransferCenter.Device device) {
                if (device.self) return;
                startPickFiles(device.id);
            }

            @Override
            public void onDeviceClick(TransferCenter.Device device) {
                if (device.self) {
                    toast("这台设备就是当前手机");
                }
            }
        });
        rvDevices.setLayoutManager(new LinearLayoutManager(this));
        rvDevices.setAdapter(deviceAdapter);
        disableChangeAnimations(rvDevices);

        inboxAdapter = new TransferAdapter(TransferAdapter.MODE_INBOX, new TransferAdapter.Listener() {
            @Override
            public void onAccept(TransferCenter.Transfer t) {
                if (!t.saving) center.accept(t);
            }

            @Override
            public void onDecline(TransferCenter.Transfer t) {
                center.reject(t);
                toast("已拒绝「" + t.name + "」");
            }

            @Override
            public void onClick(TransferCenter.Transfer t) {
                if (t.error != null && !t.saving) center.accept(t);
            }
        });
        rvInbox.setLayoutManager(new LinearLayoutManager(this));
        rvInbox.setAdapter(inboxAdapter);
        disableChangeAnimations(rvInbox);

        outboxAdapter = new TransferAdapter(TransferAdapter.MODE_OUTBOX, new TransferAdapter.Listener() {
            @Override
            public void onAccept(TransferCenter.Transfer t) {
            }

            @Override
            public void onDecline(TransferCenter.Transfer t) {
                center.cancel(t);
                toast("已撤销「" + t.name + "」");
            }

            @Override
            public void onClick(TransferCenter.Transfer t) {
            }
        });
        rvOutbox.setLayoutManager(new LinearLayoutManager(this));
        rvOutbox.setAdapter(outboxAdapter);
        disableChangeAnimations(rvOutbox);
    }

    /** 进度每秒刷新，关掉列表动画可以避免一直闪。 */
    private void disableChangeAnimations(RecyclerView view) {
        view.setItemAnimator(null);
    }

    private void initListeners() {
        btnToggle.setOnClickListener(v -> {
            if (ServerService.isRunning()) {
                stopServer();
            } else {
                startServer();
            }
        });
        btnCopy.setOnClickListener(v -> copyAddress());
        btnSend.setOnClickListener(v -> startPickFiles(null));
        findViewById(R.id.btn_open_folder).setOnClickListener(v -> openSaveFolder());
        findViewById(R.id.btn_history).setOnClickListener(v ->
                startActivity(new Intent(this, HistoryActivity.class)));
        findViewById(R.id.row_save_path).setOnClickListener(v -> showSettingsDialog());
        findViewById(R.id.row_manual).setOnClickListener(v ->
                startActivity(new Intent(this, ManualActivity.class)));
        btnAcceptAll.setOnClickListener(v -> {
            List<TransferCenter.Transfer> inbox = center.inbox();
            if (inbox.isEmpty()) {
                toast("没有待接收文件");
                return;
            }
            for (TransferCenter.Transfer t : inbox) {
                if (!t.saving) center.accept(t);
            }
            toast("已全部接收");
        });
        ivQr.setOnClickListener(v -> showQrDialog());
        View.OnLongClickListener diagnostics = v -> {
            showDiagnostics();
            return true;
        };
        ivQr.setOnLongClickListener(diagnostics);
        findViewById(R.id.qr_frame).setOnLongClickListener(diagnostics);
    }

    // ==================== 渲染 ====================

    @Override
    public void onChanged() {
        render();
    }

    private Boolean lastRunning;
    private String lastUrl;

    private void render() {
        if (isFinishing() || isDestroyed()) return;
        boolean running = ServerService.isRunning();
        String url = ServerService.url();

        if (lastRunning == null || lastRunning != running) {
            lastRunning = running;
            if (running) {
                tvStatusBadge.setText("运行中");
                tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.success));
                tvStatusBadge.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.success_soft)));
                btnToggle.setText("停止服务");
                btnToggle.setTextColor(ContextCompat.getColor(this, R.color.danger));
            } else {
                tvStatusBadge.setText("未启动");
                tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
                tvStatusBadge.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.surface_soft)));
                btnToggle.setText("启动服务");
                btnToggle.setTextColor(ContextCompat.getColor(this, R.color.brand));
            }
        }

        try {
            updateConnectionCard(running, url);
        } catch (Throwable e) {
            android.util.Log.e("MainActivity", "刷新连接卡片失败", e);
        }

        List<TransferCenter.Device> devices = center.devices();
        int others = Math.max(0, devices.size() - 1);
        tvDeviceCount.setText(others == 0 ? "仅本机" : others + " 台已连接");
        deviceAdapter.submit(devices);
        tvNoDevices.setVisibility(running && others == 0 ? View.VISIBLE : View.GONE);

        List<TransferCenter.Transfer> inbox = center.inbox();
        inboxAdapter.submit(inbox);
        tvInboxCount.setText(inbox.isEmpty() ? "" : inbox.size() + " 个");
        btnAcceptAll.setVisibility(inbox.isEmpty() ? View.GONE : View.VISIBLE);
        tvNoInbox.setVisibility(inbox.isEmpty() ? View.VISIBLE : View.GONE);

        List<TransferCenter.Transfer> outbox = center.outbox();
        outboxAdapter.submit(outbox);
        int active = 0;
        for (TransferCenter.Transfer t : outbox) if (!t.delivered) active++;
        tvOutboxCount.setText(active > 0 ? active + " 个传输中" : "");
        tvNoOutbox.setVisibility(outbox.isEmpty() ? View.VISIBLE : View.GONE);

        tvSavePath.setText("保存到：下载/" + center.folderName());
    }

    /** 连接卡片：地址文本 + 二维码。单独抽出来，出错也不会影响下面的列表刷新。 */
    private void updateConnectionCard(boolean running, String url) {
        if (running) {
            if (!same(lastUrl, url)) {
                tvHeroTitle.setText("扫码或输入地址连接");
                tvAddress.setText(url == null ? "没有可用的局域网地址，请先连接 Wi-Fi 或开热点" : url);
                btnCopy.setEnabled(url != null);
                lastUrl = url;
            }
            boolean urlChanged = url != null && !url.equals(lastQrContent);
            boolean needRetry = url != null && qrMatrix == null && qrRetries < 5
                    && System.currentTimeMillis() - lastQrAttemptAt > 2000;
            if (urlChanged) {
                qrRetries = 0;
                lastQrContent = url;
                generateQr(url);
            } else if (needRetry) {
                lastQrContent = url;
                generateQr(url);
            }
        } else {
            if (!same(lastUrl, "")) {
                tvHeroTitle.setText("服务未启动");
                tvAddress.setText("启动后，其他设备扫码或输入地址即可连接");
                btnCopy.setEnabled(false);
                lastUrl = "";
            }
            if (lastQrContent != null || qrMatrix != null) {
                lastQrContent = null;
                qrMatrix = null;
                qrRetries = 0;
                lastQrError = null;
                ivQr.setMatrix(null);
            }
        }
    }

    private void generateQr(final String content) {
        lastQrAttemptAt = System.currentTimeMillis();
        new Thread(() -> {
            final com.google.zxing.common.BitMatrix matrix = encodeMatrix(content);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (matrix == null) {
                    qrRetries++;
                    if (content.equals(lastQrContent)) lastQrContent = null; // 允许下次重试
                    if (!qrErrorNotified) {
                        qrErrorNotified = true;
                        toast("二维码生成失败，请手动输入上方地址");
                    }
                    if (qrRetries >= 5) {
                        tvHeroTitle.setText("二维码生成失败");
                        ivQr.setMatrix(null);
                    }
                    return;
                }
                String current = ServerService.url();
                if (current == null || !content.equals(current)) return;
                qrMatrix = matrix;
                lastQrError = null;
                qrRetries = 0;
                qrErrorNotified = false;
                ivQr.setMatrix(matrix);
            });
        }).start();
    }

    private void showQrDialog() {
        final String url = ServerService.url();
        if (!ServerService.isRunning() || url == null) {
            toast("请先启动服务");
            return;
        }
        if (qrMatrix != null) {
            displayQrDialog(url, qrMatrix);
            return;
        }
        // 主界面还没生成出来时，这里现场生成一次（给二维码多一条独立的成功路径）
        toast("正在生成二维码…");
        new Thread(() -> {
            final com.google.zxing.common.BitMatrix matrix = encodeMatrix(url);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (matrix == null) {
                    toast("二维码生成失败，可手动输入地址：" + url);
                    return;
                }
                qrMatrix = matrix;
                lastQrError = null;
                qrErrorNotified = false;
                ivQr.setMatrix(matrix);
                displayQrDialog(url, matrix);
            });
        }).start();
    }

    private void displayQrDialog(String url, com.google.zxing.common.BitMatrix matrix) {
        QrView view = new QrView(this);
        view.setPlaceholder(R.drawable.ic_person, ContextCompat.getColor(this, R.color.brand));
        view.setMatrix(matrix);
        int pad = dp(20);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setBackgroundColor(Color.WHITE);
        wrap.setPadding(pad, pad, pad, pad);
        wrap.addView(view, new FrameLayout.LayoutParams(dp(250), dp(250), Gravity.CENTER));
        new MaterialAlertDialogBuilder(this)
                .setTitle(url)
                .setView(wrap)
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 把字符串编码成二维码矩阵（含静区），QrView 直接按格绘制。 */
    private com.google.zxing.common.BitMatrix encodeMatrix(String content) {
        try {
            // 宽高传 0 表示按二维码自身模块数输出（含 4 格静区），避免生成 640×640 的大矩阵
            com.google.zxing.common.BitMatrix matrix = new MultiFormatWriter()
                    .encode(content, BarcodeFormat.QR_CODE, 0, 0);
            if (matrix == null || matrix.getWidth() <= 0) return null;
            return matrix;
        } catch (Throwable e) {
            lastQrError = e.getClass().getSimpleName() + ":" + e.getMessage();
            android.util.Log.e("MainActivity", "二维码编码失败 " + content, e);
            return null;
        }
    }

    /** 长按二维码区域：显示服务状态与所有可用地址，方便排查"别人连不上"。 */
    private void showDiagnostics() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        box.setPadding(pad, dp(8), pad, 0);

        TextView info = new TextView(this);
        StringBuilder sb = new StringBuilder();
        sb.append("服务：").append(ServerService.isRunning() ? "运行中" : "未启动");
        if (ServerService.isRunning()) sb.append("，端口 ").append(ServerService.port());
        sb.append("\n二维码：");
        if (qrMatrix != null) sb.append("已生成");
        else if (lastQrError != null) sb.append("生成失败（").append(lastQrError).append("）");
        else sb.append("尚未生成");
        info.setText(sb.toString());
        info.setTextSize(13);
        info.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        info.setLineSpacing(dp(4), 1f);
        box.addView(info);

        TextView hint = new TextView(this);
        hint.setText("可用地址（点击复制）");
        hint.setTextSize(12);
        hint.setTextColor(ContextCompat.getColor(this, R.color.text_tertiary));
        hint.setPadding(0, dp(14), 0, dp(4));
        box.addView(hint);

        List<NetUtils.LanAddress> addresses = NetUtils.lanAddresses();
        if (addresses.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("没有检测到局域网地址，请确认已连接 Wi-Fi 或已开热点");
            empty.setTextSize(13);
            empty.setTextColor(ContextCompat.getColor(this, R.color.danger));
            box.addView(empty);
        } else {
            for (NetUtils.LanAddress address : addresses) {
                final String url = "http://" + address.ip + ":" + (ServerService.isRunning()
                        ? ServerService.port() : 8080);
                TextView row = new TextView(this);
                row.setText(url + "   （" + address.iface + "）");
                row.setTextSize(13);
                row.setTextColor(ContextCompat.getColor(this, R.color.brand));
                row.setPadding(0, dp(9), 0, dp(9));
                row.setOnClickListener(v -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("地址", url));
                    toast("已复制 " + url);
                });
                box.addView(row);
            }
        }

        new MaterialAlertDialogBuilder(this)
                .setTitle("连接诊断")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
    }

    // ==================== 服务开关 ====================

    private void startServer() {
        Intent intent = new Intent(this, ServerService.class);
        intent.setAction(ServerService.ACTION_START);
        try {
            ContextCompat.startForegroundService(this, intent);
        } catch (Exception e) {
            toast("启动失败：" + e.getMessage());
            return;
        }
        main.postDelayed(this::render, 500);
        main.postDelayed(this::render, 1500);
        // 服务起来后主动生成一次，不完全依赖定时刷新
        main.postDelayed(() -> {
            String url = ServerService.url();
            if (url != null && qrMatrix == null) {
                lastQrContent = url;
                generateQr(url);
            }
        }, 300);
    }

    private void stopServer() {
        Intent intent = new Intent(this, ServerService.class);
        intent.setAction(ServerService.ACTION_STOP);
        try {
            startService(intent);
        } catch (Exception ignored) {
        }
        main.postDelayed(this::render, 400);
    }

    private void copyAddress() {
        String url = ServerService.url();
        if (url == null) {
            toast("服务未启动");
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("地址", url));
            toast("地址已复制：" + url);
        }
    }

    // ==================== 发送文件 ====================

    private void startPickFiles(String preselectedDeviceId) {
        if (!ServerService.isRunning()) {
            toast("请先启动服务");
            return;
        }
        pendingTargetId = preselectedDeviceId;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(Intent.createChooser(intent, "选择要发送的文件"), REQ_PICK_FILES);
        } catch (Exception e) {
            toast("无法打开文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILES || resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) {
            toast("没有选择文件");
            return;
        }
        showTargetDialog(uris, pendingTargetId);
        pendingTargetId = null;
    }

    private void showTargetDialog(final List<Uri> uris, String preselectedId) {
        final List<TransferCenter.Device> candidates = new ArrayList<>();
        for (TransferCenter.Device d : center.devices()) {
            if (!d.self) candidates.add(d);
        }
        if (candidates.isEmpty()) {
            toast("还没有其他设备连接，让电脑或平板打开网页后再试");
            return;
        }
        String[] names = new String[candidates.size()];
        final boolean[] checked = new boolean[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            TransferCenter.Device d = candidates.get(i);
            names[i] = d.name + (d.ip == null || d.ip.isEmpty() ? "" : "（" + d.ip + "）");
            checked[i] = preselectedId != null && preselectedId.equals(d.id);
        }
        if (candidates.size() == 1) checked[0] = true;

        new MaterialAlertDialogBuilder(this)
                .setTitle("发送 " + uris.size() + " 个文件给…")
                .setMultiChoiceItems(names, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("发送", (dialog, which) -> {
                    List<String> targets = new ArrayList<>();
                    for (int i = 0; i < checked.length; i++) {
                        if (checked[i]) targets.add(candidates.get(i).id);
                    }
                    if (targets.isEmpty()) {
                        toast("请至少选择一台设备");
                        return;
                    }
                    sendFiles(uris, targets);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void sendFiles(final List<Uri> uris, final List<String> targets) {
        final SendProgress progress = buildProgressDialog();
        progress.dialog.show();
        new Thread(() -> {
            int total = uris.size();
            int success = 0;
            for (int i = 0; i < uris.size(); i++) {
                Uri uri = uris.get(i);
                String name = queryName(uri);
                long size = querySize(uri);
                final int index = i;
                final String fileName = name;
                try {
                    File staged = center.stageFromUri(uri, name, size, (done, all) ->
                            main.post(() -> updateProgressDialog(progress, index + 1, total,
                                    fileName, done, all)));
                    center.publish(staged, name, MimeTypes.of(name), TransferCenter.APP_ID,
                            center.deviceName(), targets);
                    success++;
                } catch (final Exception e) {
                    final String message = e.getMessage() == null ? "读取失败" : e.getMessage();
                    main.post(() -> toast("「" + fileName + "」发送失败：" + message));
                }
            }
            final int ok = success;
            main.post(() -> {
                if (!isFinishing()) {
                    try {
                        progress.dialog.dismiss();
                    } catch (Exception ignored) {
                    }
                }
                toast(ok > 0 ? "已发送 " + ok + " 个文件，共 " + targets.size() + " 台设备"
                        : "发送失败，请检查文件是否可读");
                render();
            });
        }).start();
    }

    private static class SendProgress {
        AlertDialog dialog;
        TextView label;
        ProgressBar bar;
        TextView percent;
    }

    private SendProgress buildProgressDialog() {
        SendProgress holder = new SendProgress();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        box.setPadding(pad, dp(6), pad, 0);

        holder.label = new TextView(this);
        holder.label.setText("正在准备文件…");
        holder.label.setTextSize(14);
        holder.label.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        box.addView(holder.label);

        holder.bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        holder.bar.setMax(100);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        lp.topMargin = dp(14);
        box.addView(holder.bar, lp);

        holder.percent = new TextView(this);
        holder.percent.setTextSize(12);
        holder.percent.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        holder.percent.setPadding(0, dp(8), 0, 0);
        holder.percent.setText("0%");
        box.addView(holder.percent);

        holder.dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("发送中")
                .setView(box)
                .setCancelable(false)
                .create();
        return holder;
    }

    private void updateProgressDialog(SendProgress holder, int index, int total,
                                      String name, long done, long all) {
        if (holder.label == null) return;
        int p = all > 0 ? (int) Math.min(100, done * 100 / all) : 0;
        holder.label.setText("正在准备 " + index + "/" + total + "：" + name);
        holder.bar.setProgress(p);
        holder.percent.setText(p + "%" + (all > 0
                ? "  " + NetUtils.size(done) + " / " + NetUtils.size(all) : ""));
    }

    private String queryName(Uri uri) {
        String result = null;
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) result = cursor.getString(idx);
                }
            } catch (Exception ignored) {
            }
        }
        if (result == null || result.isEmpty()) {
            result = uri.getLastPathSegment();
        }
        return StorageHelper.sanitate(result);
    }

    private long querySize(Uri uri) {
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int idx = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (idx >= 0 && !cursor.isNull(idx)) return cursor.getLong(idx);
                }
            } catch (Exception ignored) {
            }
        }
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            return new File(uri.getPath()).length();
        }
        return -1;
    }

    // ==================== 目录 / 设置 ====================

    private void openSaveFolder() {
        String folder = center.folderName();
        try {
            Uri dir = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", "primary:Download/" + folder);
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(dir, DocumentsContract.Document.MIME_TYPE_DIR);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
            return;
        } catch (Exception ignored) {
        }
        try {
            startActivity(new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS));
            toast("文件保存在：下载/" + folder);
            return;
        } catch (Exception ignored) {
        }
        toast("文件保存在：下载/" + folder);
    }

    // ==================== 新手引导 ====================

    private static final String[][] GUIDE_STEPS = {
            {"📶", "先连同一个 Wi-Fi",
                    "手机和电脑 / 平板要连同一个 Wi-Fi，也可以手机开热点，让其他设备连上来。"},
            {"🚀", "启动服务，让对方扫码",
                    "点「启动服务」，上方会出现二维码。对方扫码，或在浏览器输入这串地址，就能打开传输页面。"},
            {"📥", "发文件，对方确认接收",
                    "选文件 → 勾选设备 → 发送。对方点「接收」后，文件会存到手机的「下载/阿俊快传」里。"}
    };

    private Dialog guideDialog;
    private int guideStep;

    private void maybeShowGuide() {
        boolean seen = getSharedPreferences("settings", MODE_PRIVATE)
                .getBoolean("guide_seen", false);
        // 已经开始用服务了就不再打扰
        if (!seen && !ServerService.isRunning()) showGuide();
    }

    private void showGuide() {
        if (isFinishing() || isDestroyed()) return;
        if (guideDialog != null && guideDialog.isShowing()) return;

        View content = getLayoutInflater().inflate(R.layout.dialog_guide, null);
        final TextView icon = content.findViewById(R.id.tv_guide_icon);
        final TextView title = content.findViewById(R.id.tv_guide_title);
        final TextView desc = content.findViewById(R.id.tv_guide_desc);
        final LinearLayout dots = content.findViewById(R.id.guide_dots);
        final TextView skip = content.findViewById(R.id.btn_guide_skip);
        final com.google.android.material.button.MaterialButton next =
                content.findViewById(R.id.btn_guide_next);

        dots.removeAllViews();
        final List<View> dotViews = new ArrayList<>();
        for (int i = 0; i < GUIDE_STEPS.length; i++) {
            View dot = new View(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(7), dp(7));
            lp.setMarginStart(i == 0 ? 0 : dp(6));
            dot.setLayoutParams(lp);
            dot.setBackgroundResource(R.drawable.bg_guide_dot);
            dots.addView(dot);
            dotViews.add(dot);
        }

        guideDialog = new Dialog(this);
        guideDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        guideDialog.setContentView(content);
        guideDialog.setCanceledOnTouchOutside(true);
        guideDialog.setOnDismissListener(d -> markGuideSeen());

        android.view.Window window = guideDialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }

        final Runnable apply = () -> {
            String[] step = GUIDE_STEPS[guideStep];
            icon.setText(step[0]);
            title.setText(step[1]);
            desc.setText(step[2]);
            for (int i = 0; i < dotViews.size(); i++) {
                int color = i == guideStep
                        ? ContextCompat.getColor(this, R.color.brand)
                        : ContextCompat.getColor(this, R.color.stroke);
                dotViews.get(i).setBackgroundTintList(
                        android.content.res.ColorStateList.valueOf(color));
            }
            boolean last = guideStep == GUIDE_STEPS.length - 1;
            next.setText(last ? "开始使用" : "下一步");
            skip.setVisibility(last ? View.INVISIBLE : View.VISIBLE);
        };
        guideStep = 0;
        apply.run();

        next.setOnClickListener(v -> {
            if (guideStep >= GUIDE_STEPS.length - 1) {
                guideDialog.dismiss();
            } else {
                guideStep++;
                apply.run();
            }
        });
        skip.setOnClickListener(v -> guideDialog.dismiss());

        guideDialog.show();
        // 部分机型必须在 show() 之后再设一次尺寸，否则宽度会被忽略
        android.view.Window shown = guideDialog.getWindow();
        if (shown != null) {
            android.view.WindowManager.LayoutParams lp = shown.getAttributes();
            lp.width = (int) (getResources().getDisplayMetrics().widthPixels * 0.88f);
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            lp.dimAmount = 0.55f;
            shown.setAttributes(lp);
        }
    }

    private void markGuideSeen() {
        getSharedPreferences("settings", MODE_PRIVATE).edit()
                .putBoolean("guide_seen", true).apply();
    }

    private void showSettingsDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        box.setPadding(pad, dp(8), pad, 0);

        TextView label1 = new TextView(this);
        label1.setText("设备名称（其他设备上看到的名字）");
        label1.setTextSize(12);
        label1.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        box.addView(label1);

        final EditText nameInput = new EditText(this);
        nameInput.setInputType(InputType.TYPE_CLASS_TEXT);
        nameInput.setText(center.deviceName());
        nameInput.setHint(TransferCenter.systemDeviceName(this));
        nameInput.setSingleLine(true);
        box.addView(nameInput);

        TextView nameHint = new TextView(this);
        nameHint.setText("留空则使用系统设备名称：" + TransferCenter.systemDeviceName(this));
        nameHint.setTextSize(11);
        nameHint.setTextColor(ContextCompat.getColor(this, R.color.text_tertiary));
        nameHint.setPadding(0, dp(4), 0, 0);
        box.addView(nameHint);

        TextView label2 = new TextView(this);
        label2.setText("保存子目录（位于「下载」目录下）");
        label2.setTextSize(12);
        label2.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        label2.setPadding(0, dp(16), 0, 0);
        box.addView(label2);

        final EditText folderInput = new EditText(this);
        folderInput.setInputType(InputType.TYPE_CLASS_TEXT);
        folderInput.setText(center.folderName());
        folderInput.setSingleLine(true);
        box.addView(folderInput);

        new MaterialAlertDialogBuilder(this)
                .setTitle("设置")
                .setView(box)
                .setPositiveButton("保存", (dialog, which) -> {
                    String newName = nameInput.getText().toString().trim();
                    center.setDeviceName(newName);
                    center.setFolderName(folderInput.getText().toString());
                    tvSavePath.setText("保存到：下载/" + center.folderName());
                    toast("设置已保存");
                    render();
                })
                .setNeutralButton("新手引导", (dialog, which) -> showGuide())
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 权限 ====================

    private void requestNeededPermissions() {
        List<String> wanted = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT <= 28
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (!wanted.isEmpty() && Build.VERSION.SDK_INT >= 23) {
            requestPermissions(wanted.toArray(new String[0]), REQ_NOTIFICATION);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                          @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFICATION && grantResults.length > 0
                && grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            toast("未授予通知权限，后台服务仍可运行，但不会显示常驻通知");
        }
    }

    // ==================== 生命周期 ====================

    @Override
    protected void onResume() {
        super.onResume();
        center.addListener(this);
        main.removeCallbacks(ticker);
        main.post(ticker);
        render();
    }

    @Override
    protected void onPause() {
        super.onPause();
        center.removeListener(this);
        main.removeCallbacks(ticker);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        center.removeListener(this);
        main.removeCallbacksAndMessages(null);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
