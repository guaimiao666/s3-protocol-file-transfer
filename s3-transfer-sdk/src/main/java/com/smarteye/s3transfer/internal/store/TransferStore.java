package com.smarteye.s3transfer.internal.store;

import com.smarteye.s3transfer.TransferTask;

import java.util.List;

/**
 * 传输任务（上传/下载）与分片元数据持久化存储接口。
 */
public interface TransferStore {

    void saveTask(TransferTask task);

    TransferTask getTask(String taskId);

    List<TransferTask> getAllTasks();

    void deleteTask(String taskId);

    void replaceParts(String taskId, List<PartRecord> parts);

    void markPartCompleted(String taskId, int partNumber, String eTag);

    List<PartRecord> getParts(String taskId);

    void deleteParts(String taskId);
}
