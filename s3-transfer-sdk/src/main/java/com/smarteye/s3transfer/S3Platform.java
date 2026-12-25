package com.smarteye.s3transfer;

/**
 * 支持的 S3 兼容对象存储平台类型。
 *
 * <p>不同厂商对寻址风格（Path-Style 与 Virtual-Hosted-Style）的默认要求不同，
 * 本枚举提供了各平台的推荐默认值。</p>
 */
public enum S3Platform {
    /** Amazon AWS S3，默认使用 Virtual-Hosted-Style（pathStyleAccess = false）。 */
    AWS_S3(false, "AWS S3"),

    /** MinIO 自建对象存储，默认使用 Path-Style（pathStyleAccess = true）。 */
    MINIO(true, "MinIO"),

    /** 阿里云 OSS（S3 兼容模式），强制要求 Virtual-Hosted-Style（pathStyleAccess = false）。 */
    ALIYUN_OSS(false, "阿里云 OSS"),

    /** 腾讯云 COS（S3 兼容模式），默认使用 Virtual-Hosted-Style（pathStyleAccess = false）。 */
    TENCENT_COS(false, "腾讯云 COS"),

    /** 其他自定义 S3 兼容平台，默认使用 Path-Style（pathStyleAccess = true），可按需覆写。 */
    CUSTOM(true, "自定义 S3");

    private final boolean defaultPathStyleAccess;
    private final String displayName;

    S3Platform(boolean defaultPathStyleAccess, String displayName) {
        this.defaultPathStyleAccess = defaultPathStyleAccess;
        this.displayName = displayName;
    }

    /**
     * 获取该平台推荐的寻址风格。
     *
     * @return {@code true} 表示 Path-Style（{@code https://endpoint/bucket/key}）；
     *         {@code false} 表示 Virtual-Hosted-Style（{@code https://bucket.endpoint/key}）。
     */
    public boolean isDefaultPathStyleAccess() {
        return defaultPathStyleAccess;
    }

    /**
     * 获取平台中文展示名称。
     *
     * @return 展示名称。
     */
    public String getDisplayName() {
        return displayName;
    }
}
