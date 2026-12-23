package com.example.crash;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Installs a process-wide uncaught-exception handler. On a crash it saves the stack trace to
 * files/last_crash.txt and opens CrashReportActivity (separate ":crash" process, plain Views)
 * so the real error is visible even when the main app cannot start.
 *
 * Everything here is wrapped in try/catch: the reporter must never be the cause of a crash.
 */
public final class CrashReporter {

    public static final String CRASH_FILE_NAME = "last_crash.txt";
    public static final String EXTRA_REPORT = "com.example.crash.EXTRA_REPORT";
    public static final String CRASH_ACTIVITY_CLASS = "com.example.crash.CrashReportActivity";
    public static final String MAIN_ACTIVITY_CLASS = "com.example.MainActivity";
    private static final int MAX_EXTRA_CHARS = 90000;

    private static volatile boolean handling = false;

    private CrashReporter() {
    }

    public static void install(final Context context) {
        try {
            // Only on a real Android runtime (ART reports "Dalvik"). Plain JVM / Robolectric tests are skipped.
            if (!"Dalvik".equals(System.getProperty("java.vm.name"))) {
                return;
            }
            String process = currentProcessName();
            if (process != null && process.endsWith(":crash")) {
                return; // never hook the crash-viewer process itself (avoids loops)
            }
            final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread thread, Throwable error) {
                    if (!handling) {
                        handling = true;
                        try {
                            report(context, thread, error);
                        } catch (Throwable ignored) {
                            // never fail inside the crash handler
                        }
                    }
                    if (previous != null) {
                        previous.uncaughtException(thread, error);
                    } else {
                        android.os.Process.killProcess(android.os.Process.myPid());
                        System.exit(10);
                    }
                }
            });
        } catch (Throwable ignored) {
            // never fail while installing
        }
    }

    private static void report(Context context, Thread thread, Throwable error) {
        String text = CrashFormatter.format(
                deviceHeader(context),
                thread == null ? "?" : thread.getName(),
                error);
        writeFile(new File(context.getFilesDir(), CRASH_FILE_NAME), text);

        Intent intent = new Intent();
        intent.setClassName(context.getPackageName(), CRASH_ACTIVITY_CLASS);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        intent.putExtra(EXTRA_REPORT, CrashFormatter.truncate(text, MAX_EXTRA_CHARS));
        context.startActivity(intent);
    }

    public static String deviceHeader(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("Time: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date())).append('\n');
        sb.append("Package: ").append(context.getPackageName());
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            sb.append("  version ").append(info.versionName);
        } catch (Throwable ignored) {
            // header only
        }
        sb.append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("ABIs: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
        Runtime rt = Runtime.getRuntime();
        sb.append("Heap: max ").append(rt.maxMemory() / (1024 * 1024)).append(" MB, used ")
                .append((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)).append(" MB\n");
        return sb.toString();
    }

    public static String readSavedReport(Context context) {
        File file = new File(context.getFilesDir(), CRASH_FILE_NAME);
        if (!file.isFile()) {
            return null;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] buf = new byte[(int) Math.min(file.length(), 400000L)];
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            return new String(buf, 0, read, "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
    }

    public static boolean deleteSavedReport(Context context) {
        File file = new File(context.getFilesDir(), CRASH_FILE_NAME);
        return !file.exists() || file.delete();
    }

    private static void writeFile(File file, String text) {
        Writer writer = null;
        try {
            writer = new OutputStreamWriter(new FileOutputStream(file, false), "UTF-8");
            writer.write(text);
            writer.flush();
        } catch (Throwable ignored) {
            // best effort
        } finally {
            if (writer != null) {
                try {
                    writer.close();
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
    }

    private static String currentProcessName() {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                return Application.getProcessName();
            }
            FileInputStream in = new FileInputStream("/proc/self/cmdline");
            try {
                byte[] buf = new byte[256];
                int n = in.read(buf);
                if (n <= 0) {
                    return null;
                }
                int len = 0;
                while (len < n && buf[len] != 0) {
                    len++;
                }
                return new String(buf, 0, len, "UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }
}
