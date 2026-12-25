package com.smarteye.s3transfer;

/**
 * S3 访问凭证（不可变对象）。
 *
 * <p>支持永久 AK/SK 以及临时 STS 凭证（携带 {@code sessionToken}）。
 * 为了保证安全，SDK 不会将任何凭证写入 SQLite 数据库。</p>
 */
public final class S3Credentials {

    private final String accessKeyId;
    private final String secretAccessKey;
    private final String sessionToken;

    /**
     * 创建永久 AK/SK 凭证。
     *
     * @param accessKeyId     Access Key ID，不能为空。
     * @param secretAccessKey Secret Access Key，不能为空。
     */
    public S3Credentials(String accessKeyId, String secretAccessKey) {
        this(accessKeyId, secretAccessKey, null);
    }

    /**
     * 创建包含可选 STS Session Token 的凭证。
     *
     * @param accessKeyId     Access Key ID，不能为空。
     * @param secretAccessKey Secret Access Key，不能为空。
     * @param sessionToken    STS 临时令牌，永久凭证可传 {@code null} 或空串。
     */
    public S3Credentials(String accessKeyId, String secretAccessKey, String sessionToken) {
        if (accessKeyId == null || accessKeyId.trim().isEmpty()) {
            throw new IllegalArgumentException("accessKeyId 不能为空");
        }
        if (secretAccessKey == null || secretAccessKey.trim().isEmpty()) {
            throw new IllegalArgumentException("secretAccessKey 不能为空");
        }
        this.accessKeyId = accessKeyId.trim();
        this.secretAccessKey = secretAccessKey.trim();
        String token = sessionToken == null ? null : sessionToken.trim();
        this.sessionToken = (token == null || token.isEmpty()) ? null : token;
    }

    /**
     * 获取 Access Key ID。
     *
     * @return Access Key ID。
     */
    public String getAccessKeyId() {
        return accessKeyId;
    }

    /**
     * 获取 Secret Access Key。
     *
     * @return Secret Access Key。
     */
    public String getSecretAccessKey() {
        return secretAccessKey;
    }

    /**
     * 获取 STS Session Token。
     *
     * @return 临时令牌，若未使用 STS 则返回 {@code null}。
     */
    public String getSessionToken() {
        return sessionToken;
    }

    /**
     * 当前凭证是否为 STS 临时凭证。
     *
     * @return 携带 {@code sessionToken} 时返回 {@code true}。
     */
    public boolean hasSessionToken() {
        return sessionToken != null;
    }
}
