package com.ajun.filetransfer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 传输中枢：App 界面与 HTTP 服务共用的内存状态。
 * 之前版本 App 通过 HTTP 轮询自己的服务器来刷新界面，既慢又容易出错；
 * 现在界面直接读这里的状态，服务端与界面天然一致。
 */
public class TransferCenter {

    public static final String APP_ID = "app";
    /**
     * 网页设备超过这个时间没有心跳就判定为离线。
     * 浏览器切到后台后定时器会被节流到 1 分钟一次，所以这里放宽到 65 秒，
     * 否则用户切个标签页设备就从列表里消失了。
     */
    public static final long WEB_TIMEOUT_MS = 65_000;
    /** 待接收文件超过这个时间自动清理。 */
    private static final long PENDING_TTL_MS = 30 * 60 * 1000L;
    /** 已经送达的文件保留一段时间，方便对方重新下载，之后自动清理。 */
    private static final long DELIVERED_TTL_MS = 2 * 60 * 60 * 1000L;

    private static volatile TransferCenter instance;

    public static TransferCenter get(Context context) {
        if (instance == null) {
            synchronized (TransferCenter.class) {
                if (instance == null) instance = new TransferCenter(context.getApplicationContext());
            }
        }
        return instance;
    }

    public static TransferCenter peek() {
        return instance;
    }

    public static class Device {
        public String id;
        public String name;
        public String ip;
        public String kind;   // "app" 或 "web"
        public String model;  // 手机型号（App 端才有），网页端是系统 · 浏览器
        public long lastSeen;
        public boolean self;
    }

    public static class Transfer {
        public String id;
        public File file;
        public String name;
        public String mime;
        public long size;
        public long createdAt = System.currentTimeMillis();
        public String fromId;
        public String fromName;
        public String toId;
        public String toName;
        public boolean pending = true;
        public boolean accepted;
        public boolean delivered;
        public boolean rejected;
        public boolean saving;
        public String error;
        public long progress;
        public long speed;
        private long lastTickAt;
        private long lastTickBytes;

        public boolean isImage() {
            return MimeTypes.isImage(name);
        }

        public int percent() {
            if (size <= 0) return 0;
            return (int) Math.min(100, progress * 100 / size);
        }
    }

    public interface Listener {
        void onChanged();
    }

    private final Context context;
    private final Object lock = new Object();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Device> devices = new LinkedHashMap<>();
    private final List<Transfer> transfers = new ArrayList<>();
    private final Map<String, Integer> fileRefs = new HashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, Runnable> pendingRemoval = new HashMap<>();
    private final ExecutorService worker = Executors.newFixedThreadPool(3);

    private File stagingDir;
    private String deviceName = "";
    private String folderName = "阿俊快传";
    private boolean notifyScheduled;

    private TransferCenter(Context context) {
        this.context = context;
        SharedPreferences prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String custom = prefs.getString("device_name", null);
        deviceName = (custom == null || custom.trim().isEmpty()) ? systemDeviceName(context) : custom.trim();
        folderName = prefs.getString("save_dir_name", "阿俊快传");

        File base = context.getExternalFilesDir(null);
        if (base == null) base = context.getFilesDir();
        stagingDir = new File(base, "staging");
        if (!stagingDir.exists()) stagingDir.mkdirs();
        cleanStaging();

        Device me = new Device();
        me.id = APP_ID;
        me.name = deviceName;
        me.ip = "127.0.0.1";
        me.kind = "app";
        me.model = buildModelName();
        me.lastSeen = System.currentTimeMillis();
        devices.put(APP_ID, me);
    }

    private void cleanStaging() {
        File[] files = stagingDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) deleteTree(f);
            else f.delete();
        }
    }

    private static void deleteTree(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    // ==================== 监听 ====================

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    /** 合并短时间内的多次变化，避免界面疯狂重绘。 */
    public void notifyChanged() {
        synchronized (lock) {
            if (notifyScheduled) return;
            notifyScheduled = true;
        }
        main.postDelayed(() -> {
            synchronized (lock) {
                notifyScheduled = false;
            }
            for (Listener l : listeners) {
                try {
                    l.onChanged();
                } catch (Exception ignored) {
                }
            }
            ServerService.refreshNotification();
        }, 120);
    }

    public Context context() {
        return context;
    }

    public File stagingDir() {
        return stagingDir;
    }

    public String deviceName() {
        return deviceName;
    }

    /** 传空字符串表示恢复成系统名称。 */
    public void setDeviceName(String name) {
        SharedPreferences prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        if (name == null || name.trim().isEmpty()) {
            prefs.edit().remove("device_name").apply();
            deviceName = systemDeviceName(context);
        } else {
            deviceName = name.trim();
            prefs.edit().putString("device_name", deviceName).apply();
        }
        synchronized (lock) {
            Device me = devices.get(APP_ID);
            if (me != null) me.name = deviceName;
        }
        notifyChanged();
    }

    public boolean hasCustomName() {
        String custom = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getString("device_name", null);
        return custom != null && !custom.trim().isEmpty();
    }

    /**
     * 系统里的设备名称：优先用「设置 → 关于手机 → 设备名称」，
     * 其次是蓝牙名称，最后退回机型。都比硬编码的「这台手机」有意义。
     */
    public static String systemDeviceName(Context context) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 25) {
                String name = android.provider.Settings.Global.getString(
                        context.getContentResolver(), android.provider.Settings.Global.DEVICE_NAME);
                if (name != null && !name.trim().isEmpty() && !"null".equalsIgnoreCase(name.trim())) {
                    return trimName(name.trim());
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            String bt = android.provider.Settings.Secure.getString(
                    context.getContentResolver(), "bluetooth_name");
            if (bt != null && !bt.trim().isEmpty()) return trimName(bt.trim());
        } catch (Throwable ignored) {
        }
        String model = android.os.Build.MODEL == null ? "" : android.os.Build.MODEL.trim();
        if (!model.isEmpty()) return trimName(model);
        return "我的手机";
    }

    private static String trimName(String name) {
        if (name.length() > 24) return name.substring(0, 24);
        return name;
    }

    /** 网页端给自己改名。 */
    public void renameDevice(String deviceId, String newName) {
        if (deviceId == null || newName == null) return;
        String name = trimName(newName.trim());
        if (name.isEmpty()) return;
        synchronized (lock) {
            Device d = devices.get(deviceId);
            if (d == null) return;
            if (name.equals(d.name)) return;
            d.name = uniqueNameExcept(name, deviceId);
        }
        notifyChanged();
    }

    public String folderName() {
        return folderName;
    }

    public void setFolderName(String name) {
        folderName = (name == null || name.trim().isEmpty()) ? "阿俊快传" : name.trim();
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .edit().putString("save_dir_name", folderName).apply();
    }

    // ==================== 设备 ====================

    public Device touchApp() {
        synchronized (lock) {
            Device me = devices.get(APP_ID);
            if (me == null) {
                me = new Device();
                me.id = APP_ID;
                me.kind = "app";
                me.ip = "127.0.0.1";
                me.name = deviceName;
                devices.put(APP_ID, me);
            }
            me.lastSeen = System.currentTimeMillis();
            me.name = deviceName;
            me.model = buildModelName();
            return me;
        }
    }

    /** 网页端每次请求都会带上 sid，服务器据此登记/续期设备。 */
    public Device touchWeb(String sid, String userAgent, String ip) {
        if (sid == null || sid.trim().isEmpty()) return null;
        String safeSid = sid.trim();
        synchronized (lock) {
            Device d = devices.get(safeSid);
            boolean isNew = d == null;
            if (isNew) {
                d = new Device();
                d.id = safeSid;
                d.kind = "web";
                d.name = uniqueName(NetUtils.uaToName(userAgent));
                d.model = NetUtils.uaToName(userAgent);
                devices.put(safeSid, d);
            }
            Runnable pending = pendingRemoval.remove(safeSid);
            if (pending != null) main.removeCallbacks(pending);
            d.ip = ip;
            d.lastSeen = System.currentTimeMillis();
            if (isNew) notifyChanged();
            return d;
        }
    }

    private String uniqueName(String base) {
        String name = base;
        int i = 2;
        while (nameExists(name)) {
            name = base + " " + i;
            i++;
        }
        return name;
    }

    private String uniqueNameExcept(String base, String exceptId) {
        String name = base;
        int i = 2;
        while (nameExistsExcept(name, exceptId)) {
            name = base + " " + i;
            i++;
        }
        return name;
    }

    private boolean nameExistsExcept(String name, String exceptId) {
        for (Device d : devices.values()) {
            if (d.id.equals(exceptId)) continue;
            if (name.equals(d.name)) return true;
        }
        return false;
    }

    private boolean nameExists(String name) {
        for (Device d : devices.values()) {
            if (name.equals(d.name)) return true;
        }
        return false;
    }

    /** 手机品牌型号，例如 "Xiaomi 14"、"HUAWEI Mate 60"。 */
    private static String buildModelName() {
        String maker = android.os.Build.MANUFACTURER == null ? "" : android.os.Build.MANUFACTURER.trim();
        String model = android.os.Build.MODEL == null ? "" : android.os.Build.MODEL.trim();
        if (model.isEmpty()) return maker;
        if (maker.isEmpty()) return model;
        if (model.toLowerCase(java.util.Locale.ROOT).startsWith(maker.toLowerCase(java.util.Locale.ROOT))) {
            return model;
        }
        if (maker.toLowerCase(java.util.Locale.ROOT).startsWith("xiaomi")) maker = "Xiaomi";
        else if (maker.toLowerCase(java.util.Locale.ROOT).startsWith("huawei")) maker = "HUAWEI";
        else if (maker.toLowerCase(java.util.Locale.ROOT).startsWith("oppo")) maker = "OPPO";
        else if (maker.toLowerCase(java.util.Locale.ROOT).startsWith("vivo")) maker = "vivo";
        else if (maker.toLowerCase(java.util.Locale.ROOT).startsWith("samsung")) maker = "Samsung";
        else if (maker.toLowerCase(java.util.Locale.ROOT).startsWith("honor")) maker = "HONOR";
        else if (maker.toLowerCase(java.util.Locale.ROOT).startsWith("oneplus")) maker = "OnePlus";
        else if (maker.toLowerCase(java.util.Locale.ROOT).startsWith("google")) maker = "Google";
        // 首字母大写
        if (maker.length() > 1) maker = Character.toUpperCase(maker.charAt(0)) + maker.substring(1);
        return maker + " " + model;
    }

    /** 网页关闭/退出时立即把设备摘掉，不用等心跳超时。 */
    public void removeDevice(String deviceId) {
        if (deviceId == null || APP_ID.equals(deviceId)) return;
        boolean removed;
        synchronized (lock) {
            removed = devices.remove(deviceId) != null;
        }
        if (removed) notifyChanged();
    }

    /**
     * 网页关闭时调用。留 2.5 秒缓冲：刷新页面会先 bye 再重新 hello，
     * 有这段缓冲就不会在手机上闪一下消失又出现。
     */
    public void removeDeviceSoon(String deviceId) {
        if (deviceId == null || APP_ID.equals(deviceId)) return;
        synchronized (lock) {
            Runnable old = pendingRemoval.remove(deviceId);
            if (old != null) main.removeCallbacks(old);
            final Runnable task = () -> {
                synchronized (lock) {
                    pendingRemoval.remove(deviceId);
                }
                removeDevice(deviceId);
            };
            pendingRemoval.put(deviceId, task);
            main.postDelayed(task, 2500);
        }
    }

    /** 定时清理离线设备，保证不用等界面刷新也能把在线数算对。 */
    private final Runnable pruneTask = new Runnable() {
        @Override
        public void run() {
            try {
                prune();
            } catch (Throwable ignored) {
            }
            main.postDelayed(this, 5000);
        }
    };

    public void startAutoPrune() {
        main.removeCallbacks(pruneTask);
        main.postDelayed(pruneTask, 5000);
    }

    public void stopAutoPrune() {
        main.removeCallbacks(pruneTask);
    }

    public void prune() {
        boolean changed = false;
        long now = System.currentTimeMillis();
        synchronized (lock) {
            List<String> dead = new ArrayList<>();
            for (Device d : devices.values()) {
                if (APP_ID.equals(d.id)) continue;
                if (now - d.lastSeen > WEB_TIMEOUT_MS) dead.add(d.id);
            }
            for (String id : dead) {
                devices.remove(id);
                changed = true;
            }
            List<Transfer> expired = new ArrayList<>();
            for (Transfer t : transfers) {
                if (t.pending && now - t.createdAt > PENDING_TTL_MS) expired.add(t);
                else if (t.delivered && now - t.createdAt > DELIVERED_TTL_MS) expired.add(t);
            }
            for (Transfer t : expired) removeTransferLocked(t);
            if (!expired.isEmpty()) changed = true;
        }
        if (changed) notifyChanged();
    }

    public List<Device> devices() {
        prune();
        List<Device> list = new ArrayList<>();
        synchronized (lock) {
            Device me = devices.get(APP_ID);
            if (me != null) list.add(me);
            for (Device d : devices.values()) {
                if (!APP_ID.equals(d.id)) list.add(d);
            }
        }
        return list;
    }

    public Device device(String id) {
        synchronized (lock) {
            return devices.get(id);
        }
    }

    // ==================== 传输任务 ====================

    /**
     * 把一个已经落在暂存目录的文件分发给若干目标设备。
     * 同一份数据只存一份，多个目标共享文件引用。
     */
    public Transfer publishFromApp(File file, String name, String mime, List<String> targetIds) {
        publish(file, name, mime, APP_ID, deviceName, targetIds);
        return null;
    }

    /** 由任意发送方（App 或网页）分发文件，返回实际创建的接收任务数。 */
    public int publish(File file, String name, String mime, String fromId, String fromName,
                       List<String> targetIds) {
        int count = 0;
        boolean arrivedForApp = false;
        synchronized (lock) {
            if (targetIds == null || targetIds.isEmpty()) {
                return 0;
            }
            for (String targetId : targetIds) {
                Device target = devices.get(targetId);
                if (target == null || targetId.equals(fromId)) continue;
                Transfer t = new Transfer();
                t.id = newId();
                t.file = file;
                t.name = name;
                t.mime = mime;
                t.size = file.length();
                t.fromId = fromId;
                t.fromName = fromName;
                t.toId = target.id;
                t.toName = target.name;
                retain(file);
                transfers.add(t);
                if (APP_ID.equals(target.id)) arrivedForApp = true;
                count++;
            }
            if (count == 0) {
                // 没有任何有效目标，删掉暂存文件，避免垃圾堆积
                file.delete();
            }
        }
        if (arrivedForApp) ServerService.notifyIncoming(fromName, name);
        notifyChanged();
        return count;
    }

    public Transfer find(String id) {
        if (id == null) return null;
        synchronized (lock) {
            for (Transfer t : transfers) {
                if (id.equals(t.id)) return t;
            }
        }
        return null;
    }

    public List<Transfer> inboxFor(String deviceId) {
        List<Transfer> list = new ArrayList<>();
        synchronized (lock) {
            for (Transfer t : transfers) {
                if (deviceId != null && deviceId.equals(t.toId) && t.pending && !t.rejected && !t.delivered) {
                    list.add(t);
                }
            }
        }
        return list;
    }

    public List<Transfer> outboxFor(String deviceId) {
        List<Transfer> list = new ArrayList<>();
        synchronized (lock) {
            for (Transfer t : transfers) {
                if (deviceId != null && deviceId.equals(t.fromId) && !t.rejected
                        && (!t.delivered || System.currentTimeMillis() - t.createdAt < 8000)) {
                    list.add(t);
                }
            }
        }
        return list;
    }

    public List<Transfer> inbox() {
        return inboxFor(APP_ID);
    }

    /** 已经送达给某台设备的文件（用于网页端「已接收文件」列表）。 */
    public List<Transfer> deliveredFor(String deviceId) {
        List<Transfer> list = new ArrayList<>();
        synchronized (lock) {
            for (int i = transfers.size() - 1; i >= 0 && list.size() < 40; i--) {
                Transfer t = transfers.get(i);
                if (deviceId != null && deviceId.equals(t.toId) && t.delivered) list.add(t);
            }
        }
        return list;
    }

    public List<Transfer> outbox() {
        return outboxFor(APP_ID);
    }

    /** 接收方点了「接收」。App 自己作为接收方时会真正落盘。 */
    public void accept(final Transfer t) {
        if (t == null) return;
        t.accepted = true;
        if (!APP_ID.equals(t.toId)) {
            // 网页端接收：不占用手机存储，也不应记入手机的「接收」历史
            notifyChanged();
            return;
        }
        synchronized (lock) {
            if (t.saving) return;
            t.saving = true;
            t.error = null;
            t.progress = 0;
        }
        notifyChanged();
        worker.execute(() -> {
            try {
                StorageHelper.ensureSpace(context, t.size);
                StorageHelper.Saved saved = StorageHelper.save(context, t.file, t.name, folderName,
                        (done, total) -> {
                            synchronized (lock) {
                                t.progress = done;
                            }
                            notifyChanged();
                        });
                synchronized (lock) {
                    t.saving = false;
                    t.delivered = true;
                    t.progress = t.size;
                    // 文件已经落到系统「下载」目录，暂存副本立即释放，不再额外占用空间
                    if (t.file != null) {
                        release(t.file);
                        t.file = null;
                    }
                }
                HistoryStore.add(context, HistoryStore.IN, saved.fileName, t.size, t.fromName);
            } catch (Exception e) {
                synchronized (lock) {
                    t.saving = false;
                    t.error = e.getMessage() == null ? "保存失败" : e.getMessage();
                }
            }
            notifyChanged();
        });
    }

    public void reject(Transfer t) {
        if (t == null) return;
        synchronized (lock) {
            if (t.saving) return;
            t.rejected = true;
            t.pending = false;
            removeTransferLocked(t);
        }
        notifyChanged();
    }

    /** 发送方撤销一个还没被接收的文件。 */
    public void cancel(Transfer t) {
        if (t == null) return;
        synchronized (lock) {
            t.rejected = true;
            removeTransferLocked(t);
        }
        notifyChanged();
    }

    /** 网页端下载到文件末尾时调用，用于标记「已送达」。 */
    public void onBytesSent(Transfer t, long sentTo) {
        if (t == null) return;
        boolean changed = false;
        synchronized (lock) {
            if (sentTo > t.progress) {
                long now = System.currentTimeMillis();
                if (t.lastTickAt > 0 && now - t.lastTickAt >= 400) {
                    long delta = sentTo - t.lastTickBytes;
                    t.speed = Math.max(0, delta * 1000 / Math.max(1, now - t.lastTickAt));
                    t.lastTickAt = now;
                    t.lastTickBytes = sentTo;
                } else if (t.lastTickAt == 0) {
                    t.lastTickAt = now;
                    t.lastTickBytes = sentTo;
                }
                t.progress = Math.min(t.size, sentTo);
                changed = true;
            }
            if (t.progress >= t.size && t.size > 0 && !t.delivered) {
                t.delivered = true;
                t.pending = false;
                t.speed = 0;
                HistoryStore.add(context, HistoryStore.OUT, t.name, t.size, t.toName);
                changed = true;
            }
        }
        if (changed) notifyChanged();
    }

    public List<Transfer> allTransfers() {
        synchronized (lock) {
            return new ArrayList<>(transfers);
        }
    }

    private void removeTransferLocked(Transfer t) {
        transfers.remove(t);
        if (t.file != null) release(t.file);
    }

    private void retain(File f) {
        String key = f.getAbsolutePath();
        Integer count = fileRefs.get(key);
        fileRefs.put(key, count == null ? 1 : count + 1);
    }

    private void release(File f) {
        String key = f.getAbsolutePath();
        Integer count = fileRefs.get(key);
        if (count == null) {
            f.delete();
            return;
        }
        if (count <= 1) {
            fileRefs.remove(key);
            f.delete();
        } else {
            fileRefs.put(key, count - 1);
        }
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /**
     * 把用户选择的文件（content:// 或 file://）复制到暂存目录。
     * 复制过程流式处理，不会把整个文件读进内存，几十 GB 的文件也不会 OOM。
     */
    public File stageFromUri(Uri uri, String name, long knownSize, Progress progress) throws Exception {
        String safeName = StorageHelper.sanitate(name);
        if (!stagingDir.exists()) stagingDir.mkdirs();
        File dest = new File(stagingDir, newId() + "_" + safeName);
        long total = knownSize;
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new Exception("无法读取该文件");
            try (OutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[512 * 1024];
                long done = 0;
                int len;
                while ((len = in.read(buf)) != -1) {
                    out.write(buf, 0, len);
                    done += len;
                    if (progress != null) progress.onProgress(done, total);
                }
                out.flush();
            }
        } catch (Exception e) {
            dest.delete();
            throw e;
        }
        if (dest.length() == 0 && knownSize > 0) {
            dest.delete();
            throw new Exception("读取到的文件内容为空");
        }
        return dest;
    }

    public interface Progress {
        void onProgress(long done, long total);
    }

    public String formatDeviceLabel(Device d) {
        if (d == null) return "";
        if (d.self) return d.name + "（本机）";
        return d.name;
    }

    public static String byteSummary(long size) {
        return String.format(Locale.getDefault(), "%s", NetUtils.size(size));
    }
}
