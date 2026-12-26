package com.smarteye.s3transfer;

import java.io.File;

/**
 * 下载请求参数对象。
 *
 * <p>必须指定已注册的 {@code configId}（推荐，便于进程重启后恢复任务）或内联 {@code inlineConfig}，
 * 以及目标 {@code objectKey} 与本地目标文件 {@code destinationFile}。</p>
 */
public final class DownloadRequest {

    private final String taskId;
    private final String configId;
    private final S3Config inlineConfig;
    private final String bucket;
    private final String objectKey;
    private final File destinationFile;
    private final boolean overwrite;

    private DownloadRequest(Builder builder) {
        this.taskId = builder.taskId;
        this.configId = builder.configId;
        this.inlineConfig = builder.inlineConfig;
        this.bucket = builder.bucket;
        this.objectKey = builder.objectKey;
        this.destinationFile = builder.destinationFile;
        this.overwrite = builder.overwrite;
    }

    public static Builder newBuilder() {
        return new Builder();
    }

    public String getTaskId() {
        return taskId;
    }

    public String getConfigId() {
        return configId;
    }

    public S3Config getInlineConfig() {
        return inlineConfig;
    }

    public String getBucket() {
        return bucket;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public File getDestinationFile() {
        return destinationFile;
    }

    public boolean isOverwrite() {
        return overwrite;
    }

    public static final class Builder {
        private String taskId;
        private String configId;
        private S3Config inlineConfig;
        private String bucket;
        private String objectKey;
        private File destinationFile;
        private boolean overwrite = true;

        /** 可选：自定义任务 ID；不传时 SDK 会自动生成 UUID。 */
        public Builder taskId(String taskId) {
            this.taskId = taskId == null ? null : taskId.trim();
            return this;
        }

        /** 指定在 {@link S3TransferManager#registerConfig(String, S3Config)} 中注册的配置 ID。 */
        public Builder configId(String configId) {
            this.configId = configId == null ? null : configId.trim();
            return this;
        }

        /** 直接传入内联 {@link S3Config}（同时建议传 {@code configId} 以便持久化关联）。 */
        public Builder config(S3Config config) {
            this.inlineConfig = config;
            return this;
        }

        /** 指定目标 Bucket；若为空则回退使用 {@link S3Config#getDefaultBucket()}。 */
        public Builder bucket(String bucket) {
            this.bucket = bucket == null ? null : bucket.trim();
            return this;
        }

        /** 指定远端对象路径 Key，例如 {@code videos/2026/demo.mp4}（前导 {@code /} 会被自动去除）。 */
        public Builder objectKey(String objectKey) {
            String value = objectKey == null ? null : objectKey.trim();
            while (value != null && value.startsWith("/")) {
                value = value.substring(1);
            }
            this.objectKey = value;
            return this;
        }

        /** 指定下载落盘的本地目标文件。 */
        public Builder destinationFile(File destinationFile) {
            this.destinationFile = destinationFile;
            return this;
        }

        /** 当本地目标文件已存在时是否允许覆盖（默认 {@code true}）。 */
        public Builder overwrite(boolean overwrite) {
            this.overwrite = overwrite;
            return this;
        }

        public DownloadRequest build() {
            if ((configId == null || configId.isEmpty()) && inlineConfig == null) {
                throw new IllegalArgumentException("必须指定 configId 或 config");
            }
            if (objectKey == null || objectKey.isEmpty()) {
                throw new IllegalArgumentException("objectKey 不能为空");
            }
            if (destinationFile == null) {
                throw new IllegalArgumentException("destinationFile 不能为空");
            }
            if (taskId != null && taskId.isEmpty()) {
                taskId = null;
            }
            return new DownloadRequest(this);
        }
    }
}
