package com.example.crash;

import java.io.PrintWriter;
import java.io.StringWriter;

/** Pure-Java helpers (no Android dependencies) so they can be unit-tested on a plain JVM. */
public final class CrashFormatter {

    private CrashFormatter() {
    }

    public static String format(String header, String threadName, Throwable error) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== ZIP2APK CRASH REPORT ===\n");
        if (header != null) {
            sb.append(header).append('\n');
        }
        sb.append("Thread: ").append(threadName).append('\n');
        sb.append("Root cause: ").append(rootCauseSummary(error)).append("\n\n");
        sb.append(stackTrace(error));
        return sb.toString();
    }

    public static String stackTrace(Throwable error) {
        if (error == null) {
            return "(no throwable)\n";
        }
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        error.printStackTrace(pw);
        pw.flush();
        return sw.toString();
    }

    public static String rootCauseSummary(Throwable error) {
        if (error == null) {
            return "(unknown)";
        }
        Throwable cur = error;
        int depth = 0;
        while (cur.getCause() != null && cur.getCause() != cur && depth < 20) {
            cur = cur.getCause();
            depth++;
        }
        String msg = cur.getMessage();
        return cur.getClass().getName() + (msg == null || msg.isEmpty() ? "" : ": " + msg);
    }

    public static String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "\n...[truncated " + (text.length() - maxChars) + " chars; full text is in last_crash.txt]";
    }
}
