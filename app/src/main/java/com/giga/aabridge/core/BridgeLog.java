package com.giga.aabridge.core;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 极简日志：logcat 一行 + 内存环形缓冲，自检页直接 dump 出来看。 */
public final class BridgeLog {

    public static final String TAG = "AABRIDGE";

    public interface Sink {
        void onLine(String line);
    }

    private static final List<String> LINES = new ArrayList<>();
    private static final SimpleDateFormat FMT =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA);
    private static Sink sink;

    private BridgeLog() {
    }

    public static void setSink(Sink s) {
        sink = s;
    }

    public static void i(String msg) {
        String line = FMT.format(new Date()) + " " + msg;
        Log.i(TAG, line);
        synchronized (LINES) {
            LINES.add(line);
            if (LINES.size() > 300) {
                LINES.remove(0);
            }
        }
        Sink s = sink;
        if (s != null) {
            s.onLine(line);
        }
    }

    public static String dump() {
        synchronized (LINES) {
            StringBuilder sb = new StringBuilder();
            for (String s : LINES) {
                sb.append(s).append('\n');
            }
            return sb.toString();
        }
    }
}
