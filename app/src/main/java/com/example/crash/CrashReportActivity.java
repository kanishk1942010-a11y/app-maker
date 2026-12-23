package com.example.crash;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Shows the last crash. Runs in its own ":crash" process and uses only plain Android Views and
 * no app classes, so it still opens when the main app is broken. It is also reachable from a
 * second launcher icon ("ZIP2APK Log") that shows files/last_crash.txt.
 */
public class CrashReportActivity extends Activity {

    private TextView body;
    private String currentText = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        currentText = buildText();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setPadding(dp(12), dp(12), dp(12), dp(12));

        TextView title = new TextView(this);
        title.setText("ZIP2APK crash log");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title, new LinearLayout.LayoutParams(-1, -2));

        TextView hint = new TextView(this);
        hint.setText("Copy ya Share dabake ye text bhej do. Text par long-press karke select bhi kar sakte ho.");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(-1, -2);
        hintLp.topMargin = dp(4);
        hintLp.bottomMargin = dp(8);
        root.addView(hint, hintLp);

        ScrollView scroll = new ScrollView(this);
        body = new TextView(this);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        body.setTextIsSelectable(true);
        body.setText(currentText);
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.addView(makeButton("Copy", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyToClipboard();
            }
        }));
        buttons.addView(makeButton("Share", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                share();
            }
        }));
        buttons.addView(makeButton("Open app", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openMainApp();
            }
        }));
        buttons.addView(makeButton("Clear", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                CrashReporter.deleteSavedReport(CrashReportActivity.this);
                currentText = "Log clear ho gaya.";
                body.setText(currentText);
            }
        }));
        LinearLayout.LayoutParams buttonsLp = new LinearLayout.LayoutParams(-1, -2);
        buttonsLp.topMargin = dp(8);
        root.addView(buttons, buttonsLp);

        setContentView(root);
    }

    private String buildText() {
        StringBuilder sb = new StringBuilder();
        String fromIntent = getIntent() == null ? null : getIntent().getStringExtra(CrashReporter.EXTRA_REPORT);
        String saved = (fromIntent != null && !fromIntent.isEmpty()) ? fromIntent : CrashReporter.readSavedReport(this);
        if (saved == null || saved.isEmpty()) {
            sb.append("Koi saved crash log nahi mila.\n\n");
            sb.append("Agar app abhi bhi khulte hi band ho jaati hai to neeche 'Process exit history' dekho.\n");
        } else {
            sb.append(saved);
            if (!saved.endsWith("\n")) {
                sb.append('\n');
            }
        }
        sb.append("\n--- Process exit history (Android 11+) ---\n");
        sb.append(exitHistory());
        return sb.toString();
    }

    private String exitHistory() {
        if (Build.VERSION.SDK_INT < 30) {
            return "(Android 11 se pehle ye history available nahi hoti)\n";
        }
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            List<ApplicationExitInfo> list = am.getHistoricalProcessExitReasons(getPackageName(), 0, 6);
            if (list == null || list.isEmpty()) {
                return "(koi record nahi)\n";
            }
            StringBuilder sb = new StringBuilder();
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            for (ApplicationExitInfo info : list) {
                sb.append(fmt.format(new Date(info.getTimestamp())))
                        .append("  process=").append(info.getProcessName())
                        .append("  reason=").append(reasonName(info.getReason()))
                        .append("  status=").append(info.getStatus());
                String desc = info.getDescription();
                if (desc != null && !desc.isEmpty()) {
                    sb.append("  desc=").append(desc);
                }
                sb.append('\n');
                if (info.getReason() == 6) { // ANR: the trace is plain text
                    sb.append(readTrace(info));
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "(exit history padh nahi paaye: " + t + ")\n";
        }
    }

    private String readTrace(ApplicationExitInfo info) {
        InputStream in = null;
        try {
            in = info.getTraceInputStream();
            if (in == null) {
                return "";
            }
            byte[] buf = new byte[6000];
            int n = in.read(buf);
            if (n <= 0) {
                return "";
            }
            return "  ANR trace (first 6000 bytes):\n" + new String(buf, 0, n, "UTF-8") + "\n";
        } catch (Throwable t) {
            return "";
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

    private static String reasonName(int reason) {
        switch (reason) {
            case 0: return "UNKNOWN";
            case 1: return "EXIT_SELF";
            case 2: return "SIGNALED";
            case 3: return "LOW_MEMORY";
            case 4: return "CRASH (Java exception)";
            case 5: return "CRASH_NATIVE (native crash)";
            case 6: return "ANR (app not responding)";
            case 7: return "INITIALIZATION_FAILURE";
            case 8: return "PERMISSION_CHANGE";
            case 9: return "EXCESSIVE_RESOURCE_USAGE";
            case 10: return "USER_REQUESTED";
            case 11: return "USER_STOPPED";
            case 12: return "DEPENDENCY_DIED";
            case 13: return "OTHER";
            case 14: return "FREEZER";
            case 15: return "PACKAGE_STATE_CHANGE";
            case 16: return "PACKAGE_UPDATED";
            default: return "CODE_" + reason;
        }
    }

    private void copyToClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("ZIP2APK crash log", currentText));
            Toast.makeText(this, "Copy ho gaya", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "Copy fail: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void share() {
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, "ZIP2APK crash log");
            send.putExtra(Intent.EXTRA_TEXT, CrashFormatter.truncate(currentText, 90000));
            startActivity(Intent.createChooser(send, "Share crash log"));
        } catch (Throwable t) {
            Toast.makeText(this, "Share fail: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void openMainApp() {
        try {
            Intent launch = new Intent();
            launch.setClassName(getPackageName(), CrashReporter.MAIN_ACTIVITY_CLASS);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(launch);
        } catch (Throwable t) {
            Toast.makeText(this, "App nahi khul paayi: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private Button makeButton(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        lp.setMargins(dp(2), 0, dp(2), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
}
