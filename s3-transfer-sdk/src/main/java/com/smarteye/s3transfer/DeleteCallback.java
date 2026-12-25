package com.smarteye.s3transfer;

/**
 * 远端对象删除结果回调接口（在 Android 环境下默认切换回主线程执行）。
 */
public interface DeleteCallback {

    /** 远端对象删除成功（或对象原本已不存在，幂等视为成功）。 */
    void onSuccess();

    /** 删除失败时触发。 */
    void onError(S3Exception error);
}
