package com.smarteye.s3transfer.internal.util;

import android.util.Log;

/**
 * SDK 内部日志工具。在纯 JVM 单元测试环境中自动降级避免调用 Android Stub 抛异常。
 */
public final class S3Log {

    private static final String TAG = "SmartEyeS3";
    private static volatile boolean enabled = true;

    private S3Log() {
    }

    public static void setEnabled(boolean isEnabled) {
        enabled = isEnabled;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void d(String message) {
        if (!enabled) {
            return;
        }
        try {
            Log.d(TAG, message);
        } catch (Throwable ignored) {
            // Plain JVM unit test environment
        }
    }

    public static void w(String message) {
        if (!enabled) {
            return;
        }
        try {
            Log.w(TAG, message);
        } catch (Throwable ignored) {
            // Plain JVM unit test environment
        }
    }

    public static void w(String message, Throwable tr) {
        if (!enabled) {
            return;
        }
        try {
            Log.w(TAG, message, tr);
        } catch (Throwable ignored) {
            // Plain JVM unit test environment
        }
    }

    public static void e(String message, Throwable tr) {
        if (!enabled) {
            return;
        }
        try {
            Log.e(TAG, message, tr);
        } catch (Throwable ignored) {
            // Plain JVM unit test environment
        }
    }
}
