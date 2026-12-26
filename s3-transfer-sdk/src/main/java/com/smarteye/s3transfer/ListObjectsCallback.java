package com.smarteye.s3transfer;

/**
 * 存储桶对象列表查询结果回调接口（在 Android 环境下默认切换回主线程执行）。
 */
public interface ListObjectsCallback {

    /** 列举成功时触发。 */
    void onSuccess(ListObjectsResult result);

    /** 列举失败时触发。 */
    void onError(S3Exception error);
}
