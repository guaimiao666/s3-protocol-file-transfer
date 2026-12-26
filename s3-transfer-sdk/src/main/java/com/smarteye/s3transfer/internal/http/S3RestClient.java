package com.smarteye.s3transfer.internal.http;

import com.smarteye.s3transfer.ListObjectsResult;
import com.smarteye.s3transfer.S3Config;
import com.smarteye.s3transfer.S3Credentials;
import com.smarteye.s3transfer.S3ErrorCode;
import com.smarteye.s3transfer.S3Exception;
import com.smarteye.s3transfer.internal.crypto.AwsV4Signer;
import com.smarteye.s3transfer.internal.store.PartRecord;
import com.smarteye.s3transfer.internal.util.S3Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 轻量 S3 REST 客户端，封装 10 个核心 S3 REST 接口（上传、分片、下载、列举、删除）与指数退避重试机制。
 */
public final class S3RestClient {

    /** 活跃 HTTP Call 追踪器，用于暂停/取消时立即中止网络 IO。 */
    public interface CallController extends FileSliceRequestBody.CancelSignal {
        void registerCall(Call call);

        void unregisterCall(Call call);
    }

    /** 服务端 HeadObject 返回的对象元信息。 */
    public static final class ObjectMetadata {
        public final long contentLength;
        public final String eTag;
        public final String contentType;
        public final boolean supportsRange;

        public ObjectMetadata(long contentLength, String eTag, String contentType, boolean supportsRange) {
            this.contentLength = contentLength;
            this.eTag = eTag;
            this.contentType = contentType;
            this.supportsRange = supportsRange;
        }
    }

    private static final int DOWNLOAD_BUFFER_SIZE = 32 * 1024;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final MediaType XML_MEDIA_TYPE = MediaType.parse("application/xml; charset=utf-8");
    private static final long INITIAL_RETRY_BACKOFF_MS = 300L;

    private final ConcurrentHashMap<String, OkHttpClient> clientCache = new ConcurrentHashMap<>();

    private OkHttpClient getHttpClient(S3Config config) {
        String key = config.getConnectTimeoutMs() + ":" + config.getReadTimeoutMs() + ":" + config.getWriteTimeoutMs();
        OkHttpClient client = clientCache.get(key);
        if (client != null) {
            return client;
        }
        OkHttpClient created = new OkHttpClient.Builder()
                .connectTimeout(config.getConnectTimeoutMs(), TimeUnit.MILLISECONDS)
                .readTimeout(config.getReadTimeoutMs(), TimeUnit.MILLISECONDS)
                .writeTimeout(config.getWriteTimeoutMs(), TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build();
        OkHttpClient existing = clientCache.putIfAbsent(key, created);
        return existing != null ? existing : created;
    }

    /**
     * 单次 PUT 上传（用于小于等于阈值的普通文件）。
     */
    public String putObject(S3Config config,
                            String bucket,
                            String objectKey,
                            File file,
                            String contentType,
                            Map<String, String> userMetadata,
                            FileSliceRequestBody.ProgressCallback progressCallback,
                            CallController controller) throws S3Exception {
        HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, objectKey, null);
        long fileLength = file.length();
        String payloadHash = computePayloadHash(config, file, 0L, fileLength, controller);

        return executeWithRetry(config, controller, new RequestFactory() {
            @Override
            public Request build() throws S3Exception {
                FileSliceRequestBody body = new FileSliceRequestBody(
                        file, 0L, fileLength, contentType, progressCallback, controller);
                Request.Builder builder = new Request.Builder()
                        .url(url)
                        .put(body);
                if (contentType != null && !contentType.isEmpty()) {
                    builder.header("Content-Type", contentType);
                }
                applyMetadataHeaders(builder, userMetadata);
                return signRequest(builder.build(), config, payloadHash);
            }
        }, new ResponseHandler<String>() {
            @Override
            public String handle(Response response, String bodyString) {
                return S3XmlParser.stripQuotes(response.header("ETag"));
            }
        });
    }

    /**
     * 初始化分片上传：{@code POST /bucket/key?uploads}，返回 {@code UploadId}。
     */
    public String initiateMultipartUpload(S3Config config,
                                          String bucket,
                                          String objectKey,
                                          String contentType,
                                          Map<String, String> userMetadata,
                                          CallController controller) throws S3Exception {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("uploads", "");
        HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, objectKey, query);

        return executeWithRetry(config, controller, new RequestFactory() {
            @Override
            public Request build() throws S3Exception {
                RequestBody emptyBody = RequestBody.create(null, EMPTY_BYTES);
                Request.Builder builder = new Request.Builder()
                        .url(url)
                        .post(emptyBody);
                if (contentType != null && !contentType.isEmpty()) {
                    builder.header("Content-Type", contentType);
                }
                applyMetadataHeaders(builder, userMetadata);
                return signRequest(builder.build(), config, AwsV4Signer.EMPTY_SHA256);
            }
        }, new ResponseHandler<String>() {
            @Override
            public String handle(Response response, String bodyString) throws S3Exception {
                return S3XmlParser.parseInitiateUploadId(bodyString);
            }
        });
    }

    /**
     * 上传单个分片：{@code PUT /bucket/key?partNumber=N&uploadId=ID}，返回分片 {@code ETag}。
     */
    public String uploadPart(S3Config config,
                             String bucket,
                             String objectKey,
                             String uploadId,
                             int partNumber,
                             File file,
                             long offset,
                             long length,
                             FileSliceRequestBody.ProgressCallback progressCallback,
                             CallController controller) throws S3Exception {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("partNumber", String.valueOf(partNumber));
        query.put("uploadId", uploadId);
        HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, objectKey, query);
        String payloadHash = computePayloadHash(config, file, offset, length, controller);

        return executeWithRetry(config, controller, new RequestFactory() {
            @Override
            public Request build() throws S3Exception {
                FileSliceRequestBody body = new FileSliceRequestBody(
                        file, offset, length, "application/octet-stream", progressCallback, controller);
                Request request = new Request.Builder()
                        .url(url)
                        .put(body)
                        .build();
                return signRequest(request, config, payloadHash);
            }
        }, new ResponseHandler<String>() {
            @Override
            public String handle(Response response, String bodyString) throws S3Exception {
                String eTag = S3XmlParser.stripQuotes(response.header("ETag"));
                if (eTag == null || eTag.isEmpty()) {
                    throw new S3Exception(S3ErrorCode.HTTP_ERROR,
                            "UploadPart 响应缺少 ETag (partNumber=" + partNumber + ")");
                }
                return eTag;
            }
        });
    }

    /**
     * 查询服务端已成功接收的分片列表（自动处理分页）。
     */
    public List<S3XmlParser.RemotePart> listParts(S3Config config,
                                                  String bucket,
                                                  String objectKey,
                                                  String uploadId,
                                                  CallController controller) throws S3Exception {
        List<S3XmlParser.RemotePart> allParts = new ArrayList<>();
        int marker = 0;
        boolean hasMore = true;
        int guard = 0;
        while (hasMore && guard < 100) {
            guard++;
            Map<String, String> query = new LinkedHashMap<>();
            query.put("uploadId", uploadId);
            if (marker > 0) {
                query.put("part-number-marker", String.valueOf(marker));
            }
            HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, objectKey, query);
            S3XmlParser.ListPartsResult page = executeWithRetry(config, controller, new RequestFactory() {
                @Override
                public Request build() throws S3Exception {
                    Request request = new Request.Builder()
                            .url(url)
                            .get()
                            .build();
                    return signRequest(request, config, AwsV4Signer.EMPTY_SHA256);
                }
            }, new ResponseHandler<S3XmlParser.ListPartsResult>() {
                @Override
                public S3XmlParser.ListPartsResult handle(Response response, String bodyString) throws S3Exception {
                    return S3XmlParser.parseListParts(bodyString);
                }
            });
            allParts.addAll(page.parts);
            hasMore = page.isTruncated && page.nextPartNumberMarker > marker;
            marker = page.nextPartNumberMarker;
        }
        return allParts;
    }

    /**
     * 合并分片：{@code POST /bucket/key?uploadId=ID}。
     */
    public String completeMultipartUpload(S3Config config,
                                          String bucket,
                                          String objectKey,
                                          String uploadId,
                                          List<PartRecord> completedParts,
                                          CallController controller) throws S3Exception {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("uploadId", uploadId);
        HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, objectKey, query);
        String xml = S3XmlParser.buildCompleteMultipartXml(completedParts);
        byte[] xmlBytes = xml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String payloadHash = config.isUnsignedPayload()
                ? AwsV4Signer.UNSIGNED_PAYLOAD
                : AwsV4Signer.sha256Hex(xmlBytes);

        return executeWithRetry(config, controller, new RequestFactory() {
            @Override
            public Request build() throws S3Exception {
                RequestBody body = RequestBody.create(XML_MEDIA_TYPE, xmlBytes);
                Request request = new Request.Builder()
                        .url(url)
                        .post(body)
                        .build();
                return signRequest(request, config, payloadHash);
            }
        }, new ResponseHandler<String>() {
            @Override
            public String handle(Response response, String bodyString) throws S3Exception {
                return S3XmlParser.parseCompleteResult(bodyString);
            }
        });
    }

    /**
     * 分页列举存储桶对象：{@code GET /bucket?list-type=2}。
     */
    public ListObjectsResult listObjectsV2(S3Config config,
                                           String bucket,
                                           String prefix,
                                           int maxKeys,
                                           String continuationToken) throws S3Exception {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("list-type", "2");
        if (prefix != null && !prefix.isEmpty()) {
            query.put("prefix", prefix);
        }
        if (maxKeys > 0) {
            query.put("max-keys", String.valueOf(Math.min(maxKeys, 1000)));
        }
        if (continuationToken != null && !continuationToken.isEmpty()) {
            query.put("continuation-token", continuationToken);
        }
        final HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, "", query);
        return executeWithRetry(config, null, new RequestFactory() {
            @Override
            public Request build() throws S3Exception {
                Request request = new Request.Builder()
                        .url(url)
                        .get()
                        .build();
                return signRequest(request, config, AwsV4Signer.EMPTY_SHA256);
            }
        }, new ResponseHandler<ListObjectsResult>() {
            @Override
            public ListObjectsResult handle(Response response, String bodyString) throws S3Exception {
                return S3XmlParser.parseListObjectsV2(bodyString);
            }
        });
    }

    /**
     * 查询远端对象元信息：{@code HEAD /bucket/key}。
     */
    public ObjectMetadata headObject(S3Config config,
                                     String bucket,
                                     String objectKey,
                                     CallController controller) throws S3Exception {
        final HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, objectKey, null);
        return executeWithRetry(config, controller, new RequestFactory() {
            @Override
            public Request build() throws S3Exception {
                Request request = new Request.Builder()
                        .url(url)
                        .head()
                        .build();
                return signRequest(request, config, AwsV4Signer.EMPTY_SHA256);
            }
        }, new ResponseHandler<ObjectMetadata>() {
            @Override
            public ObjectMetadata handle(Response response, String bodyString) {
                long contentLength = -1L;
                String lenHeader = response.header("Content-Length");
                if (lenHeader != null && !lenHeader.trim().isEmpty()) {
                    try {
                        contentLength = Long.parseLong(lenHeader.trim());
                    } catch (NumberFormatException ignored) {
                        contentLength = -1L;
                    }
                }
                String eTag = S3XmlParser.stripQuotes(response.header("ETag"));
                String contentType = response.header("Content-Type");
                if (contentType == null || contentType.trim().isEmpty()) {
                    contentType = "application/octet-stream";
                }
                String acceptRanges = response.header("Accept-Ranges");
                boolean supportsRange = acceptRanges == null || !"none".equalsIgnoreCase(acceptRanges.trim());
                return new ObjectMetadata(contentLength, eTag, contentType, supportsRange);
            }
        });
    }

    /**
     * 流式下载远端对象或其指定字节区间 {@code [offset, offset + length)} 到本地临时文件。
     *
     * <p>当 {@code offset >= 0 && length > 0} 时携带 HTTP {@code Range} 请求头并要求服务端返回 {@code 206 Partial Content}；
     * 否则执行整文件单流 {@code GET} 下载并在重试前截断临时文件。</p>
     *
     * @return 实际写入本地临时文件的字节数。
     */
    public long downloadRange(S3Config config,
                              String bucket,
                              String objectKey,
                              long offset,
                              long length,
                              File targetTempFile,
                              FileSliceRequestBody.ProgressCallback progressCallback,
                              CallController controller) throws S3Exception {
        final boolean isRange = offset >= 0L && length > 0L;
        final HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, objectKey, null);
        int maxAttempts = Math.max(1, config.getMaxRetries() + 1);
        S3Exception lastException = null;
        OkHttpClient client = getHttpClient(config);

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (controller != null && controller.isStopped()) {
                throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "下载已被暂停或取消");
            }

            Request.Builder builder = new Request.Builder()
                    .url(url)
                    .get();
            if (isRange) {
                long end = offset + length - 1L;
                builder.header("Range", "bytes=" + offset + "-" + end);
            }
            Request request = signRequest(builder.build(), config, AwsV4Signer.EMPTY_SHA256);
            Call call = client.newCall(request);
            if (controller != null) {
                controller.registerCall(call);
            }

            try {
                try (Response response = call.execute()) {
                    if (!response.isSuccessful()) {
                        String bodyString = readBodyString(response.body());
                        S3Exception ex = S3XmlParser.parseError(
                                response.code(), bodyString, response.header("x-amz-request-id"));
                        lastException = ex;
                        if (!ex.isRetryable() || attempt == maxAttempts) {
                            throw ex;
                        }
                        S3Log.w("S3 下载请求失败(第 " + attempt + "/" + maxAttempts + " 次)，准备重试: " + ex.getMessage());
                    } else if (isRange && response.code() != 206) {
                        throw new S3Exception(
                                S3ErrorCode.HTTP_ERROR,
                                "服务端不支持 Range 分片响应 (HTTP " + response.code() + ")",
                                response.code(),
                                null,
                                response.header("x-amz-request-id"),
                                false,
                                null
                        );
                    } else {
                        ResponseBody body = response.body();
                        if (body == null) {
                            if (length > 0L) {
                                throw new S3Exception(S3ErrorCode.NETWORK_ERROR, "下载响应体为空", true, null);
                            }
                            return 0L;
                        }
                        long written = 0L;
                        byte[] buffer = new byte[DOWNLOAD_BUFFER_SIZE];
                        try (InputStream in = body.byteStream();
                             RandomAccessFile raf = new RandomAccessFile(targetTempFile, "rw")) {
                            if (isRange) {
                                raf.seek(offset);
                            } else {
                                raf.setLength(0L);
                                raf.seek(0L);
                            }
                            int read;
                            while ((read = in.read(buffer)) != -1) {
                                if (controller != null && controller.isStopped()) {
                                    throw new InterruptedIOException("下载已被暂停或取消");
                                }
                                raf.write(buffer, 0, read);
                                written += read;
                                if (progressCallback != null) {
                                    progressCallback.onProgress(read, written);
                                }
                            }
                        }
                        if (length > 0L && written != length) {
                            lastException = new S3Exception(
                                    S3ErrorCode.NETWORK_ERROR,
                                    "下载分片数据不完整: expected=" + length + ", actual=" + written,
                                    true,
                                    null
                            );
                            if (attempt == maxAttempts) {
                                throw lastException;
                            }
                            S3Log.w("S3 下载数据不完整(第 " + attempt + "/" + maxAttempts + " 次)，准备重试: "
                                    + lastException.getMessage());
                        } else {
                            return written;
                        }
                    }
                }
            } catch (InterruptedIOException e) {
                if (controller != null && controller.isStopped()) {
                    throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "下载已被暂停或取消", e);
                }
                lastException = new S3Exception(S3ErrorCode.NETWORK_ERROR, "下载读写超时: " + e.getMessage(), true, e);
                if (attempt == maxAttempts) {
                    throw lastException;
                }
                S3Log.w("S3 下载超时(第 " + attempt + "/" + maxAttempts + " 次)，准备重试");
            } catch (IOException e) {
                if (controller != null && controller.isStopped()) {
                    throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "下载已被暂停或取消", e);
                }
                lastException = new S3Exception(S3ErrorCode.NETWORK_ERROR, "下载 IO 错误: " + e.getMessage(), true, e);
                if (attempt == maxAttempts) {
                    throw lastException;
                }
                S3Log.w("S3 下载网络错误(第 " + attempt + "/" + maxAttempts + " 次)，准备重试: " + e.getMessage());
            } catch (S3Exception e) {
                if (controller != null && controller.isStopped()) {
                    throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "下载已被暂停或取消", e);
                }
                if (!e.isRetryable() || attempt == maxAttempts) {
                    throw e;
                }
                lastException = e;
            } finally {
                if (controller != null) {
                    controller.unregisterCall(call);
                }
            }

            sleepBackoff(attempt, controller);
        }

        throw lastException != null ? lastException : new S3Exception(S3ErrorCode.UNKNOWN, "未知下载错误");
    }

    /**
     * 删除远端对象：{@code DELETE /bucket/key}。
     * 若服务端返回 404 / NoSuchKey，视为已删除完毕（幂等成功）。
     */
    public void deleteObject(S3Config config,
                             String bucket,
                             String objectKey) throws S3Exception {
        final HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, objectKey, null);
        try {
            executeWithRetry(config, null, new RequestFactory() {
                @Override
                public Request build() throws S3Exception {
                    Request request = new Request.Builder()
                            .url(url)
                            .delete()
                            .build();
                    return signRequest(request, config, AwsV4Signer.EMPTY_SHA256);
                }
            }, new ResponseHandler<Void>() {
                @Override
                public Void handle(Response response, String bodyString) {
                    return null;
                }
            });
        } catch (S3Exception e) {
            if (e.getHttpStatus() == 404 || "NoSuchKey".equalsIgnoreCase(e.getS3Code())) {
                return;
            }
            throw e;
        }
    }

    /**
     * 中止分片上传并清理服务端临时碎片：{@code DELETE /bucket/key?uploadId=ID}。
     * 若服务端返回 404 / NoSuchUpload，视为已清理完毕并忽略。
     */
    public void abortMultipartUpload(S3Config config,
                                     String bucket,
                                     String objectKey,
                                     String uploadId) throws S3Exception {
        if (uploadId == null || uploadId.isEmpty()) {
            return;
        }
        Map<String, String> query = new LinkedHashMap<>();
        query.put("uploadId", uploadId);
        HttpUrl url = S3EndpointResolver.resolveUrl(config, bucket, objectKey, query);
        Request request = signRequest(new Request.Builder().url(url).delete().build(),
                config, AwsV4Signer.EMPTY_SHA256);

        try (Response response = getHttpClient(config).newCall(request).execute()) {
            if (response.isSuccessful() || response.code() == 404) {
                return;
            }
            String body = readBodyString(response.body());
            S3Exception ex = S3XmlParser.parseError(response.code(), body, response.header("x-amz-request-id"));
            if (S3ErrorCode.NO_SUCH_UPLOAD.equals(ex.getErrorCode())) {
                return;
            }
            throw ex;
        } catch (IOException e) {
            throw new S3Exception(S3ErrorCode.NETWORK_ERROR, "AbortMultipartUpload 网络失败: " + e.getMessage(), true, e);
        }
    }

    private String computePayloadHash(S3Config config,
                                      File file,
                                      long offset,
                                      long length,
                                      CallController controller) throws S3Exception {
        if (controller != null && controller.isStopped()) {
            throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "上传已被暂停或取消");
        }
        if (config.isUnsignedPayload()) {
            return AwsV4Signer.UNSIGNED_PAYLOAD;
        }
        try {
            return AwsV4Signer.sha256Hex(file, offset, length);
        } catch (IOException e) {
            throw new S3Exception(S3ErrorCode.FILE_NOT_FOUND, "读取文件计算校验和失败: " + e.getMessage(), e);
        }
    }

    private Request signRequest(Request request, S3Config config, String payloadHash) throws S3Exception {
        S3Credentials credentials;
        try {
            credentials = config.getCredentialsProvider().getCredentials();
        } catch (RuntimeException e) {
            throw new S3Exception(S3ErrorCode.SIGNATURE_ERROR, "获取 S3 凭证失败: " + e.getMessage(), e);
        }
        if (credentials == null) {
            throw new S3Exception(S3ErrorCode.SIGNATURE_ERROR, "S3CredentialsProvider 返回了 null");
        }
        return AwsV4Signer.sign(request, credentials, config.getRegion(), payloadHash);
    }

    private void applyMetadataHeaders(Request.Builder builder, Map<String, String> userMetadata) {
        if (userMetadata == null || userMetadata.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : userMetadata.entrySet()) {
            builder.header("x-amz-meta-" + entry.getKey(), entry.getValue());
        }
    }

    private <T> T executeWithRetry(S3Config config,
                                   CallController controller,
                                   RequestFactory factory,
                                   ResponseHandler<T> handler) throws S3Exception {
        int maxAttempts = Math.max(1, config.getMaxRetries() + 1);
        S3Exception lastException = null;
        OkHttpClient client = getHttpClient(config);

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (controller != null && controller.isStopped()) {
                throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "传输已被暂停或取消");
            }

            Request request = factory.build();
            Call call = client.newCall(request);
            if (controller != null) {
                controller.registerCall(call);
            }
            try {
                try (Response response = call.execute()) {
                    String bodyString = readBodyString(response.body());
                    if (!response.isSuccessful()) {
                        S3Exception ex = S3XmlParser.parseError(
                                response.code(), bodyString, response.header("x-amz-request-id"));
                        lastException = ex;
                        if (!ex.isRetryable() || attempt == maxAttempts) {
                            throw ex;
                        }
                        S3Log.w("S3 请求失败(第 " + attempt + "/" + maxAttempts + " 次)，准备重试: " + ex.getMessage());
                    } else {
                        return handler.handle(response, bodyString);
                    }
                }
            } catch (InterruptedIOException e) {
                if (controller != null && controller.isStopped()) {
                    throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "传输已被暂停或取消", e);
                }
                lastException = new S3Exception(S3ErrorCode.NETWORK_ERROR, "网络读写超时: " + e.getMessage(), true, e);
                if (attempt == maxAttempts) {
                    throw lastException;
                }
                S3Log.w("S3 请求超时(第 " + attempt + "/" + maxAttempts + " 次)，准备重试");
            } catch (IOException e) {
                if (controller != null && controller.isStopped()) {
                    throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "传输已被暂停或取消", e);
                }
                lastException = new S3Exception(S3ErrorCode.NETWORK_ERROR, "网络 IO 错误: " + e.getMessage(), true, e);
                if (attempt == maxAttempts) {
                    throw lastException;
                }
                S3Log.w("S3 网络错误(第 " + attempt + "/" + maxAttempts + " 次)，准备重试: " + e.getMessage());
            } catch (S3Exception e) {
                if (controller != null && controller.isStopped()) {
                    throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "传输已被暂停或取消", e);
                }
                if (!e.isRetryable() || attempt == maxAttempts) {
                    throw e;
                }
                lastException = e;
            } finally {
                if (controller != null) {
                    controller.unregisterCall(call);
                }
            }

            sleepBackoff(attempt, controller);
        }

        throw lastException != null ? lastException : new S3Exception(S3ErrorCode.UNKNOWN, "未知请求错误");
    }

    private void sleepBackoff(int attempt, CallController controller) throws S3Exception {
        long delayMs = INITIAL_RETRY_BACKOFF_MS * (1L << Math.min(attempt - 1, 4));
        long waited = 0L;
        while (waited < delayMs) {
            if (controller != null && controller.isStopped()) {
                throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "传输已被暂停或取消");
            }
            long step = Math.min(50L, delayMs - waited);
            try {
                Thread.sleep(step);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new S3Exception(S3ErrorCode.UPLOAD_ABORTED, "重试等待被中断", e);
            }
            waited += step;
        }
    }

    private static String readBodyString(ResponseBody body) throws IOException {
        if (body == null) {
            return "";
        }
        return body.string();
    }

    private interface RequestFactory {
        Request build() throws S3Exception;
    }

    private interface ResponseHandler<T> {
        T handle(Response response, String bodyString) throws S3Exception;
    }
}
