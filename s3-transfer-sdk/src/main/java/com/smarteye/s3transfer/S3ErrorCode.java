package com.smarteye.s3transfer;

/**
 * SDK 统一错误码常量定义。
 */
public final class S3ErrorCode {

    /** 参数非法（例如 Endpoint、Bucket、ObjectKey、分片大小不合法）。 */
    public static final String INVALID_ARGUMENT = "INVALID_ARGUMENT";

    /** 未找到指定的配置 ID（未调用 registerConfig 注册，或断点恢复时未传 overrideConfig）。 */
    public static final String CONFIG_NOT_FOUND = "CONFIG_NOT_FOUND";

    /** 本地文件不存在、无法读取或无法写入/创建。 */
    public static final String FILE_NOT_FOUND = "FILE_NOT_FOUND";

    /** 断点续传时发现本地文件大小或最后修改时间已变化，无法安全继续。 */
    public static final String FILE_MODIFIED = "FILE_MODIFIED";

    /** 网络连接失败、超时、DNS 解析失败等 IO 错误。 */
    public static final String NETWORK_ERROR = "NETWORK_ERROR";

    /** 服务端返回非 2xx HTTP 状态码。 */
    public static final String HTTP_ERROR = "HTTP_ERROR";

    /** 认证或签名失败（HTTP 403 / SignatureDoesNotMatch / InvalidAccessKeyId 等）。 */
    public static final String SIGNATURE_ERROR = "SIGNATURE_ERROR";

    /** 服务端 XML 响应解析失败或缺少关键字段。 */
    public static final String XML_PARSE_ERROR = "XML_PARSE_ERROR";

    /** 分片上传会话不存在或已过期（服务端返回 NoSuchUpload）。 */
    public static final String NO_SUCH_UPLOAD = "NO_SUCH_UPLOAD";

    /** 远端对象不存在（HTTP 404 / NoSuchKey）。 */
    public static final String OBJECT_NOT_FOUND = "OBJECT_NOT_FOUND";

    /** 任务已被用户暂停或取消。 */
    public static final String UPLOAD_ABORTED = "UPLOAD_ABORTED";

    /** 未知错误。 */
    public static final String UNKNOWN = "UNKNOWN";

    private S3ErrorCode() {
    }
}
