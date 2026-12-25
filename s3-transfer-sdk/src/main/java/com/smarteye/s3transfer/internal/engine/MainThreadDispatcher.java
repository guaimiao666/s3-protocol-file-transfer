package com.smarteye.s3transfer.internal.engine;

import android.os.Handler;
import android.os.Looper;

/**
 * 将监听回调统一派发到 Android 主线程（UI 线程）。
 */
public final class MainThreadDispatcher implements CallbackDispatcher {

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    public void dispatch(Runnable runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run();
        } else {
            mainHandler.post(runnable);
        }
    }
}
