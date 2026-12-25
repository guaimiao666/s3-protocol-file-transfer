package com.smarteye.s3transfer;

/**
 * 上传任务事件监听接口。
 *
 * <p>在 Android 环境下，所有回调默认切换回主线程（UI 线程）执行，
 * 调用方可直接更新进度条、文本或列表。</p>
 */
public interface TransferListener {

    /** 任务状态发生变化时触发（如 WAITING -> UPLOADING -> PAUSED）。 */
    void onStateChanged(TransferTask task);

    /** 上传进度变化时触发（内部已做约 100ms 节流，避免频繁刷新 UI）。 */
    void onProgressChanged(TransferTask task, long uploadedBytes, long totalBytes);

    /** 任务全部上传完成（分片已成功合并）时触发。 */
    void onCompleted(TransferTask task);

    /** 任务发生错误并进入 FAILED 状态时触发。 */
    void onError(TransferTask task, S3Exception error);
}
