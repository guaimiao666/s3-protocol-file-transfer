package com.smarteye.s3transfer.internal.store;

import com.smarteye.s3transfer.TransferState;
import com.smarteye.s3transfer.TransferTask;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内存存储实现（主要用于单元测试，或无需落盘的临时场景）。
 */
public final class InMemoryTransferStore implements TransferStore {

    private final Map<String, TransferTask> tasks = new LinkedHashMap<>();
    private final Map<String, Map<Integer, PartRecord>> parts = new LinkedHashMap<>();

    @Override
    public synchronized void saveTask(TransferTask task) {
        tasks.put(task.getTaskId(), task);
    }

    @Override
    public synchronized TransferTask getTask(String taskId) {
        return tasks.get(taskId);
    }

    @Override
    public synchronized List<TransferTask> getAllTasks() {
        List<TransferTask> list = new ArrayList<>(tasks.values());
        Collections.sort(list, new Comparator<TransferTask>() {
            @Override
            public int compare(TransferTask a, TransferTask b) {
                return Long.compare(b.getCreatedAt(), a.getCreatedAt());
            }
        });
        return list;
    }

    @Override
    public synchronized void deleteTask(String taskId) {
        tasks.remove(taskId);
        parts.remove(taskId);
    }

    @Override
    public synchronized void replaceParts(String taskId, List<PartRecord> partList) {
        Map<Integer, PartRecord> map = new LinkedHashMap<>();
        for (PartRecord part : partList) {
            map.put(part.getPartNumber(), part);
        }
        parts.put(taskId, map);
    }

    @Override
    public synchronized void markPartCompleted(String taskId, int partNumber, String eTag) {
        Map<Integer, PartRecord> map = parts.get(taskId);
        if (map == null) {
            return;
        }
        PartRecord existing = map.get(partNumber);
        if (existing != null) {
            map.put(partNumber, new PartRecord(
                    taskId, partNumber, existing.getOffset(), existing.getLength(),
                    eTag, PartRecord.STATUS_COMPLETED));
        }
    }

    @Override
    public synchronized List<PartRecord> getParts(String taskId) {
        Map<Integer, PartRecord> map = parts.get(taskId);
        if (map == null) {
            return new ArrayList<>();
        }
        List<PartRecord> list = new ArrayList<>(map.values());
        Collections.sort(list, new Comparator<PartRecord>() {
            @Override
            public int compare(PartRecord a, PartRecord b) {
                return Integer.compare(a.getPartNumber(), b.getPartNumber());
            }
        });
        return list;
    }

    @Override
    public synchronized void deleteParts(String taskId) {
        parts.remove(taskId);
    }

    /** 模拟进程重启：将残留的活跃任务标记为 PAUSED。 */
    public synchronized void simulateProcessRestart() {
        for (Map.Entry<String, TransferTask> entry : new ArrayList<>(tasks.entrySet())) {
            TransferTask task = entry.getValue();
            if (task.getState().isActive()) {
                tasks.put(task.getTaskId(), task.copyWith(
                        TransferState.PAUSED,
                        task.getUploadId(),
                        task.getTotalParts(),
                        task.getCompletedParts(),
                        task.getUploadedBytes(),
                        task.getETag(),
                        null,
                        null,
                        System.currentTimeMillis()
                ));
            }
        }
    }
}
