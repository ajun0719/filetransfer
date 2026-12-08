package com.ajun.filetransfer;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 传输历史（本地持久化）。 */
public final class HistoryStore {

    public static final int IN = 1;
    public static final int OUT = -1;

    private static final String PREF = "history_v2";
    private static final String KEY = "records";
    private static final int MAX_RECORDS = 300;

    public static class Record {
        public int direction; // 1 接收，-1 发送
        public String name;
        public long size;
        public String peer;
        public long time;
    }

    private HistoryStore() {
    }

    public static void add(Context context, int direction, String name, long size, String peer) {
        if (name == null) return;
        try {
            JSONArray array = new JSONArray(context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getString(KEY, "[]"));
            JSONObject o = new JSONObject();
            o.put("d", direction);
            o.put("n", name);
            o.put("s", size);
            o.put("p", peer == null ? "" : peer);
            o.put("t", System.currentTimeMillis());
            array.put(o);

            if (array.length() > MAX_RECORDS) {
                JSONArray trimmed = new JSONArray();
                for (int i = array.length() - MAX_RECORDS; i < array.length(); i++) {
                    trimmed.put(array.get(i));
                }
                array = trimmed;
            }
            prefs(context).edit().putString(KEY, array.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public static List<Record> all(Context context) {
        List<Record> list = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs(context).getString(KEY, "[]"));
            for (int i = array.length() - 1; i >= 0; i--) {
                JSONObject o = array.optJSONObject(i);
                if (o == null) continue;
                Record r = new Record();
                r.direction = o.optInt("d", 1);
                r.name = o.optString("n", "");
                r.size = o.optLong("s", 0);
                r.peer = o.optString("p", "");
                r.time = o.optLong("t", 0);
                list.add(r);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static void clear(Context context) {
        prefs(context).edit().remove(KEY).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 今天 / 昨天 / 3月5日 */
    public static String dayLabel(long time) {
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(time);
        if (sameDay(now, then)) return "今天";
        now.add(Calendar.DAY_OF_YEAR, -1);
        if (sameDay(now, then)) return "昨天";
        return new SimpleDateFormat("M月d日", Locale.getDefault()).format(new Date(time));
    }

    public static String timeLabel(long time) {
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(time));
    }

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }
}
