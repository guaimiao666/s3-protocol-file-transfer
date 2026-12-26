package com.smarteye.s3transfer;

/**
 * S3 存储桶中单个对象的摘要信息（不可变）。
 */
public final class S3ObjectInfo {

    private final String key;
    private final long size;
    private final String eTag;
    private final String lastModified;
    private final String storageClass;

    public S3ObjectInfo(String key,
                        long size,
                        String eTag,
                        String lastModified,
                        String storageClass) {
        this.key = key;
        this.size = Math.max(0L, size);
        this.eTag = eTag;
        this.lastModified = lastModified;
        this.storageClass = storageClass;
    }

    public String getKey() {
        return key;
    }

    public long getSize() {
        return size;
    }

    public String getETag() {
        return eTag;
    }

    public String getLastModified() {
        return lastModified;
    }

    public String getStorageClass() {
        return storageClass;
    }

    @Override
    public String toString() {
        return "S3ObjectInfo{" +
                "key='" + key + '\'' +
                ", size=" + size +
                ", eTag='" + eTag + '\'' +
                ", lastModified='" + lastModified + '\'' +
                '}';
    }
}
