package com.smarteye.s3transfer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * S3 {@code ListObjectsV2} 分页列举结果（不可变）。
 */
public final class ListObjectsResult {

    private final List<S3ObjectInfo> objects;
    private final boolean truncated;
    private final String nextContinuationToken;

    public ListObjectsResult(List<S3ObjectInfo> objects,
                             boolean truncated,
                             String nextContinuationToken) {
        if (objects == null || objects.isEmpty()) {
            this.objects = Collections.emptyList();
        } else {
            this.objects = Collections.unmodifiableList(new ArrayList<>(objects));
        }
        this.truncated = truncated;
        this.nextContinuationToken = nextContinuationToken;
    }

    public List<S3ObjectInfo> getObjects() {
        return objects;
    }

    public boolean isTruncated() {
        return truncated;
    }

    public String getNextContinuationToken() {
        return nextContinuationToken;
    }
}
