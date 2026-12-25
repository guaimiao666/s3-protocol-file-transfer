package com.smarteye.s3transfer;

import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 上传请求参数对象。
 *
 * <p>必须指定已注册的 {@code configId}（推荐，便于进程重启后恢复任务）或内联 {@code inlineConfig}，
 * 以及目标 {@code objectKey} 与本地 {@code file}。</p>
 */
public final class UploadRequest {

    private final String taskId;
    private final String configId;
    private final S3Config inlineConfig;
    private final String bucket;
    private final String objectKey;
    private final File file;
    private final String contentType;
    private final Map<String, String> userMetadata;

    private UploadRequest(Builder builder) {
        this.taskId = builder.taskId;
        this.configId = builder.configId;
        this.inlineConfig = builder.inlineConfig;
        this.bucket = builder.bucket;
        this.objectKey = builder.objectKey;
        this.file = builder.file;
        this.contentType = builder.contentType;
        this.userMetadata = Collections.unmodifiableMap(new LinkedHashMap<>(builder.userMetadata));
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

    public File getFile() {
        return file;
    }

    public String getContentType() {
        return contentType;
    }

    public Map<String, String> getUserMetadata() {
        return userMetadata;
    }

    public static final class Builder {
        private String taskId;
        private String configId;
        private S3Config inlineConfig;
        private String bucket;
        private String objectKey;
        private File file;
        private String contentType;
        private final Map<String, String> userMetadata = new LinkedHashMap<>();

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

        /** 指定对象路径 Key，例如 {@code videos/2026/demo.mp4}（前导 {@code /} 会被自动去除）。 */
        public Builder objectKey(String objectKey) {
            String value = objectKey == null ? null : objectKey.trim();
            while (value != null && value.startsWith("/")) {
                value = value.substring(1);
            }
            this.objectKey = value;
            return this;
        }

        /** 指定待上传的本地文件。 */
        public Builder file(File file) {
            this.file = file;
            return this;
        }

        /** 可选：指定 HTTP {@code Content-Type}，例如 {@code video/mp4}；默认 {@code application/octet-stream}。 */
        public Builder contentType(String contentType) {
            this.contentType = contentType == null ? null : contentType.trim();
            return this;
        }

        /** 可选：添加自定义元数据（会自动加上 {@code x-amz-meta-} 前缀）。 */
        public Builder putMetadata(String key, String value) {
            if (key != null && !key.trim().isEmpty() && value != null) {
                this.userMetadata.put(key.trim().toLowerCase(), value);
            }
            return this;
        }

        /** 可选：批量添加自定义元数据。 */
        public Builder metadata(Map<String, String> metadata) {
            if (metadata != null) {
                for (Map.Entry<String, String> entry : metadata.entrySet()) {
                    putMetadata(entry.getKey(), entry.getValue());
                }
            }
            return this;
        }

        public UploadRequest build() {
            if ((configId == null || configId.isEmpty()) && inlineConfig == null) {
                throw new IllegalArgumentException("必须指定 configId 或 config");
            }
            if (objectKey == null || objectKey.isEmpty()) {
                throw new IllegalArgumentException("objectKey 不能为空");
            }
            if (file == null) {
                throw new IllegalArgumentException("file 不能为空");
            }
            if (taskId != null && taskId.isEmpty()) {
                taskId = null;
            }
            return new UploadRequest(this);
        }
    }
}
