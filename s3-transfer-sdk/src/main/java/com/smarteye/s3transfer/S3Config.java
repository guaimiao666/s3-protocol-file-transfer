package com.smarteye.s3transfer;

import java.net.URI;

/**
 * 单个 S3 兼容存储平台的连接与传输策略配置。
 *
 * <p>内置了 {@link #minio}、{@link #awsS3}、{@link #aliyunOss}、{@link #tencentCos}、
 * {@link #custom} 等工厂方法，自动填充各平台推荐的 Endpoint 与寻址风格。</p>
 */
public final class S3Config {

    /** S3 协议规范要求除最后一片外的最小分片大小：5 MB。 */
    public static final long DEFAULT_PART_SIZE_BYTES = 5L * 1024L * 1024L;

    /** 默认触发分片传输（上传/下载）的文件大小阈值：5 MB。 */
    public static final long DEFAULT_MULTIPART_THRESHOLD_BYTES = 5L * 1024L * 1024L;

    /** 默认单任务分片并发上传/下载线程数。 */
    public static final int DEFAULT_MAX_CONCURRENT_PARTS = 3;

    /** 最大允许的单任务分片并发数。 */
    public static final int MAX_CONCURRENT_PARTS_LIMIT = 8;

    /** 默认单次请求失败重试次数。 */
    public static final int DEFAULT_MAX_RETRIES = 3;

    /** 默认连接超时（毫秒）。 */
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 15_000;

    /** 默认读取超时（毫秒）。 */
    public static final int DEFAULT_READ_TIMEOUT_MS = 60_000;

    /** 默认写入超时（毫秒）。 */
    public static final int DEFAULT_WRITE_TIMEOUT_MS = 60_000;

    /** S3 协议允许的最大分片数。 */
    public static final int MAX_PARTS_COUNT = 10_000;

    private final S3Platform platform;
    private final String endpoint;
    private final String region;
    private final String defaultBucket;
    private final S3CredentialsProvider credentialsProvider;
    private final boolean pathStyleAccess;
    private final long partSizeBytes;
    private final long multipartThresholdBytes;
    private final int maxConcurrentParts;
    private final int maxRetries;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final int writeTimeoutMs;
    private final boolean unsignedPayload;

    private S3Config(Builder builder) {
        this.platform = builder.platform;
        this.endpoint = normalizeEndpoint(builder.endpoint);
        this.region = builder.region.trim();
        this.defaultBucket = builder.defaultBucket == null ? null : builder.defaultBucket.trim();
        this.credentialsProvider = builder.credentialsProvider;
        this.pathStyleAccess = builder.pathStyleAccess;
        this.partSizeBytes = builder.partSizeBytes;
        this.multipartThresholdBytes = builder.multipartThresholdBytes;
        this.maxConcurrentParts = builder.maxConcurrentParts;
        this.maxRetries = builder.maxRetries;
        this.connectTimeoutMs = builder.connectTimeoutMs;
        this.readTimeoutMs = builder.readTimeoutMs;
        this.writeTimeoutMs = builder.writeTimeoutMs;
        this.unsignedPayload = builder.unsignedPayload;
    }

    private static String normalizeEndpoint(String raw) {
        String value = raw.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        URI uri = URI.create(value);
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("endpoint 必须以 http:// 或 https:// 开头: " + raw);
        }
        if (uri.getHost() == null || uri.getHost().isEmpty()) {
            throw new IllegalArgumentException("endpoint 缺少主机名: " + raw);
        }
        return value;
    }

    /**
     * 快速构建 MinIO 配置（默认 Region 为 {@code us-east-1}，Path-Style 开启）。
     */
    public static Builder minio(String endpoint, String accessKey, String secretKey) {
        return minio(endpoint, staticProvider(accessKey, secretKey));
    }

    /**
     * 快速构建 MinIO 配置（支持自定义/STS 凭证提供者）。
     */
    public static Builder minio(String endpoint, S3CredentialsProvider credentialsProvider) {
        return new Builder(S3Platform.MINIO)
                .endpoint(endpoint)
                .region("us-east-1")
                .pathStyleAccess(true)
                .credentialsProvider(credentialsProvider);
    }

    /**
     * 快速构建 AWS S3 配置（默认 Endpoint 为 {@code https://s3.<region>.amazonaws.com}，Virtual-Hosted-Style）。
     */
    public static Builder awsS3(String region, String accessKey, String secretKey) {
        return awsS3(region, staticProvider(accessKey, secretKey));
    }

    /**
     * 快速构建 AWS S3 配置（支持自定义/STS 凭证提供者）。
     */
    public static Builder awsS3(String region, S3CredentialsProvider credentialsProvider) {
        String safeRegion = region == null ? "" : region.trim();
        return new Builder(S3Platform.AWS_S3)
                .endpoint("https://s3." + safeRegion + ".amazonaws.com")
                .region(safeRegion)
                .pathStyleAccess(false)
                .credentialsProvider(credentialsProvider);
    }

    /**
     * 快速构建阿里云 OSS（S3 兼容模式）配置（强制 Virtual-Hosted-Style）。
     *
     * <p>示例：{@code endpoint = "https://oss-cn-hangzhou.aliyuncs.com"}, {@code region = "cn-hangzhou"}。</p>
     */
    public static Builder aliyunOss(String endpoint, String region, String accessKey, String secretKey) {
        return aliyunOss(endpoint, region, staticProvider(accessKey, secretKey));
    }

    /**
     * 快速构建阿里云 OSS（S3 兼容模式）配置（支持自定义/STS 凭证提供者）。
     */
    public static Builder aliyunOss(String endpoint, String region, S3CredentialsProvider credentialsProvider) {
        return new Builder(S3Platform.ALIYUN_OSS)
                .endpoint(endpoint)
                .region(region)
                .pathStyleAccess(false)
                .credentialsProvider(credentialsProvider);
    }

    /**
     * 快速构建腾讯云 COS（S3 兼容模式）配置（默认 Virtual-Hosted-Style）。
     *
     * <p>示例：{@code endpoint = "https://cos.ap-guangzhou.myqcloud.com"}, {@code region = "ap-guangzhou"}。
     * 注意腾讯云 Bucket 名称需携带 {@code -APPID} 后缀，如 {@code mybucket-1250000000}。</p>
     */
    public static Builder tencentCos(String endpoint, String region, String accessKey, String secretKey) {
        return tencentCos(endpoint, region, staticProvider(accessKey, secretKey));
    }

    /**
     * 快速构建腾讯云 COS（S3 兼容模式）配置（支持自定义/STS 凭证提供者）。
     */
    public static Builder tencentCos(String endpoint, String region, S3CredentialsProvider credentialsProvider) {
        return new Builder(S3Platform.TENCENT_COS)
                .endpoint(endpoint)
                .region(region)
                .pathStyleAccess(false)
                .credentialsProvider(credentialsProvider);
    }

    /**
     * 快速构建其他自定义 S3 兼容平台配置（如 Ceph、Cloudflare R2、七牛云、华为云 OBS 等）。
     */
    public static Builder custom(String endpoint, String region, String accessKey, String secretKey) {
        return custom(endpoint, region, staticProvider(accessKey, secretKey));
    }

    /**
     * 快速构建自定义 S3 兼容平台配置（支持自定义/STS 凭证提供者）。
     */
    public static Builder custom(String endpoint, String region, S3CredentialsProvider credentialsProvider) {
        return new Builder(S3Platform.CUSTOM)
                .endpoint(endpoint)
                .region(region)
                .pathStyleAccess(true)
                .credentialsProvider(credentialsProvider);
    }

    private static S3CredentialsProvider staticProvider(final String accessKey, final String secretKey) {
        final S3Credentials credentials = new S3Credentials(accessKey, secretKey);
        return new S3CredentialsProvider() {
            @Override
            public S3Credentials getCredentials() {
                return credentials;
            }
        };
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

    public String getDefaultBucket() {
        return defaultBucket;
    }

    public S3CredentialsProvider getCredentialsProvider() {
        return credentialsProvider;
    }

    public boolean isPathStyleAccess() {
        return pathStyleAccess;
    }

    public long getPartSizeBytes() {
        return partSizeBytes;
    }

    public long getMultipartThresholdBytes() {
        return multipartThresholdBytes;
    }

    public int getMaxConcurrentParts() {
        return maxConcurrentParts;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public int getWriteTimeoutMs() {
        return writeTimeoutMs;
    }

    public boolean isUnsignedPayload() {
        return unsignedPayload;
    }

    public static final class Builder {
        private final S3Platform platform;
        private String endpoint;
        private String region;
        private String defaultBucket;
        private S3CredentialsProvider credentialsProvider;
        private boolean pathStyleAccess;
        private long partSizeBytes = DEFAULT_PART_SIZE_BYTES;
        private long multipartThresholdBytes = DEFAULT_MULTIPART_THRESHOLD_BYTES;
        private int maxConcurrentParts = DEFAULT_MAX_CONCURRENT_PARTS;
        private int maxRetries = DEFAULT_MAX_RETRIES;
        private int connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private int readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;
        private int writeTimeoutMs = DEFAULT_WRITE_TIMEOUT_MS;
        private boolean unsignedPayload = false;
        private boolean enforceMinPartSize = true;

        public Builder(S3Platform platform) {
            this.platform = platform == null ? S3Platform.CUSTOM : platform;
            this.pathStyleAccess = this.platform.isDefaultPathStyleAccess();
        }

        /** 设置服务端 Endpoint，例如 {@code https://oss-cn-hangzhou.aliyuncs.com} 或 {@code http://192.168.1.10:9000}。 */
        public Builder endpoint(String endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        /** 设置 SigV4 签名使用的 Region，例如 {@code us-east-1}、{@code cn-hangzhou}、{@code ap-guangzhou}。 */
        public Builder region(String region) {
            this.region = region;
            return this;
        }

        /** 设置默认 Bucket 名称；若 UploadRequest / DownloadRequest 中未单独指定 Bucket 则使用此值。 */
        public Builder defaultBucket(String defaultBucket) {
            this.defaultBucket = defaultBucket;
            return this;
        }

        /** 设置永久 AK/SK 凭证。 */
        public Builder credentials(String accessKey, String secretKey) {
            return credentialsProvider(staticProvider(accessKey, secretKey));
        }

        /** 设置包含 STS Session Token 的临时凭证。 */
        public Builder credentials(String accessKey, String secretKey, String sessionToken) {
            final S3Credentials credentials = new S3Credentials(accessKey, secretKey, sessionToken);
            return credentialsProvider(new S3CredentialsProvider() {
                @Override
                public S3Credentials getCredentials() {
                    return credentials;
                }
            });
        }

        /** 设置自定义凭证提供者（推荐用于 STS 动态刷新）。 */
        public Builder credentialsProvider(S3CredentialsProvider credentialsProvider) {
            this.credentialsProvider = credentialsProvider;
            return this;
        }

        /**
         * 设置是否强制使用 Path-Style 寻址。
         *
         * <ul>
         *   <li>{@code true}: {@code https://endpoint/bucket/key}（MinIO / 内网 IP 通常需要）</li>
         *   <li>{@code false}: {@code https://bucket.endpoint/key}（AWS S3 / 阿里云 OSS / 腾讯云 COS 推荐）</li>
         * </ul>
         */
        public Builder pathStyleAccess(boolean pathStyleAccess) {
            this.pathStyleAccess = pathStyleAccess;
            return this;
        }

        /** 设置分片大小（字节）。标准 S3 要求不小于 5MB（默认 5MB）。 */
        public Builder partSizeBytes(long partSizeBytes) {
            this.partSizeBytes = partSizeBytes;
            return this;
        }

        /** 设置触发分片传输的文件大小阈值（字节）。上传小于等于该值走单次 PUT，下载小于等于该值或不支持 Range 走单流 GET。 */
        public Builder multipartThresholdBytes(long multipartThresholdBytes) {
            this.multipartThresholdBytes = multipartThresholdBytes;
            return this;
        }

        /** 设置单任务分片并发上传/下载数（范围 1..8，默认 3）。 */
        public Builder maxConcurrentParts(int maxConcurrentParts) {
            this.maxConcurrentParts = maxConcurrentParts;
            return this;
        }

        /** 设置单次网络请求可重试错误的最大重试次数（默认 3，0 表示不重试）。 */
        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        /** 设置网络连接超时时间（毫秒）。 */
        public Builder connectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
            return this;
        }

        /** 设置网络读取超时时间（毫秒）。 */
        public Builder readTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
            return this;
        }

        /** 设置网络写入超时时间（毫秒）。 */
        public Builder writeTimeoutMs(int writeTimeoutMs) {
            this.writeTimeoutMs = writeTimeoutMs;
            return this;
        }

        /**
         * 是否使用 {@code UNSIGNED-PAYLOAD} 代替请求体 SHA-256 哈希。
         * 默认为 {@code false}（流式计算真实 SHA-256，兼容性最好）；
         * 若目标平台明确支持 HTTPS 下跳过 Payload 哈希校验，可设为 {@code true} 以减少一次本地文件读取。
         */
        public Builder unsignedPayload(boolean unsignedPayload) {
            this.unsignedPayload = unsignedPayload;
            return this;
        }

        /**
         * 是否强制校验最小分片大小为 5MB。仅在对接非标准网关或单元测试场景下设为 {@code false}。
         */
        public Builder enforceMinPartSize(boolean enforceMinPartSize) {
            this.enforceMinPartSize = enforceMinPartSize;
            return this;
        }

        /** 构建并校验 {@link S3Config} 实例。 */
        public S3Config build() {
            if (endpoint == null || endpoint.trim().isEmpty()) {
                throw new IllegalArgumentException("endpoint 不能为空");
            }
            if (region == null || region.trim().isEmpty()) {
                throw new IllegalArgumentException("region 不能为空");
            }
            if (credentialsProvider == null) {
                throw new IllegalArgumentException("credentialsProvider 不能为空");
            }
            if (partSizeBytes <= 0) {
                throw new IllegalArgumentException("partSizeBytes 必须大于 0");
            }
            if (enforceMinPartSize && partSizeBytes < DEFAULT_PART_SIZE_BYTES) {
                throw new IllegalArgumentException("S3 标准分片大小不能小于 5MB (" + DEFAULT_PART_SIZE_BYTES + " bytes)");
            }
            if (multipartThresholdBytes < 0) {
                throw new IllegalArgumentException("multipartThresholdBytes 不能为负数");
            }
            if (maxConcurrentParts < 1 || maxConcurrentParts > MAX_CONCURRENT_PARTS_LIMIT) {
                throw new IllegalArgumentException("maxConcurrentParts 必须在 1.." + MAX_CONCURRENT_PARTS_LIMIT + " 之间");
            }
            if (maxRetries < 0) {
                throw new IllegalArgumentException("maxRetries 不能为负数");
            }
            if (connectTimeoutMs <= 0 || readTimeoutMs <= 0 || writeTimeoutMs <= 0) {
                throw new IllegalArgumentException("超时时间必须大于 0");
            }
            return new S3Config(this);
        }
    }
}
