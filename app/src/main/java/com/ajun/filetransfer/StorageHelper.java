package com.ajun.filetransfer;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 接收文件的落盘逻辑。
 * Android 10 及以上走 MediaStore（文件会出现在「下载/阿俊快传」里，无需存储权限）；
 * Android 9 及以下走公共下载目录 + 存储权限。
 */
public final class StorageHelper {

    public interface Progress {
        void onProgress(long done, long total);
    }

    public static class Saved {
        public String path;     // 展示给用户看的路径
        public String fileName; // 实际保存的文件名
        public Uri uri;
    }

    private StorageHelper() {
    }

    public static String sanitate(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "file_" + System.currentTimeMillis();
        }
        String n = name.replace('\\', '_').replace('/', '_').replace(":", "_");
        n = n.replaceAll("[\\p{Cntrl}]", "");
        if (n.length() > 120) {
            String ext = MimeTypes.extension(n);
            String base = n.substring(0, 110);
            n = ext.isEmpty() ? base : base + "." + ext;
        }
        return n.trim().isEmpty() ? "file_" + System.currentTimeMillis() : n;
    }

    /** 检查目标下载目录所在分区剩余空间是否够用。 */
    public static void ensureSpace(Context context, long needBytes) throws IOException {
        try {
            StatFs stat = new StatFs(Environment.getDataDirectory().getAbsolutePath());
            long free = stat.getAvailableBytes();
            if (needBytes > 0 && free < needBytes + 16L * 1024 * 1024) {
                throw new IOException("手机存储空间不足，剩余 " + NetUtils.size(free));
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception ignored) {
        }
    }

    public static Saved save(Context context, File src, String fileName, String folderName, Progress progress)
            throws IOException {
        String safeName = sanitate(fileName);
        String mime = MimeTypes.of(safeName);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return saveWithMediaStore(context, src, safeName, mime, folderName, progress);
        }
        return saveLegacy(src, safeName, folderName, progress);
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private static Saved saveWithMediaStore(Context context, File src, String name, String mime,
                                            String folder, Progress progress) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String relPath = Environment.DIRECTORY_DOWNLOADS + "/" + (folder == null || folder.isEmpty() ? "阿俊快传" : folder) + "/";
        String finalName = uniqueMediaName(resolver, relPath, name);

        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, finalName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri uri;
        try {
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        } catch (Exception e) {
            uri = null;
        }
        if (uri == null) {
            return saveToAppDir(context, src, name, folder, progress);
        }

        boolean ok = false;
        try (OutputStream out = resolver.openOutputStream(uri, "w")) {
            if (out == null) throw new IOException("无法写入系统下载目录");
            copy(src, out, progress);
            ok = true;
        } finally {
            if (!ok) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Exception ignored) {
                }
            }
        }

        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        try {
            resolver.update(uri, done, null, null);
        } catch (Exception ignored) {
        }

        Saved saved = new Saved();
        saved.uri = uri;
        saved.fileName = finalName;
        saved.path = "下载/" + (folder == null || folder.isEmpty() ? "阿俊快传" : folder) + "/" + finalName;
        return saved;
    }

    /** MediaStore 不可用时的兜底：App 私有外部目录，可通过分享导出。 */
    private static Saved saveToAppDir(Context context, File src, String name, String folder, Progress progress)
            throws IOException {
        File dir = new File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                folder == null || folder.isEmpty() ? "阿俊快传" : folder);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建保存目录");
        File dest = uniqueFile(dir, name);
        try (OutputStream out = new FileOutputStream(dest)) {
            copy(src, out, progress);
        }
        Saved saved = new Saved();
        saved.fileName = dest.getName();
        saved.path = dest.getAbsolutePath();
        saved.uri = Uri.fromFile(dest);
        return saved;
    }

    private static Saved saveLegacy(File src, String name, String folder, Progress progress) throws IOException {
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                folder == null || folder.isEmpty() ? "阿俊快传" : folder);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建保存目录");
        File dest = uniqueFile(dir, name);
        try (OutputStream out = new FileOutputStream(dest)) {
            copy(src, out, progress);
        }
        Saved saved = new Saved();
        saved.fileName = dest.getName();
        saved.path = dest.getAbsolutePath();
        saved.uri = Uri.fromFile(dest);
        return saved;
    }

    private static void copy(File src, OutputStream out, Progress progress) throws IOException {
        long total = src.length();
        long done = 0;
        try (InputStream in = new FileInputStream(src)) {
            byte[] buf = new byte[256 * 1024];
            int len;
            while ((len = in.read(buf)) != -1) {
                out.write(buf, 0, len);
                done += len;
                if (progress != null) progress.onProgress(done, total);
            }
            out.flush();
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private static String uniqueMediaName(ContentResolver resolver, String relPath, String name) {
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        String candidate = name;
        for (int i = 1; i < 500; i++) {
            if (!mediaNameExists(resolver, relPath, candidate)) return candidate;
            candidate = base + " (" + i + ")" + ext;
        }
        return base + "_" + System.currentTimeMillis() + ext;
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private static boolean mediaNameExists(ContentResolver resolver, String relPath, String name) {
        Cursor cursor = null;
        try {
            cursor = resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    new String[]{relPath, name}, null);
            return cursor != null && cursor.moveToFirst();
        } catch (Exception e) {
            return false;
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 500; i++) {
            File candidate = new File(dir, base + " (" + i + ")" + ext);
            if (!candidate.exists()) return candidate;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }
}
