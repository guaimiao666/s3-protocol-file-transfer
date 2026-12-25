package com.smarteye.s3transfer;

/**
 * S3 传输异常，封装了 SDK 错误码、HTTP 状态码、服务端 S3 Error Code 与 RequestId。
 */
public class S3Exception extends Exception {

    private final String errorCode;
    private final int httpStatus;
    private final String s3Code;
    private final String requestId;
    private final boolean retryable;

    public S3Exception(String errorCode, String message) {
        this(errorCode, message, -1, null, null, false, null);
    }

    public S3Exception(String errorCode, String message, Throwable cause) {
        this(errorCode, message, -1, null, null, false, cause);
    }

    public S3Exception(String errorCode, String message, boolean retryable, Throwable cause) {
        this(errorCode, message, -1, null, null, retryable, cause);
    }

    public S3Exception(String errorCode,
                       String message,
                       int httpStatus,
                       String s3Code,
                       String requestId,
                       boolean retryable,
                       Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode == null ? S3ErrorCode.UNKNOWN : errorCode;
        this.httpStatus = httpStatus;
        this.s3Code = s3Code;
        this.requestId = requestId;
        this.retryable = retryable;
    }

    /**
     * SDK 错误码，见 {@link S3ErrorCode}。
     */
    public String getErrorCode() {
        return errorCode;
    }

    /**
     * HTTP 状态码；若为本地错误或未收到 HTTP 响应则为 -1。
     */
    public int getHttpStatus() {
        return httpStatus;
    }

    /**
     * S3 服务端 XML 中返回的 {@code <Code>} 字段，如 {@code SignatureDoesNotMatch}、{@code NoSuchUpload}。
     */
    public String getS3Code() {
        return s3Code;
    }

    /**
     * S3 服务端返回的请求追踪 ID（{@code <RequestId>} 或响应头 {@code x-amz-request-id}）。
     */
    public String getRequestId() {
        return requestId;
    }

    /**
     * 该异常是否属于可重试的瞬时错误。
     */
    public boolean isRetryable() {
        return retryable;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("S3Exception{errorCode='").append(errorCode).append('\'');
        if (httpStatus > 0) {
            sb.append(", httpStatus=").append(httpStatus);
        }
        if (s3Code != null && !s3Code.isEmpty()) {
            sb.append(", s3Code='").append(s3Code).append('\'');
        }
        if (requestId != null && !requestId.isEmpty()) {
            sb.append(", requestId='").append(requestId).append('\'');
        }
        sb.append(", retryable=").append(retryable);
        sb.append(", message='").append(getMessage()).append('\'');
        sb.append('}');
        return sb.toString();
    }
}
