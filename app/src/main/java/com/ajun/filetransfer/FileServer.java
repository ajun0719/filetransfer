package com.ajun.filetransfer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response.Status;

/**
 * 局域网 HTTP 服务。
 *
 * 传输协议要点（相对旧版的改动）：
 * 1. 上传改为「分片 + 偏移量」的裸流 PUT，服务端边收边写盘，不再整文件进内存、也不再复制两次；
 * 2. 上传中断后重新初始化即可拿到已上传字节数，实现断点续传；
 * 3. 下载支持 Range，浏览器/下载器都能续传，同时记录进度；
 * 4. 所有接口返回严格 UTF-8 JSON，文件名用 RFC 5987 编码，杜绝中文乱码。
 */
public class FileServer extends NanoHTTPD {

    private static final String TAG = "FileServer";
    public static final int CHUNK_SIZE = 4 * 1024 * 1024;
    private static final int MAX_JSON_BODY = 1 * 1024 * 1024;

    private final Context context;
    private final TransferCenter center;
    private final Map<String, Upload> uploads = new ConcurrentHashMap<>();
    private final File thumbDir;
    private volatile byte[] indexHtml;

    static class Upload {
        String id;
        File part;
        long size;
        String name;
        String sid;
        String mime;
        long lastActive = System.currentTimeMillis();
    }

    public FileServer(Context context, int port) {
        super(port);
        this.context = context.getApplicationContext();
        this.center = TransferCenter.get(this.context);
        this.thumbDir = new File(this.context.getCacheDir(), "thumbs");
        if (!thumbDir.exists()) thumbDir.mkdirs();
    }

    // ==================== 路由 ====================

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        try {
            return route(session, uri);
        } catch (IllegalArgumentException e) {
            return text(Status.BAD_REQUEST, String.valueOf(e.getMessage()));
        } catch (Exception e) {
            Log.e(TAG, "处理请求失败 " + uri, e);
            return text(Status.INTERNAL_ERROR, "服务器内部错误：" + e.getMessage());
        }
    }

    private Response route(IHTTPSession session, String uri) throws Exception {
        if (uri == null) return text(Status.NOT_FOUND, "404");
        if ("/".equals(uri) || "/index.html".equals(uri)) return serveIndex();
        if ("/favicon.ico".equals(uri)) return text(Status.NO_CONTENT, "");

        if (!uri.startsWith("/api/")) {
            return text(Status.NOT_FOUND, "404 Not Found");
        }
        String action = uri.substring("/api/".length());
        switch (action) {
            case "hello":
                return apiHello(session);
            case "bye":
                return apiBye(session);
            case "rename":
                return apiRename(session);
            case "state":
                return apiState(session);
            case "upload/init":
                return apiUploadInit(session);
            case "upload/chunk":
                return apiUploadChunk(session);
            case "upload/cancel":
                return apiUploadCancel(session);
            case "send":
                return apiSend(session);
            case "download":
                return apiDownload(session);
            case "inbox/accept":
                return apiInboxAccept(session);
            case "inbox/reject":
                return apiInboxReject(session);
            case "outbox/cancel":
                return apiOutboxCancel(session);
            case "thumb":
                return apiThumb(session);
            default:
                return text(Status.NOT_FOUND, "未知接口");
        }
    }

    // ==================== 页面 ====================

    private Response serveIndex() {
        try {
            if (indexHtml == null) {
                try (InputStream in = context.getAssets().open("index.html")) {
                    byte[] buf = new byte[Math.max(8192, in.available())];
                    int total = 0;
                    int read;
                    while ((read = in.read(buf, total, buf.length - total)) > 0) {
                        total += read;
                        if (total == buf.length) {
                            byte[] bigger = new byte[buf.length * 2];
                            System.arraycopy(buf, 0, bigger, 0, total);
                            buf = bigger;
                        }
                    }
                    byte[] exact = new byte[total];
                    System.arraycopy(buf, 0, exact, 0, total);
                    indexHtml = exact;
                }
            }
            Response r = newFixedLengthResponse(Status.OK, "text/html; charset=utf-8",
                    new ByteArrayInputStream(indexHtml), indexHtml.length);
            r.addHeader("Cache-Control", "no-cache");
            return r;
        } catch (IOException e) {
            return text(Status.INTERNAL_ERROR, "页面加载失败");
        }
    }

    // ==================== 会话与状态 ====================

    private Response apiHello(IHTTPSession session) throws Exception {
        Map<String, String> p = session.getParms();
        String sid = p.get("sid");
        if (sid == null || sid.trim().isEmpty()) {
            sid = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        String ua = session.getHeaders().get("user-agent");
        TransferCenter.Device device = center.touchWeb(sid, ua, clientIp(session));
        JSONObject o = new JSONObject();
        o.put("sid", sid);
        o.put("name", device == null ? "网页设备" : device.name);
        o.put("server", "阿俊快传");
        o.put("app", false);
        return json(o);
    }

    private Response apiState(IHTTPSession session) throws Exception {
        String sid = session.getParms().get("sid");
        TransferCenter.Device me = center.touchWeb(sid, session.getHeaders().get("user-agent"),
                clientIp(session));
        center.touchApp();
        center.prune();

        JSONObject o = new JSONObject();
        o.put("sid", sid == null ? "" : sid);
        o.put("name", me == null ? "" : me.name);
        o.put("time", System.currentTimeMillis());

        JSONArray devices = new JSONArray();
        for (TransferCenter.Device d : center.devices()) {
            JSONObject j = new JSONObject();
            j.put("id", d.id);
            j.put("name", d.name);
            j.put("kind", d.kind);
            j.put("self", d.id.equals(sid));
            j.put("model", d.model == null ? "" : d.model);
            j.put("ip", displayIp(d));
            devices.put(j);
        }
        o.put("devices", devices);

        JSONArray inbox = new JSONArray();
        if (sid != null) {
            for (TransferCenter.Transfer t : center.inboxFor(sid)) {
                JSONObject j = itemJson(t);
                j.put("from", t.fromName);
                j.put("accepted", t.accepted);
                inbox.put(j);
            }
        }
        o.put("inbox", inbox);

        JSONArray outbox = new JSONArray();
        if (sid != null) {
            for (TransferCenter.Transfer t : center.outboxFor(sid)) {
                JSONObject j = itemJson(t);
                j.put("to", t.toName);
                j.put("state", t.delivered ? "delivered" : (t.progress > 0 ? "sending" : "waiting"));
                outbox.put(j);
            }
        }
        o.put("outbox", outbox);

        JSONArray files = new JSONArray();
        if (sid != null) {
            for (TransferCenter.Transfer t : center.deliveredFor(sid)) {
                files.put(itemJson(t));
            }
        }
        o.put("files", files);
        return json(o);
    }

    /** 网页退出时立即注销设备，比等 65 秒心跳超时体验好得多。 */
    private Response apiBye(IHTTPSession session) throws Exception {
        String sid = session.getParms().get("sid");
        if (sid != null) center.removeDeviceSoon(sid);
        return json(new JSONObject().put("ok", true));
    }

    /** 网页端给自己改名。 */
    private Response apiRename(IHTTPSession session) throws Exception {
        String sid = session.getParms().get("sid");
        String name = session.getParms().get("name");
        if (sid == null || name == null) {
            return errorJson(Status.BAD_REQUEST, "参数不完整");
        }
        String trimmed = name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 24) {
            return errorJson(Status.BAD_REQUEST, "名称需要 1-24 个字符");
        }
        center.touchWeb(sid, session.getHeaders().get("user-agent"), clientIp(session));
        center.renameDevice(sid, trimmed);
        TransferCenter.Device d = center.device(sid);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("name", d == null ? trimmed : d.name);
        return json(o);
    }

    private String displayIp(TransferCenter.Device d) {
        if (TransferCenter.APP_ID.equals(d.id)) {
            String ip = NetUtils.bestLanIp();
            return ip == null ? "" : ip;
        }
        return d.ip == null ? "" : d.ip;
    }

    private JSONObject itemJson(TransferCenter.Transfer t) throws Exception {
        JSONObject j = new JSONObject();
        j.put("id", t.id);
        j.put("name", t.name);
        j.put("size", t.size);
        j.put("mime", t.mime);
        j.put("image", t.isImage());
        j.put("progress", t.percent());
        j.put("delivered", t.delivered);
        return j;
    }

    // ==================== 分片上传 ====================

    private Response apiUploadInit(IHTTPSession session) throws Exception {
        JSONObject body = new JSONObject(readBody(session, MAX_JSON_BODY));
        String sid = body.optString("sid", "");
        String name = StorageHelper.sanitate(body.optString("name", ""));
        long size = body.optLong("size", -1);
        if (sid.isEmpty() || name.isEmpty() || size < 0) {
            return text(Status.BAD_REQUEST, "参数不完整");
        }
        center.touchWeb(sid, session.getHeaders().get("user-agent"), clientIp(session));
        cleanupStaleUploads();

        String key = md5(sid + "|" + name + "|" + size);
        Upload up = uploads.get(key);
        if (up == null) {
            up = new Upload();
            up.id = key;
            up.name = name;
            up.size = size;
            up.sid = sid;
            up.mime = MimeTypes.of(name);
            up.part = new File(center.stagingDir(), "up_" + key + ".part");
            uploads.put(key, up);
        }
        synchronized (up) {
            up.lastActive = System.currentTimeMillis();
            if (up.part.length() > size) {
                // 残留数据比目标文件还大，说明上一次写入异常，直接重来
                up.part.delete();
            }
        }
        long offset = up.part.length();
        JSONObject o = new JSONObject();
        o.put("uploadId", up.id);
        o.put("offset", offset);
        o.put("chunkSize", CHUNK_SIZE);
        o.put("done", offset >= size);
        return json(o);
    }

    private Response apiUploadChunk(IHTTPSession session) throws Exception {
        Map<String, String> p = session.getParms();
        String uploadId = p.get("uploadId");
        long offset = parseLong(p.get("offset"), -1);
        Upload up = uploadId == null ? null : uploads.get(uploadId);
        if (up == null) {
            drain(session);
            return errorJson(Status.NOT_FOUND, "上传会话已失效，请重新选择文件");
        }
        long contentLength = contentLength(session);
        if (contentLength < 0 || offset < 0) {
            drain(session);
            return errorJson(Status.BAD_REQUEST, "参数不完整");
        }

        synchronized (up) {
            up.lastActive = System.currentTimeMillis();
            long current = up.part.length();
            if (offset != current) {
                // 服务端已有进度和客户端不一致，告诉客户端应该从哪继续
                drain(session);
                JSONObject o = new JSONObject();
                o.put("offset", current);
                o.put("error", "offset mismatch");
                return json(Status.CONFLICT, o);
            }
            if (current + contentLength > up.size) {
                drain(session);
                return errorJson(Status.BAD_REQUEST, "数据超出文件大小");
            }
            RandomAccessFile raf = null;
            try {
                raf = new RandomAccessFile(up.part, "rw");
                raf.seek(current);
                InputStream in = session.getInputStream();
                byte[] buf = new byte[256 * 1024];
                long remaining = contentLength;
                while (remaining > 0) {
                    int want = (int) Math.min(buf.length, remaining);
                    int read = in.read(buf, 0, want);
                    if (read < 0) break;
                    raf.write(buf, 0, read);
                    remaining -= read;
                }
            } catch (IOException e) {
                Log.w(TAG, "分片写入中断：" + e.getMessage());
            } finally {
                if (raf != null) {
                    try {
                        raf.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            JSONObject o = new JSONObject();
            o.put("offset", up.part.length());
            return json(o);
        }
    }

    /** 清理长时间没有进展的上传会话，避免中断的上传把暂存空间占满。 */
    private void cleanupStaleUploads() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Upload> entry : uploads.entrySet()) {
            Upload up = entry.getValue();
            if (now - up.lastActive > 3 * 60 * 60 * 1000L) {
                uploads.remove(entry.getKey());
                synchronized (up) {
                    up.part.delete();
                }
            }
        }
    }

    private Response apiUploadCancel(IHTTPSession session) throws Exception {        String uploadId = session.getParms().get("uploadId");
        Upload up = uploadId == null ? null : uploads.remove(uploadId);
        if (up != null) {
            synchronized (up) {
                up.part.delete();
            }
        }
        return json(new JSONObject().put("ok", true));
    }

    private Response apiSend(IHTTPSession session) throws Exception {
        JSONObject body = new JSONObject(readBody(session, MAX_JSON_BODY));
        String sid = body.optString("sid", "");
        String uploadId = body.optString("uploadId", "");
        Upload up = uploads.get(uploadId);
        if (sid.isEmpty() || up == null) {
            return errorJson(Status.BAD_REQUEST, "上传信息不存在");
        }
        TransferCenter.Device from = center.device(sid);
        if (from == null) {
            return errorJson(Status.BAD_REQUEST, "会话已过期，请刷新页面");
        }

        long length;
        synchronized (up) {
            length = up.part.length();
        }
        if (length != up.size) {
            return errorJson(Status.BAD_REQUEST, "文件尚未上传完成");
        }

        List<String> targets = new ArrayList<>();
        JSONArray array = body.optJSONArray("targets");
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                String id = array.optString(i, "");
                if (!id.isEmpty() && !id.equals(sid) && center.device(id) != null) targets.add(id);
            }
        }
        if (targets.isEmpty()) {
            return errorJson(Status.BAD_REQUEST, "没有可用的目标设备");
        }

        File blob = new File(center.stagingDir(), "blob_" + up.id + "_" + System.nanoTime());
        synchronized (up) {
            if (blob.exists()) blob.delete();
            if (!up.part.renameTo(blob)) {
                copyFile(up.part, blob);
                up.part.delete();
            }
            uploads.remove(uploadId);
        }

        int count = center.publish(blob, up.name, up.mime, from.id, from.name, targets);
        JSONObject o = new JSONObject();
        o.put("ok", count > 0);
        o.put("count", count);
        return json(o);
    }

    // ==================== 下载（支持 Range 断点续传） ====================

    private Response apiDownload(IHTTPSession session) throws Exception {
        String id = session.getParms().get("id");
        TransferCenter.Transfer t = center.find(id);
        if (t == null || t.file == null || !t.file.exists()) {
            return text(Status.NOT_FOUND, "文件不存在或已被清理");
        }
        File file = t.file;
        long total = file.length();
        if (total == 0) {
            Response empty = newFixedLengthResponse(Status.OK, t.mime,
                    new ByteArrayInputStream(new byte[0]), 0);
            empty.addHeader("Content-Disposition", contentDisposition(t.name));
            return empty;
        }

        long start = 0;
        long end = total - 1;
        boolean partial = false;
        String range = session.getHeaders().get("range");
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring(6).trim();
            int comma = spec.indexOf(',');
            if (comma > 0) spec = spec.substring(0, comma);
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String s = spec.substring(0, dash).trim();
                    String e = spec.substring(dash + 1).trim();
                    if (s.isEmpty()) {
                        // bytes=-500 表示最后 500 字节
                        long suffix = Long.parseLong(e);
                        start = Math.max(0, total - suffix);
                    } else {
                        start = Long.parseLong(s);
                        if (!e.isEmpty()) end = Math.min(total - 1, Long.parseLong(e));
                    }
                    if (start > end || start >= total) {
                        Response r = text(Status.RANGE_NOT_SATISFIABLE, "范围无效");
                        r.addHeader("Content-Range", "bytes */" + total);
                        return r;
                    }
                    partial = true;
                } catch (NumberFormatException ignored) {
                    start = 0;
                    end = total - 1;
                    partial = false;
                }
            }
        }

        long length = end - start + 1;
        InputStream stream = new FileSliceStream(file, start, length, center, t);
        Response r = newFixedLengthResponse(partial ? Status.PARTIAL_CONTENT : Status.OK, t.mime, stream, length);
        r.addHeader("Accept-Ranges", "bytes");
        if (partial) {
            r.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + total);
        }
        r.addHeader("Content-Disposition", contentDisposition(t.name));
        r.addHeader("Cache-Control", "no-store");
        return r;
    }

    /** 从文件指定位置读取固定长度的流，读完自动回写进度。 */
    private static class FileSliceStream extends InputStream {
        private final RandomAccessFile raf;
        private final TransferCenter center;
        private final TransferCenter.Transfer transfer;
        private final long endOffset;
        private long remaining;
        private boolean finished;

        FileSliceStream(File file, long start, long length, TransferCenter center, TransferCenter.Transfer t)
                throws IOException {
            this.raf = new RandomAccessFile(file, "r");
            this.raf.seek(start);
            this.remaining = length;
            this.endOffset = start + length;
            this.center = center;
            this.transfer = t;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) {
                finish();
                return -1;
            }
            int read = raf.read(b, off, (int) Math.min(len, remaining));
            if (read < 0) {
                finish();
                return -1;
            }
            remaining -= read;
            if (remaining <= 0) finish();
            return read;
        }

        private void finish() {
            if (finished) return;
            finished = true;
            try {
                raf.close();
            } catch (IOException ignored) {
            }
            center.onBytesSent(transfer, endOffset);
        }

        @Override
        public void close() throws IOException {
            finish();
            super.close();
        }
    }

    private String contentDisposition(String fileName) {
        String ascii = fileName.replaceAll("[^\\x20-\\x7e]", "_").replace("\"", "_");
        String encoded;
        try {
            encoded = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            encoded = ascii;
        }
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    // ==================== 接收 / 拒绝 / 撤销 ====================

    private Response apiInboxAccept(IHTTPSession session) throws Exception {
        String sid = session.getParms().get("sid");
        TransferCenter.Transfer t = center.find(session.getParms().get("id"));
        if (t == null) return errorJson(Status.NOT_FOUND, "文件已不存在");
        if (!t.toId.equals(sid) && !TransferCenter.APP_ID.equals(sid)) {
            return errorJson(Status.FORBIDDEN, "无权操作");
        }
        t.accepted = true;
        center.notifyChanged();
        return json(new JSONObject().put("ok", true));
    }

    private Response apiInboxReject(IHTTPSession session) throws Exception {
        String sid = session.getParms().get("sid");
        TransferCenter.Transfer t = center.find(session.getParms().get("id"));
        if (t == null) return errorJson(Status.NOT_FOUND, "文件已不存在");
        if (!t.toId.equals(sid) && !TransferCenter.APP_ID.equals(sid)) {
            return errorJson(Status.FORBIDDEN, "无权操作");
        }
        center.reject(t);
        return json(new JSONObject().put("ok", true));
    }

    private Response apiOutboxCancel(IHTTPSession session) throws Exception {
        String sid = session.getParms().get("sid");
        TransferCenter.Transfer t = center.find(session.getParms().get("id"));
        if (t == null) return errorJson(Status.NOT_FOUND, "文件已不存在");
        if (!t.fromId.equals(sid) && !TransferCenter.APP_ID.equals(sid)) {
            return errorJson(Status.FORBIDDEN, "无权操作");
        }
        center.cancel(t);
        return json(new JSONObject().put("ok", true));
    }

    // ==================== 缩略图 ====================

    private Response apiThumb(IHTTPSession session) throws Exception {
        String id = session.getParms().get("id");
        TransferCenter.Transfer t = center.find(id);
        if (t == null || t.file == null || !t.file.exists()) {
            return text(Status.NOT_FOUND, "文件不存在");
        }
        if (!t.isImage()) return text(Status.NOT_FOUND, "不是图片");
        int width = (int) parseLong(session.getParms().get("w"), 320);
        width = Math.max(64, Math.min(1600, width));

        File cache = new File(thumbDir, t.id + "_" + width + ".jpg");
        if (!cache.exists() || cache.length() == 0) {
            if (!makeThumb(t.file, cache, width)) {
                return text(Status.INTERNAL_ERROR, "图片解析失败");
            }
        }
        try (InputStream in = new FileInputStream(cache)) {
            Response r = newFixedLengthResponse(Status.OK, "image/jpeg", in, cache.length());
            r.addHeader("Cache-Control", "public, max-age=3600");
            return r;
        }
    }

    private boolean makeThumb(File src, File out, int targetWidth) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(src.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0) return false;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= targetWidth * 2) sample *= 2;
            opts.inSampleSize = sample;

            Bitmap bitmap = BitmapFactory.decodeFile(src.getAbsolutePath(), opts);
            if (bitmap == null) return false;

            int w = bitmap.getWidth();
            int h = bitmap.getHeight();
            if (w > targetWidth) {
                int nh = Math.max(1, h * targetWidth / w);
                Bitmap scaled = Bitmap.createScaledBitmap(bitmap, targetWidth, nh, true);
                if (scaled != bitmap) bitmap.recycle();
                bitmap = scaled;
            }
            try (OutputStream os = new FileOutputStream(out)) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, os);
            }
            bitmap.recycle();
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "缩略图生成失败", e);
            return false;
        }
    }

    // ==================== 工具 ====================

    private String clientIp(IHTTPSession session) {
        String ip = session.getRemoteIpAddress();
        if (ip == null) ip = session.getHeaders().get("remote-addr");
        return ip == null ? "" : ip;
    }

    /**
     * 读走并丢弃请求体。
     * 出错提前返回时如果不把 body 读完，keep-alive 的残留数据会被当成下一个请求，
     * 表现为「传着传着就乱了」。
     */
    private void drain(IHTTPSession session) {
        long length = contentLength(session);
        if (length <= 0) return;
        long remaining = Math.min(length, 16L * 1024 * 1024);
        try {
            InputStream in = session.getInputStream();
            byte[] buf = new byte[64 * 1024];
            while (remaining > 0) {
                int read = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (read < 0) break;
                remaining -= read;
            }
        } catch (IOException ignored) {
        }
    }

    private long contentLength(IHTTPSession session) {        String value = session.getHeaders().get("content-length");
        if (value == null) return -1;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private String readBody(IHTTPSession session, int max) throws IOException {
        long length = contentLength(session);
        if (length <= 0) return "{}";
        if (length > max) {
            drain(session);
            throw new IllegalArgumentException("请求内容过大");
        }
        int size = (int) length;
        byte[] buf = new byte[size];
        InputStream in = session.getInputStream();
        int offset = 0;
        while (offset < size) {
            int read = in.read(buf, offset, size - offset);
            if (read < 0) break;
            offset += read;
        }
        return new String(buf, 0, offset, StandardCharsets.UTF_8);
    }

    private static long parseLong(String value, long def) {
        if (value == null) return def;
        try {
            return Long.parseLong(value.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private Response json(JSONObject o) {
        return json(Status.OK, o);
    }

    private Response json(Status status, JSONObject o) {
        byte[] bytes = o.toString().getBytes(StandardCharsets.UTF_8);
        Response r = newFixedLengthResponse(status, "application/json; charset=utf-8",
                new ByteArrayInputStream(bytes), bytes.length);
        r.addHeader("Cache-Control", "no-store");
        return r;
    }

    private Response errorJson(Status status, String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", message);
            return json(status, o);
        } catch (Exception e) {
            return text(status, message);
        }
    }

    private Response text(Status status, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Response r = newFixedLengthResponse(status, "text/plain; charset=utf-8",
                new ByteArrayInputStream(bytes), bytes.length);
        r.addHeader("Cache-Control", "no-store");
        return r;
    }

    private static String md5(String input) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[256 * 1024];
            int len;
            while ((len = in.read(buf)) != -1) out.write(buf, 0, len);
            out.flush();
        }
    }
}
