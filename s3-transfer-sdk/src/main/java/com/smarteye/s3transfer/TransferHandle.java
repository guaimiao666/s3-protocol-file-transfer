package com.smarteye.s3transfer;

/**
 * 传输任务控制句柄（上传与下载共用）。
 *
 * <p>调用 {@link S3TransferManager#upload(UploadRequest, TransferListener)} 或
 * {@link S3TransferManager#download(DownloadRequest, TransferListener)} 后返回，
 * 可通过它直接控制该任务的暂停、恢复、取消以及查询最新快照。</p>
 */
public final class TransferHandle {

    private final String taskId;
    private final S3TransferManager manager;

    TransferHandle(String taskId, S3TransferManager manager) {
        this.taskId = taskId;
        this.manager = manager;
    }

    /** 获取全局唯一任务 ID（可用于持久化或重启后恢复）。 */
    public String getTaskId() {
        return taskId;
    }

    /** 暂停当前任务（立即中止网络请求；上传保留 UploadId、下载保留 .s3tmp 临时文件与已完成分片）。 */
    public void pause() {
        manager.pause(taskId);
    }

    /** 恢复当前任务（复用之前绑定的监听器）。 */
    public void resume() {
        manager.resume(taskId, null);
    }

    /** 恢复当前任务并更新监听器。 */
    public void resume(TransferListener listener) {
        manager.resume(taskId, listener);
    }

    /** 取消当前任务（中止网络请求；上传通知服务端 AbortMultipartUpload 清理碎片，下载删除 .s3tmp 临时文件）。 */
    public void cancel() {
        manager.cancel(taskId);
    }

    /** 获取任务最新快照；若任务已被删除则返回 {@code null}。 */
    public TransferTask getTask() {
        return manager.getTask(taskId);
    }
}
