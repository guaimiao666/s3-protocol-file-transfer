package com.smarteye.s3transfer.internal.http;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;

import okhttp3.MediaType;
import okhttp3.RequestBody;
import okio.BufferedSink;

/**
 * 基于 {@link RandomAccessFile} 的零 OOM 流式文件分片请求体。
 *
 * <p>仅按固定 32KB 缓冲区读取 {@code [offset, offset + length)} 区间字节，
 * 并在每个数据块写入时汇报增量进度、响应暂停/取消信号。</p>
 */
public final class FileSliceRequestBody extends RequestBody {

    private static final int BUFFER_SIZE = 32 * 1024;

    public interface ProgressCallback {
        /** 汇报本次写入的新增字节数，以及当前请求体已累计写入字节数。 */
        void onProgress(long deltaBytes, long currentBytes);
    }

    public interface CancelSignal {
        /** 返回 {@code true} 时立即中断读取与写入。 */
        boolean isStopped();
    }

    private final File file;
    private final long offset;
    private final long length;
    private final MediaType mediaType;
    private final ProgressCallback progressCallback;
    private final CancelSignal cancelSignal;

    public FileSliceRequestBody(File file,
                                long offset,
                                long length,
                                String contentType,
                                ProgressCallback progressCallback,
                                CancelSignal cancelSignal) {
        this.file = file;
        this.offset = offset;
        this.length = length;
        this.mediaType = MediaType.parse(
                contentType == null || contentType.isEmpty()
                        ? "application/octet-stream"
                        : contentType
        );
        this.progressCallback = progressCallback;
        this.cancelSignal = cancelSignal;
    }

    @Override
    public MediaType contentType() {
        return mediaType;
    }

    @Override
    public long contentLength() {
        return length;
    }

    @Override
    public void writeTo(BufferedSink sink) throws IOException {
        if (length <= 0L) {
            return;
        }
        byte[] buffer = new byte[BUFFER_SIZE];
        long written = 0L;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(offset);
            long remaining = length;
            while (remaining > 0L) {
                if (cancelSignal != null && cancelSignal.isStopped()) {
                    throw new InterruptedIOException("上传已被暂停或取消");
                }
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = raf.read(buffer, 0, toRead);
                if (read == -1) {
                    throw new IOException("读取本地文件提前结束: offset=" + offset + ", remaining=" + remaining);
                }
                sink.write(buffer, 0, read);
                remaining -= read;
                written += read;
                if (progressCallback != null) {
                    progressCallback.onProgress(read, written);
                }
            }
        }
    }
}
