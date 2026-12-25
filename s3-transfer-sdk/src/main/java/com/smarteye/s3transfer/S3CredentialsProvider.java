package com.smarteye.s3transfer;

/**
 * S3 凭证提供者接口。
 *
 * <p>每次发起 HTTP 请求签名时都会调用 {@link #getCredentials()}，
 * 因此可以非常方便地对接服务端下发的 STS 临时凭证自动刷新逻辑。</p>
 */
public interface S3CredentialsProvider {

    /**
     * 返回当前可用的 S3 凭证。
     *
     * @return 非空的 {@link S3Credentials} 实例。
     */
    S3Credentials getCredentials();
}
