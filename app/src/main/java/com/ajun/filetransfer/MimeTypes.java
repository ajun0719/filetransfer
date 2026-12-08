package com.ajun.filetransfer;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** 常见文件类型的 MIME 与图标类型判断。 */
public final class MimeTypes {

    private static final Map<String, String> MAP = new HashMap<>();

    static {
        put("jpg", "image/jpeg"); put("jpeg", "image/jpeg"); put("png", "image/png");
        put("gif", "image/gif"); put("webp", "image/webp"); put("bmp", "image/bmp");
        put("heic", "image/heic"); put("heif", "image/heif"); put("svg", "image/svg+xml");
        put("mp4", "video/mp4"); put("mov", "video/quicktime"); put("mkv", "video/x-matroska");
        put("avi", "video/x-msvideo"); put("webm", "video/webm"); put("3gp", "video/3gpp");
        put("mp3", "audio/mpeg"); put("m4a", "audio/mp4"); put("wav", "audio/wav");
        put("flac", "audio/flac"); put("ogg", "audio/ogg"); put("aac", "audio/aac");
        put("pdf", "application/pdf"); put("txt", "text/plain"); put("md", "text/markdown");
        put("html", "text/html"); put("htm", "text/html"); put("css", "text/css");
        put("js", "text/javascript"); put("json", "application/json"); put("xml", "application/xml");
        put("csv", "text/csv"); put("zip", "application/zip"); put("rar", "application/x-rar-compressed");
        put("7z", "application/x-7z-compressed"); put("tar", "application/x-tar");
        put("gz", "application/gzip"); put("apk", "application/vnd.android.package-archive");
        put("exe", "application/vnd.microsoft.portable-executable");
        put("doc", "application/msword");
        put("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        put("xls", "application/vnd.ms-excel");
        put("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        put("ppt", "application/vnd.ms-powerpoint");
        put("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation");
        put("epub", "application/epub+zip");
    }

    private static void put(String ext, String mime) {
        MAP.put(ext, mime);
    }

    private MimeTypes() {
    }

    public static String of(String fileName) {
        String ext = extension(fileName);
        String mime = MAP.get(ext);
        return mime == null ? "application/octet-stream" : mime;
    }

    public static String extension(String fileName) {
        if (fileName == null) return "";
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) return "";
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static boolean isImage(String fileName) {
        String ext = extension(fileName);
        return ext.equals("jpg") || ext.equals("jpeg") || ext.equals("png") || ext.equals("gif")
                || ext.equals("webp") || ext.equals("bmp") || ext.equals("heic") || ext.equals("heif");
    }

    public static boolean isVideo(String fileName) {
        String ext = extension(fileName);
        return ext.equals("mp4") || ext.equals("mov") || ext.equals("mkv") || ext.equals("avi")
                || ext.equals("webm") || ext.equals("3gp");
    }

    public static boolean isAudio(String fileName) {
        String ext = extension(fileName);
        return ext.equals("mp3") || ext.equals("m4a") || ext.equals("wav") || ext.equals("flac")
                || ext.equals("ogg") || ext.equals("aac");
    }

    /** 用文字图标表示文件类别，避免引入额外图片资源。 */
    public static String glyph(String fileName) {
        if (isImage(fileName)) return "🖼";
        if (isVideo(fileName)) return "🎬";
        if (isAudio(fileName)) return "🎵";
        String ext = extension(fileName);
        if (ext.equals("zip") || ext.equals("rar") || ext.equals("7z") || ext.equals("tar") || ext.equals("gz")) {
            return "🗜";
        }
        if (ext.equals("pdf")) return "📕";
        if (ext.equals("doc") || ext.equals("docx")) return "📄";
        if (ext.equals("xls") || ext.equals("xlsx") || ext.equals("csv")) return "📊";
        if (ext.equals("ppt") || ext.equals("pptx")) return "📽";
        if (ext.equals("apk")) return "🤖";
        if (ext.equals("txt") || ext.equals("md") || ext.equals("log")) return "📝";
        return "📦";
    }
}
