package com.smarteye.s3transfer.internal.store;

/**
 * 单个分片的持久化状态记录。
 */
public final class PartRecord {

    public static final int STATUS_PENDING = 0;
    public static final int STATUS_UPLOADING = 1;
    public static final int STATUS_COMPLETED = 2;

    private final String taskId;
    private final int partNumber;
    private final long offset;
    private final long length;
    private final String eTag;
    private final int status;

    public PartRecord(String taskId,
                      int partNumber,
                      long offset,
                      long length,
                      String eTag,
                      int status) {
        this.taskId = taskId;
        this.partNumber = partNumber;
        this.offset = offset;
        this.length = length;
        this.eTag = eTag;
        this.status = status;
    }

    public String getTaskId() {
        return taskId;
    }

    public int getPartNumber() {
        return partNumber;
    }

    public long getOffset() {
        return offset;
    }

    public long getLength() {
        return length;
    }

    public String getETag() {
        return eTag;
    }

    public int getStatus() {
        return status;
    }

    public boolean isCompleted() {
        return status == STATUS_COMPLETED && eTag != null && !eTag.isEmpty();
    }
}
