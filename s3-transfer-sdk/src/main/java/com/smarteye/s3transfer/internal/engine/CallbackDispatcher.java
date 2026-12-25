package com.smarteye.s3transfer.internal.engine;

/**
 * 回调线程分发器接口。
 */
public interface CallbackDispatcher {
    void dispatch(Runnable runnable);
}
