package com.smarteye.s3transfer.internal.http;

import com.smarteye.s3transfer.S3Config;
import com.smarteye.s3transfer.internal.crypto.AwsV4Signer;

import java.util.Map;

import okhttp3.HttpUrl;

/**
 * S3 请求 URL 解析器，统一处理 Path-Style 与 Virtual-Hosted-Style 两种寻址风格。
 */
public final class S3EndpointResolver {

    private S3EndpointResolver() {
    }

    /**
     * 根据平台配置、Bucket、ObjectKey 与可选 Query 参数构造目标 {@link HttpUrl}。
     */
    public static HttpUrl resolveUrl(S3Config config,
                                     String bucket,
                                     String objectKey,
                                     Map<String, String> queryParams) {
        if (bucket == null || bucket.trim().isEmpty()) {
            throw new IllegalArgumentException("bucket 不能为空");
        }
        HttpUrl base = HttpUrl.parse(config.getEndpoint());
        if (base == null) {
            throw new IllegalArgumentException("非法的 endpoint URL: " + config.getEndpoint());
        }

        String normalizedBucket = bucket.trim();
        String normalizedKey = objectKey == null ? "" : objectKey;
        while (normalizedKey.startsWith("/")) {
            normalizedKey = normalizedKey.substring(1);
        }

        HttpUrl.Builder builder = new HttpUrl.Builder()
                .scheme(base.scheme())
                .port(base.port());

        if (config.isPathStyleAccess()) {
            builder.host(base.host());
            // 支持 endpoint 本身带基础路径前缀（如反向代理场景）
            for (String segment : base.pathSegments()) {
                if (segment != null && !segment.isEmpty()) {
                    builder.addEncodedPathSegment(AwsV4Signer.uriEncode(segment, true));
                }
            }
            builder.addEncodedPathSegment(AwsV4Signer.uriEncode(normalizedBucket, true));
        } else {
            String host = base.host();
            String prefix = normalizedBucket + ".";
            if (!host.startsWith(prefix)) {
                host = prefix + host;
            }
            builder.host(host);
            for (String segment : base.pathSegments()) {
                if (segment != null && !segment.isEmpty()) {
                    builder.addEncodedPathSegment(AwsV4Signer.uriEncode(segment, true));
                }
            }
        }

        if (!normalizedKey.isEmpty()) {
            String[] segments = normalizedKey.split("/", -1);
            for (String segment : segments) {
                builder.addEncodedPathSegment(AwsV4Signer.uriEncode(segment, true));
            }
        }

        if (queryParams != null && !queryParams.isEmpty()) {
            for (Map.Entry<String, String> entry : queryParams.entrySet()) {
                String encodedKey = AwsV4Signer.uriEncode(entry.getKey(), true);
                String val = entry.getValue();
                if (val == null || val.isEmpty()) {
                    builder.addEncodedQueryParameter(encodedKey, "");
                } else {
                    builder.addEncodedQueryParameter(encodedKey, AwsV4Signer.uriEncode(val, true));
                }
            }
        }

        return builder.build();
    }
}
