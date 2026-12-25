package com.smarteye.s3transfer.demo;

import android.content.Context;
import android.content.SharedPreferences;

import com.smarteye.s3transfer.S3Platform;

/**
 * Demo 专用的 S3 平台配置持久化缓存（基于 Android 原生 {@link SharedPreferences}）。
 *
 * <p>每个 {@link S3Platform} 独立保存一份表单配置，同时记住上次选中的平台。
 * 注意：该缓存仅用于 Demo 方便调试，SDK 内部绝不会将任何密钥写入持久化存储。</p>
 */
public final class PlatformConfigStore {

    private static final String PREFS_NAME = "s3_demo_platform_configs";
    private static final String KEY_LAST_PLATFORM = "last_platform";

    private final SharedPreferences prefs;

    /** 单个平台的表单配置快照。 */
    public static final class PlatformConfigRecord {
        public final S3Platform platform;
        public final String endpoint;
        public final String region;
        public final String bucket;
        public final String accessKey;
        public final String secretKey;
        public final String sessionToken;
        public final boolean pathStyle;

        public PlatformConfigRecord(S3Platform platform,
                                    String endpoint,
                                    String region,
                                    String bucket,
                                    String accessKey,
                                    String secretKey,
                                    String sessionToken,
                                    boolean pathStyle) {
            this.platform = platform == null ? S3Platform.MINIO : platform;
            this.endpoint = endpoint == null ? "" : endpoint;
            this.region = region == null ? "" : region;
            this.bucket = bucket == null ? "" : bucket;
            this.accessKey = accessKey == null ? "" : accessKey;
            this.secretKey = secretKey == null ? "" : secretKey;
            this.sessionToken = sessionToken == null ? "" : sessionToken;
            this.pathStyle = pathStyle;
        }
    }

    public PlatformConfigStore(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public S3Platform getLastPlatform() {
        String raw = prefs.getString(KEY_LAST_PLATFORM, null);
        if (raw == null || raw.isEmpty()) {
            return S3Platform.MINIO;
        }
        try {
            return S3Platform.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return S3Platform.MINIO;
        }
    }

    public void setLastPlatform(S3Platform platform) {
        if (platform == null) {
            return;
        }
        prefs.edit().putString(KEY_LAST_PLATFORM, platform.name()).apply();
    }

    public boolean hasSavedConfig(S3Platform platform) {
        if (platform == null) {
            return false;
        }
        return prefs.getBoolean(prefix(platform) + "saved", false);
    }

    public PlatformConfigRecord load(S3Platform platform) {
        S3Platform target = platform == null ? S3Platform.MINIO : platform;
        PlatformConfigRecord defaults = getDefaultRecord(target);
        if (!hasSavedConfig(target)) {
            return defaults;
        }
        String p = prefix(target);
        return new PlatformConfigRecord(
                target,
                prefs.getString(p + "endpoint", defaults.endpoint),
                prefs.getString(p + "region", defaults.region),
                prefs.getString(p + "bucket", defaults.bucket),
                prefs.getString(p + "access_key", defaults.accessKey),
                prefs.getString(p + "secret_key", defaults.secretKey),
                prefs.getString(p + "session_token", defaults.sessionToken),
                prefs.getBoolean(p + "path_style", defaults.pathStyle)
        );
    }

    public void save(PlatformConfigRecord record) {
        if (record == null || record.platform == null) {
            return;
        }
        String p = prefix(record.platform);
        prefs.edit()
                .putString(p + "endpoint", record.endpoint)
                .putString(p + "region", record.region)
                .putString(p + "bucket", record.bucket)
                .putString(p + "access_key", record.accessKey)
                .putString(p + "secret_key", record.secretKey)
                .putString(p + "session_token", record.sessionToken)
                .putBoolean(p + "path_style", record.pathStyle)
                .putBoolean(p + "saved", true)
                .putString(KEY_LAST_PLATFORM, record.platform.name())
                .apply();
    }

    public static PlatformConfigRecord getDefaultRecord(S3Platform platform) {
        S3Platform target = platform == null ? S3Platform.MINIO : platform;
        switch (target) {
            case MINIO:
                return new PlatformConfigRecord(
                        target, "http://10.0.2.2:9000", "us-east-1", "smarteye-demo",
                        "", "", "", target.isDefaultPathStyleAccess());
            case AWS_S3:
                return new PlatformConfigRecord(
                        target, "https://s3.ap-southeast-1.amazonaws.com", "ap-southeast-1", "your-aws-bucket",
                        "", "", "", target.isDefaultPathStyleAccess());
            case ALIYUN_OSS:
                return new PlatformConfigRecord(
                        target, "https://oss-cn-hangzhou.aliyuncs.com", "cn-hangzhou", "your-oss-bucket",
                        "", "", "", target.isDefaultPathStyleAccess());
            case TENCENT_COS:
                return new PlatformConfigRecord(
                        target, "https://cos.ap-guangzhou.myqcloud.com", "ap-guangzhou", "your-bucket-1250000000",
                        "", "", "", target.isDefaultPathStyleAccess());
            case CUSTOM:
            default:
                return new PlatformConfigRecord(
                        S3Platform.CUSTOM, "https://your-s3-endpoint.example.com", "us-east-1", "your-bucket",
                        "", "", "", S3Platform.CUSTOM.isDefaultPathStyleAccess());
        }
    }

    private static String prefix(S3Platform platform) {
        return "cfg_" + platform.name() + "_";
    }
}
