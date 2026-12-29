package com.yibo.dualspace;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 诊断日志：内存环形缓冲 + 持久化最近约 200 条。
 * 用户在「设置 → 诊断」里可以查看/复制，方便反馈问题时定位
 * 通道在哪一步失败。只记录操作类型与结果，不记录账号等隐私。
 */
final class DiagLog {
    private static final String TAG = "DualSpace";
    private static final int MAX_LINES = 200;
    private static final ArrayDeque<String> LINES = new ArrayDeque<String>();
    private static Context appContext;

    private DiagLog() {
    }

    static synchronized void init(Context context) {
        if (appContext == null) {
            appContext = context.getApplicationContext();
            try {
                String saved = prefs().getString(Proto.PREF_DIAG_LOG, "");
                if (saved != null && saved.length() > 0) {
                    for (String line : saved.split("\n")) {
                        if (line.length() > 0) {
                            LINES.addLast(line);
                        }
                    }
                    trim();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static long lastPersistMs;
    private static String lastEvent;
    private static int lastRepeat;

    static synchronized void log(String event) {
        String clean = event == null ? ""
                : event.replace('\n', ' ').replace('\r', ' ');
        if (clean.length() > 300) {
            clean = clean.substring(0, 300);
        }
        String time = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT)
                .format(new Date());
        // v3.1: 连续相同事件合并计数，失败轮询不挤掉关键日志。
        if (clean.equals(lastEvent) && !LINES.isEmpty()) {
            lastRepeat++;
            LINES.removeLast();
            LINES.addLast(time + " " + clean + " ×" + lastRepeat);
        } else {
            lastEvent = clean;
            lastRepeat = 1;
            LINES.addLast(time + " " + clean);
        }
        trim();
        Log.i(TAG, clean);
        long now = System.currentTimeMillis();
        if (now - lastPersistMs > 2000) {
            lastPersistMs = now;
            persist();
        }
    }

    private static void trim() {
        while (LINES.size() > MAX_LINES) {
            LINES.removeFirst();
        }
    }

    private static SharedPreferences prefs() {
        return appContext.getSharedPreferences(Proto.PREFS, Context.MODE_PRIVATE);
    }

    private static void persist() {
        if (appContext == null) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder();
            for (String line : LINES) {
                sb.append(line).append('\n');
            }
            prefs().edit().putString(Proto.PREF_DIAG_LOG, sb.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 关键节点强制落盘（双开开始/结束），进程被杀也不丢。 */
    static synchronized void flush() {
        lastPersistMs = System.currentTimeMillis();
        persist();
    }

    static synchronized String dump() {
        if (LINES.isEmpty()) {
            return "（暂无日志）";
        }
        StringBuilder sb = new StringBuilder();
        for (String line : LINES) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    static synchronized void clear() {
        LINES.clear();
        lastEvent = null;
        lastRepeat = 0;
        persist();
    }
}
