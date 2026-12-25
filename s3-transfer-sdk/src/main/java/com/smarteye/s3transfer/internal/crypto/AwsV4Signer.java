package com.smarteye.s3transfer.internal.crypto;

import com.smarteye.s3transfer.S3Credentials;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.HttpUrl;
import okhttp3.Request;

/**
 * AWS Signature Version 4 (SigV4) 签名器。
 *
 * <p>严格遵循 AWS SigV4 规范实现，兼容 AWS S3、MinIO、阿里云 OSS（S3 兼容）、
 * 腾讯云 COS（S3 兼容）及主流 S3 网关。</p>
 */
public final class AwsV4Signer {

    public static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    public static final String UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD";

    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final String SERVICE = "s3";
    private static final String TERMINATOR = "aws4_request";
    private static final Charset UTF_8 = StandardCharsets.UTF_8;
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();
    private static final char[] UPPER_HEX_CHARS = "0123456789ABCDEF".toCharArray();

    private AwsV4Signer() {
    }

    /**
     * 使用当前系统时间对 OkHttp 请求进行 SigV4 签名。
     */
    public static Request sign(Request request,
                               S3Credentials credentials,
                               String region,
                               String payloadHash) {
        return sign(request, credentials, region, payloadHash, new Date());
    }

    /**
     * 使用指定时间对 OkHttp 请求进行 SigV4 签名（便于单元测试做确定性校验）。
     */
    public static Request sign(Request request,
                               S3Credentials credentials,
                               String region,
                               String payloadHash,
                               Date timestamp) {
        String amzDate = formatAmzDate(timestamp);
        String dateStamp = amzDate.substring(0, 8);
        String effectivePayloadHash = (payloadHash == null || payloadHash.isEmpty())
                ? EMPTY_SHA256 : payloadHash;

        HttpUrl url = request.url();
        String hostHeader = formatHostHeader(url);

        Request.Builder requestBuilder = request.newBuilder()
                .header("Host", hostHeader)
                .header("x-amz-date", amzDate)
                .header("x-amz-content-sha256", effectivePayloadHash);

        if (credentials.hasSessionToken()) {
            requestBuilder.header("x-amz-security-token", credentials.getSessionToken());
        } else {
            requestBuilder.removeHeader("x-amz-security-token");
        }

        // 收集需要参与签名的请求头（全部转为小写并合并重复值）
        Map<String, List<String>> headerMap = new TreeMap<>();
        Request prepared = requestBuilder.build();
        for (int i = 0; i < prepared.headers().size(); i++) {
            String name = prepared.headers().name(i).toLowerCase(Locale.US).trim();
            if ("authorization".equals(name) || "user-agent".equals(name)) {
                continue;
            }
            String value = normalizeHeaderValue(prepared.headers().value(i));
            List<String> values = headerMap.get(name);
            if (values == null) {
                values = new ArrayList<>();
                headerMap.put(name, values);
            }
            values.add(value);
        }

        StringBuilder canonicalHeadersBuilder = new StringBuilder();
        StringBuilder signedHeadersBuilder = new StringBuilder();
        for (Map.Entry<String, List<String>> entry : headerMap.entrySet()) {
            if (signedHeadersBuilder.length() > 0) {
                signedHeadersBuilder.append(';');
            }
            signedHeadersBuilder.append(entry.getKey());
            canonicalHeadersBuilder.append(entry.getKey()).append(':');
            List<String> vals = entry.getValue();
            for (int i = 0; i < vals.size(); i++) {
                if (i > 0) {
                    canonicalHeadersBuilder.append(',');
                }
                canonicalHeadersBuilder.append(vals.get(i));
            }
            canonicalHeadersBuilder.append('\n');
        }

        String canonicalHeaders = canonicalHeadersBuilder.toString();
        String signedHeaders = signedHeadersBuilder.toString();
        String canonicalUri = buildCanonicalUri(url);
        String canonicalQuery = buildCanonicalQueryString(url);

        String canonicalRequest = prepared.method() + "\n"
                + canonicalUri + "\n"
                + canonicalQuery + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + effectivePayloadHash;

        String credentialScope = dateStamp + "/" + region + "/" + SERVICE + "/" + TERMINATOR;
        String stringToSign = ALGORITHM + "\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(UTF_8));

        byte[] signingKey = deriveSigningKey(credentials.getSecretAccessKey(), dateStamp, region, SERVICE);
        String signature = bytesToHex(hmacSha256(signingKey, stringToSign));

        String authorization = ALGORITHM
                + " Credential=" + credentials.getAccessKeyId() + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        return prepared.newBuilder()
                .header("Authorization", authorization)
                .build();
    }

    /**
     * 格式化 Host 请求头：仅当端口不是协议默认端口（http:80 / https:443）时追加 {@code :port}。
     */
    public static String formatHostHeader(HttpUrl url) {
        String host = url.host();
        int port = url.port();
        if (host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        int defaultPort = HttpUrl.defaultPort(url.scheme());
        if (port != defaultPort) {
            return host + ":" + port;
        }
        return host;
    }

    /**
     * RFC 3986 严格 URI 编码：保留 {@code A-Z a-z 0-9 - _ . ~}，其余字节编码为大写 {@code %XX}。
     *
     * @param encodeSlash 是否将 {@code /} 编码为 {@code %2F}（Path 传 {@code false}，Query/Segment 传 {@code true}）。
     */
    public static String uriEncode(String input, boolean encodeSlash) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        byte[] bytes = input.getBytes(UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int ch = b & 0xFF;
            if ((ch >= 'A' && ch <= 'Z')
                    || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '_' || ch == '-' || ch == '~' || ch == '.') {
                sb.append((char) ch);
            } else if (ch == '/' && !encodeSlash) {
                sb.append('/');
            } else {
                sb.append('%');
                sb.append(UPPER_HEX_CHARS[ch >>> 4]);
                sb.append(UPPER_HEX_CHARS[ch & 0x0F]);
            }
        }
        return sb.toString();
    }

    /**
     * 构建 Canonical URI（基于已解码的路径段逐段按 RFC 3986 编码，避免双重编码）。
     */
    static String buildCanonicalUri(HttpUrl url) {
        List<String> segments = url.pathSegments();
        if (segments.isEmpty()) {
            return "/";
        }
        StringBuilder sb = new StringBuilder();
        for (String segment : segments) {
            sb.append('/').append(uriEncode(segment, true));
        }
        String encoded = sb.toString();
        return encoded.isEmpty() ? "/" : encoded;
    }

    /**
     * 构建 Canonical Query String：按编码后的键名与键值字典序排序，无值参数（如 {@code uploads}）序列化为 {@code uploads=}。
     */
    static String buildCanonicalQueryString(HttpUrl url) {
        Set<String> names = url.queryParameterNames();
        if (names.isEmpty()) {
            return "";
        }
        List<String[]> pairs = new ArrayList<>();
        for (String name : names) {
            String encodedName = uriEncode(name, true);
            List<String> values = url.queryParameterValues(name);
            if (values == null || values.isEmpty()) {
                pairs.add(new String[]{encodedName, ""});
            } else {
                for (String value : values) {
                    String encodedValue = value == null ? "" : uriEncode(value, true);
                    pairs.add(new String[]{encodedName, encodedValue});
                }
            }
        }
        Collections.sort(pairs, new Comparator<String[]>() {
            @Override
            public int compare(String[] a, String[] b) {
                int keyCmp = a[0].compareTo(b[0]);
                if (keyCmp != 0) {
                    return keyCmp;
                }
                return a[1].compareTo(b[1]);
            }
        });
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append(pairs.get(i)[0]).append('=').append(pairs.get(i)[1]);
        }
        return sb.toString();
    }

    /** 计算字节数组的 SHA-256 十六进制摘要（小写）。 */
    public static String sha256Hex(byte[] data) {
        if (data == null || data.length == 0) {
            return EMPTY_SHA256;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return bytesToHex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 算法不可用", e);
        }
    }

    /**
     * 流式计算文件指定区间 {@code [offset, offset + length)} 的 SHA-256 十六进制摘要，
     * 使用固定 64KB 缓冲区，避免大文件 OOM。
     */
    public static String sha256Hex(File file, long offset, long length) throws IOException {
        if (length <= 0L) {
            return EMPTY_SHA256;
        }
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 算法不可用", e);
        }
        byte[] buffer = new byte[64 * 1024];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(offset);
            long remaining = length;
            while (remaining > 0L) {
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = raf.read(buffer, 0, toRead);
                if (read == -1) {
                    throw new IOException("计算分片 SHA-256 时遇到意外的文件末尾: offset=" + offset + ", length=" + length);
                }
                md.update(buffer, 0, read);
                remaining -= read;
            }
        }
        return bytesToHex(md.digest());
    }

    private static byte[] deriveSigningKey(String secretKey,
                                           String dateStamp,
                                           String region,
                                           String service) {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(UTF_8);
        byte[] kDate = hmacSha256(kSecret, dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, TERMINATOR);
    }

    private static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 计算失败", e);
        }
    }

    private static String normalizeHeaderValue(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().replaceAll("\\s+", " ");
    }

    private static String formatAmzDate(Date date) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(date);
    }

    private static String bytesToHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(out);
    }

    /** 辅助：保留给需要调试或测试的 CanonicalRequest 摘要工具（无副作用）。 */
    static Map<String, String> headerSnapshot(Request request) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < request.headers().size(); i++) {
            map.put(request.headers().name(i).toLowerCase(Locale.US), request.headers().value(i));
        }
        return map;
    }
}
