package com.example;

import android.app.Application;
import android.content.Context;

import com.example.crash.CrashReporter;

/**
 * Installs the crash reporter as early as possible (before content providers and activities),
 * so a crash during app start-up shows a readable error screen instead of the app just closing.
 */
public class Zip2ApkApplication extends Application {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        CrashReporter.install(this);
    }
}
