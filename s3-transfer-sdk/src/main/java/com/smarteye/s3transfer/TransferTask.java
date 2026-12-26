package com.smarteye.s3transfer;

/**
 * 传输任务快照模型（不可变，上传与下载共用）。
 *
 * <p>所有回调与查询方法返回此对象的最新快照，避免多线程并发读写字段造成的数据不一致。</p>
 */
public final class TransferTask {

    private final String taskId;
    private final String configId;
    private final TransferDirection direction;
    private final S3Platform platform;
    private final String endpoint;
    private final String region;
    private final String bucket;
    private final String objectKey;
    private final String localFilePath;
    private final String contentType;
    private final long fileSize;
    private final long fileLastModified;
    private final String uploadId;
    private final long partSize;
    private final int totalParts;
    private final int completedParts;
    private final long uploadedBytes;
    private final TransferState state;
    private final String eTag;
    private final String errorCode;
    private final String errorMessage;
    private final long createdAt;
    private final long updatedAt;

    public TransferTask(String taskId,
                        String configId,
                        S3Platform platform,
                        String endpoint,
                        String region,
                        String bucket,
                        String objectKey,
                        String localFilePath,
                        String contentType,
                        long fileSize,
                        long fileLastModified,
                        String uploadId,
                        long partSize,
                        int totalParts,
                        int completedParts,
                        long uploadedBytes,
                        TransferState state,
                        String eTag,
                        String errorCode,
                        String errorMessage,
                        long createdAt,
                        long updatedAt) {
        this(taskId, configId, TransferDirection.UPLOAD, platform, endpoint, region, bucket,
                objectKey, localFilePath, contentType, fileSize, fileLastModified, uploadId,
                partSize, totalParts, completedParts, uploadedBytes, state, eTag, errorCode,
                errorMessage, createdAt, updatedAt);
    }

    public TransferTask(String taskId,
                        String configId,
                        TransferDirection direction,
                        S3Platform platform,
                        String endpoint,
                        String region,
                        String bucket,
                        String objectKey,
                        String localFilePath,
                        String contentType,
                        long fileSize,
                        long fileLastModified,
                        String uploadId,
                        long partSize,
                        int totalParts,
                        int completedParts,
                        long uploadedBytes,
                        TransferState state,
                        String eTag,
                        String errorCode,
                        String errorMessage,
                        long createdAt,
                        long updatedAt) {
        this.taskId = taskId;
        this.configId = configId;
        this.direction = direction == null ? TransferDirection.UPLOAD : direction;
        this.platform = platform;
        this.endpoint = endpoint;
        this.region = region;
        this.bucket = bucket;
        this.objectKey = objectKey;
        this.localFilePath = localFilePath;
        this.contentType = contentType;
        this.fileSize = fileSize;
        this.fileLastModified = fileLastModified;
        this.uploadId = uploadId;
        this.partSize = partSize;
        this.totalParts = totalParts;
        this.completedParts = completedParts;
        this.uploadedBytes = Math.max(0L, uploadedBytes);
        this.state = state == null ? TransferState.PENDING : state;
        this.eTag = eTag;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public String getTaskId() {
        return taskId;
    }

    public String getConfigId() {
        return configId;
    }

    public TransferDirection getDirection() {
        return direction;
    }

    public S3Platform getPlatform() {
        return platform;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public String getRegion() {
        return region;
    }

    public String getBucket() {
        return bucket;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public String getLocalFilePath() {
        return localFilePath;
    }

    public String getContentType() {
        return contentType;
    }

    public long getFileSize() {
        return fileSize;
    }

    public long getFileLastModified() {
        return fileLastModified;
    }

    public String getUploadId() {
        return uploadId;
    }

    public long getPartSize() {
        return partSize;
    }

    public int getTotalParts() {
        return totalParts;
    }

    public int getCompletedParts() {
        return completedParts;
    }

    public long getUploadedBytes() {
        return uploadedBytes;
    }

    /** 返回已传输字节数（上传与下载任务均适用，等价于 {@link #getUploadedBytes()}）。 */
    public long getTransferredBytes() {
        return uploadedBytes;
    }

    public TransferState getState() {
        return state;
    }

    public String getETag() {
        return eTag;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public long getUpdatedAt() {
        return updatedAt;
    }

    /**
     * 计算传输进度百分比（0 ~ 100）。
     */
    public int getProgressPercent() {
        if (state == TransferState.COMPLETED) {
            return 100;
        }
        if (fileSize <= 0L) {
            return 0;
        }
        int percent = (int) ((uploadedBytes * 100L) / fileSize);
        if (percent < 0) {
            return 0;
        }
        return Math.min(percent, 100);
    }

    /**
     * 复制当前快照并更新状态与错误信息。
     */
    public TransferTask copyWith(TransferState newState,
                                 String newUploadId,
                                 int newTotalParts,
                                 int newCompletedParts,
                                 long newUploadedBytes,
                                 String newETag,
                                 String newErrorCode,
                                 String newErrorMessage,
                                 long newUpdatedAt) {
        return copyWithMetadata(newState, newUploadId, fileSize, contentType, partSize,
                newTotalParts, newCompletedParts, newUploadedBytes, newETag, newErrorCode,
                newErrorMessage, newUpdatedAt);
    }

    /**
     * 复制当前快照并同步更新状态与远端对象元信息（主要用于下载任务 HeadObject 之后）。
     */
    public TransferTask copyWithMetadata(TransferState newState,
                                         String newUploadId,
                                         long newFileSize,
                                         String newContentType,
                                         long newPartSize,
                                         int newTotalParts,
                                         int newCompletedParts,
                                         long newUploadedBytes,
                                         String newETag,
                                         String newErrorCode,
                                         String newErrorMessage,
                                         long newUpdatedAt) {
        return new TransferTask(
                taskId,
                configId,
                direction,
                platform,
                endpoint,
                region,
                bucket,
                objectKey,
                localFilePath,
                newContentType,
                newFileSize,
                fileLastModified,
                newUploadId,
                newPartSize,
                newTotalParts,
                newCompletedParts,
                newUploadedBytes,
                newState,
                newETag,
                newErrorCode,
                newErrorMessage,
                createdAt,
                newUpdatedAt
        );
    }

    @Override
    public String toString() {
        return "TransferTask{" +
                "taskId='" + taskId + '\'' +
                ", direction=" + direction +
                ", platform=" + platform +
                ", bucket='" + bucket + '\'' +
                ", objectKey='" + objectKey + '\'' +
                ", state=" + state +
                ", progress=" + getProgressPercent() + "%" +
                ", parts=" + completedParts + "/" + totalParts +
                '}';
    }
}
