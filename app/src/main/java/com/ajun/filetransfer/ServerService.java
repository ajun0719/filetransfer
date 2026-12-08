package com.ajun.filetransfer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import java.io.IOException;

/**
 * 前台服务：真正让「启动服务」在后台长久存活的地方。
 * 旧版把 HTTP 服务放在 Activity 里，退到后台或锁屏后随时被系统回收，这是传输经常断的根因。
 * 这里额外持有 WifiLock + WakeLock，避免锁屏后 Wi-Fi 进入省电模式导致传输卡死。
 */
public class ServerService extends Service {

    private static final String TAG = "ServerService";
    public static final String ACTION_START = "com.ajun.filetransfer.action.START";
    public static final String ACTION_STOP = "com.ajun.filetransfer.action.STOP";
    private static final String CHANNEL_ID = "transfer_server";
    private static final String CHANNEL_INCOMING = "transfer_incoming";
    private static final int NOTIFICATION_ID = 1001;
    private static final int NOTIFICATION_INCOMING_ID = 1002;

    private static volatile boolean running;
    private static volatile int port;
    private static volatile ServerService instance;

    private FileServer server;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;

    public static boolean isRunning() {
        return running;
    }

    public static int port() {
        return port;
    }

    public static String url() {
        String ip = NetUtils.bestLanIp();
        if (ip == null || port <= 0) return null;
        return "http://" + ip + ":" + port;
    }

    public static void refreshNotification() {
        ServerService s = instance;
        if (s != null) s.updateNotification();
    }

    /** 别人发文件到这台手机时弹一条提醒，点开即可接收。 */
    public static void notifyIncoming(String from, String fileName) {
        ServerService s = instance;
        if (s == null || !running || fileName == null) return;
        s.showIncoming(from, fileName);
    }

    private void showIncoming(String from, String fileName) {
        try {
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent contentIntent = PendingIntent.getActivity(this, 2, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | immutableFlag());
            Notification notification = new NotificationCompat.Builder(this, CHANNEL_INCOMING)
                    .setSmallIcon(R.drawable.ic_stat_transfer)
                    .setContentTitle("收到文件：" + fileName)
                    .setContentText((from == null || from.isEmpty() ? "对方" : from)
                            + " 发来一个文件，点开接收")
                    .setContentIntent(contentIntent)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .build();
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_INCOMING_ID, notification);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
        // 必须在 5 秒内进入前台状态
        startForegroundCompat(buildNotification("服务准备中…"));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopServer();
            stopSelf();
            return START_NOT_STICKY;
        }
        startServer();
        return START_STICKY;
    }

    private synchronized void startServer() {
        if (server != null) {
            updateNotification();
            return;
        }
        acquireLocks();
        int successPort = -1;
        IOException lastError = null;
        for (int p = 8080; p <= 8099; p++) {
            try {
                FileServer candidate = new FileServer(this, p);
                candidate.start(20_000);
                server = candidate;
                successPort = p;
                break;
            } catch (IOException e) {
                lastError = e;
                Log.w(TAG, "端口 " + p + " 启动失败: " + e.getMessage());
            }
        }
        if (server == null) {
            Log.e(TAG, "服务启动失败", lastError);
            running = false;
            port = 0;
            updateNotification("启动失败：端口被占用或网络不可用");
            releaseLocks();
            stopSelf();
            return;
        }
        port = successPort;
        running = true;
        TransferCenter.get(this).touchApp();
        TransferCenter.get(this).startAutoPrune();
        TransferCenter.get(this).notifyChanged();
        updateNotification();
        Log.i(TAG, "服务已启动: " + port);
    }

    private synchronized void stopServer() {
        if (server != null) {
            try {
                server.stop();
            } catch (Exception ignored) {
            }
            server = null;
        }
        running = false;
        port = 0;
        releaseLocks();
        TransferCenter center = TransferCenter.peek();
        if (center != null) {
            center.stopAutoPrune();
            center.notifyChanged();
        }
        Log.i(TAG, "服务已停止");
    }

    private void acquireLocks() {
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ajun:transfer");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception e) {
            Log.w(TAG, "获取 WifiLock 失败", e);
        }
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ajun:server");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Exception e) {
            Log.w(TAG, "获取 WakeLock 失败", e);
        }
    }

    private void releaseLocks() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "传输服务",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("保持局域网传输服务在后台运行");
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);

        NotificationChannel incoming = new NotificationChannel(CHANNEL_INCOMING, "收到文件",
                NotificationManager.IMPORTANCE_DEFAULT);
        incoming.setDescription("其他设备发来文件时提醒");
        nm.createNotificationChannel(incoming);
    }

    private void startForegroundCompat(Notification notification) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            Log.e(TAG, "进入前台失败", e);
        }
    }

    private void updateNotification() {
        updateNotification(null);
    }

    private void updateNotification(String overrideText) {
        try {
            Notification notification = buildNotification(overrideText != null ? overrideText : statusText());
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, notification);
        } catch (Exception e) {
            Log.w(TAG, "更新通知失败", e);
        }
    }

    private String statusText() {
        if (!running) return "服务未运行";
        String url = url();
        if (url == null) return "等待网络连接…";
        TransferCenter center = TransferCenter.peek();
        int count = 0;
        if (center != null) count = Math.max(0, center.devices().size() - 1);
        String text = url.replace("http://", "");
        return count > 0 ? text + " · " + count + " 台设备在线" : text + " · 等待设备连接";
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | immutableFlag());

        Intent stop = new Intent(this, ServerService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | immutableFlag());

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_transfer)
                .setContentTitle("阿俊快传")
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(0, "停止服务", stopIntent)
                .build();
    }

    private static int immutableFlag() {
        return Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
    }

    @Override
    public void onDestroy() {
        stopServer();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
