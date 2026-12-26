package com.smarteye.s3transfer;

/**
 * 传输任务方向枚举。
 */
public enum TransferDirection {
    /** 上传：本地文件 -> S3 对象存储。 */
    UPLOAD,
    /** 下载：S3 对象存储 -> 本地文件。 */
    DOWNLOAD
}
