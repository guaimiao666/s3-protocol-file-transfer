package com.smarteye.s3transfer;

/**
 * 传输任务生命周期状态枚举（上传与下载共用）。
 */
public enum TransferState {
    /** 已创建，尚未开始执行。 */
    PENDING,
    /** 已提交到调度队列，等待工作线程执行。 */
    WAITING,
    /** 正在上传中（初始化、分片上传或合并中）。 */
    UPLOADING,
    /** 正在下载中（获取元信息、并发 Range 分片下载或落盘校验中）。 */
    DOWNLOADING,
    /** 已暂停，保留 UploadId（或临时文件）与已完成分片信息，可随时调用 resume 继续传输。 */
    PAUSED,
    /** 传输已完成。 */
    COMPLETED,
    /** 传输失败（可在排除问题或网络恢复后调用 resume 重试）。 */
    FAILED,
    /** 已取消（不可再恢复）。 */
    CANCELED;

    /**
     * 是否为不可逆的终态。
     */
    public boolean isTerminal() {
        return this == COMPLETED || this == CANCELED;
    }

    /**
     * 是否正在运行或等待运行。
     */
    public boolean isActive() {
        return this == WAITING || this == UPLOADING || this == DOWNLOADING;
    }
}
