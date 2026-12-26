package com.smarteye.s3transfer.internal.engine;

import com.smarteye.s3transfer.S3Config;
import com.smarteye.s3transfer.S3ErrorCode;
import com.smarteye.s3transfer.S3Exception;
import com.smarteye.s3transfer.TransferListener;
import com.smarteye.s3transfer.TransferState;
import com.smarteye.s3transfer.TransferTask;
import com.smarteye.s3transfer.internal.http.FileSliceRequestBody;
import com.smarteye.s3transfer.internal.http.S3RestClient;
import com.smarteye.s3transfer.internal.store.PartRecord;
import com.smarteye.s3transfer.internal.store.TransferStore;
import com.smarteye.s3transfer.internal.util.S3Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;

/**
 * 单个下载任务的执行器，负责单流 GET 下载与大文件并发 HTTP Range 分片下载、
 * 断点续传、ETag 变更检测、临时文件原子提交、暂停与取消。
 */
final class DownloadTaskRunner implements TaskRunner {

    private static final long PROGRESS_THROTTLE_MS = 100L;
    private static final int COPY_BUFFER_SIZE = 64 * 1024;

    private final S3Config config;
    private final S3RestClient restClient;
    private final TransferStore store;
    private final CallbackDispatcher dispatcher;
    private final boolean overwrite;
    private final CompletionHook completionHook;

    private final String taskId;
    private final AtomicReference<TransferTask> taskRef;
    private final AtomicReference<TransferListener> listenerRef;

    private final AtomicBoolean pauseRequested = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private final AtomicBoolean deleteRequested = new AtomicBoolean(false);
    private final Set<Call> activeCalls = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final ConcurrentHashMap<Integer, Long> inFlightPartBytes = new ConcurrentHashMap<>();
    private final AtomicLong completedBytes = new AtomicLong(0L);
    private final AtomicLong lastProgressEmitMs = new AtomicLong(0L);

    private volatile ExecutorService partExecutor;

    private final S3RestClient.CallController callController = new S3RestClient.CallController() {
        @Override
        public void registerCall(Call call) {
            if (isStopped()) {
                call.cancel();
                return;
            }
            activeCalls.add(call);
        }

        @Override
        public void unregisterCall(Call call) {
            activeCalls.remove(call);
        }

        @Override
        public boolean isStopped() {
            return pauseRequested.get() || cancelRequested.get();
        }
    };

    DownloadTaskRunner(TransferTask initialTask,
                       S3Config config,
                       S3RestClient restClient,
                       TransferStore store,
                       CallbackDispatcher dispatcher,
                       TransferListener listener,
                       boolean overwrite,
                       CompletionHook completionHook) {
        this.taskId = initialTask.getTaskId();
        this.taskRef = new AtomicReference<>(initialTask);
        this.config = config;
        this.restClient = restClient;
        this.store = store;
        this.dispatcher = dispatcher;
        this.listenerRef = new AtomicReference<>(listener);
        this.overwrite = overwrite;
        this.completionHook = completionHook;
    }

    static File tempFileFor(String localFilePath) {
        return new File(localFilePath + ".s3tmp");
    }

    @Override
    public void setListener(TransferListener listener) {
        this.listenerRef.set(listener);
    }

    @Override
    public void requestPause() {
        if (pauseRequested.compareAndSet(false, true)) {
            abortActiveIo();
        }
    }

    @Override
    public void requestCancel() {
        if (cancelRequested.compareAndSet(false, true)) {
            abortActiveIo();
        }
    }

    @Override
    public void requestDelete() {
        deleteRequested.set(true);
        listenerRef.set(null);
        requestCancel();
    }

    @Override
    public TransferTask getCurrentTask() {
        return taskRef.get();
    }

    private void abortActiveIo() {
        for (Call call : activeCalls) {
            try {
                call.cancel();
            } catch (Throwable ignored) {
            }
        }
        activeCalls.clear();
        // 注意：不要在此处调用 pool.shutdownNow()，否则队列中尚未开始的 FutureTask 会被丢弃，
        // 导致外层 future.get() 阻塞死锁。工作线程在入口处检测 isStopped() 后会立即退出。
    }

    @Override
    public void run() {
        try {
            if (checkPauseOrCancel()) {
                return;
            }

            TransferTask task = taskRef.get();
            File destFile = new File(task.getLocalFilePath());
            File parentDir = destFile.getParentFile();
            if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs()) {
                failTask(new S3Exception(S3ErrorCode.FILE_NOT_FOUND,
                        "无法创建目标目录: " + parentDir.getAbsolutePath()));
                return;
            }
            if (!overwrite && destFile.exists()) {
                failTask(new S3Exception(S3ErrorCode.INVALID_ARGUMENT,
                        "目标文件已存在且未允许覆盖: " + destFile.getAbsolutePath()));
                return;
            }

            transitionState(TransferState.DOWNLOADING, task.getUploadId(), task.getTotalParts(),
                    task.getCompletedParts(), task.getUploadedBytes(), task.getETag(), null, null);

            S3RestClient.ObjectMetadata meta = restClient.headObject(
                    config, task.getBucket(), task.getObjectKey(), callController);

            if (checkPauseOrCancel()) {
                return;
            }
            if (meta.contentLength < 0L) {
                failTask(new S3Exception(S3ErrorCode.HTTP_ERROR, "服务端未返回有效的 Content-Length"));
                return;
            }

            File tempFile = tempFileFor(task.getLocalFilePath());

            // 续传一致性检查：若远端文件大小或 ETag 已变化，清理旧断点与临时文件后重新下载
            TransferTask current = taskRef.get();
            boolean remoteChanged = current.getFileSize() > 0L
                    && (current.getFileSize() != meta.contentLength
                    || (current.getETag() != null && meta.eTag != null && !current.getETag().equals(meta.eTag)));
            if (remoteChanged) {
                S3Log.w("远端对象已变更（size/ETag 不一致），清理断点重新下载: taskId=" + taskId);
                safeDelete(tempFile);
                store.deleteParts(taskId);
                completedBytes.set(0L);
                inFlightPartBytes.clear();
            }

            updateRemoteMetadata(meta.contentLength, meta.contentType, meta.eTag);

            if (meta.contentLength == 0L) {
                createEmptyFile(destFile);
                safeDelete(tempFile);
                store.deleteParts(taskId);
                completedBytes.set(0L);
                emitProgress(true);
                completeTask(meta.eTag, 0, 0);
                return;
            }

            if (meta.contentLength <= config.getMultipartThresholdBytes() || !meta.supportsRange) {
                runSingleStreamDownload(destFile, tempFile, meta);
            } else {
                runMultipartRangeDownload(destFile, tempFile, meta);
            }
        } catch (S3Exception e) {
            if (checkPauseOrCancel() || S3ErrorCode.UPLOAD_ABORTED.equals(e.getErrorCode())) {
                handleStoppedState();
            } else {
                failTask(e);
            }
        } catch (Throwable t) {
            if (checkPauseOrCancel()) {
                handleStoppedState();
            } else {
                S3Log.e("下载任务执行异常: taskId=" + taskId, t);
                failTask(new S3Exception(S3ErrorCode.UNKNOWN, "下载任务异常: " + t.getMessage(), t));
            }
        } finally {
            shutdownPartExecutor();
            completionHook.onFinished(taskId, this);
        }
    }

    private void runSingleStreamDownload(File destFile,
                                         File tempFile,
                                         S3RestClient.ObjectMetadata meta) throws S3Exception {
        TransferTask task = taskRef.get();
        completedBytes.set(0L);
        inFlightPartBytes.clear();
        transitionState(TransferState.DOWNLOADING, null, 1, 0, 0L, meta.eTag, null, null);

        restClient.downloadRange(
                config,
                task.getBucket(),
                task.getObjectKey(),
                -1L,
                meta.contentLength,
                tempFile,
                new FileSliceRequestBody.ProgressCallback() {
                    @Override
                    public void onProgress(long deltaBytes, long currentBytes) {
                        inFlightPartBytes.put(1, currentBytes);
                        emitProgress(false);
                    }
                },
                callController
        );

        if (checkPauseOrCancel()) {
            return;
        }
        commitTempFile(tempFile, destFile);
        store.deleteParts(taskId);
        inFlightPartBytes.clear();
        completedBytes.set(meta.contentLength);
        emitProgress(true);
        completeTask(meta.eTag, 1, 1);
    }

    private void runMultipartRangeDownload(final File destFile,
                                           final File tempFile,
                                           final S3RestClient.ObjectMetadata meta) throws S3Exception {
        TransferTask task = taskRef.get();
        List<PartRecord> parts = store.getParts(taskId);

        boolean needReset = parts.isEmpty()
                || !tempFile.exists()
                || tempFile.length() != meta.contentLength;
        if (needReset) {
            safeDelete(tempFile);
            try {
                preallocateFile(tempFile, meta.contentLength);
            } catch (IOException e) {
                throw new S3Exception(S3ErrorCode.FILE_NOT_FOUND,
                        "预分配下载临时文件失败: " + e.getMessage(), e);
            }
            parts = createInitialParts(taskId, meta.contentLength, task.getPartSize());
            store.replaceParts(taskId, parts);
        }

        long doneBytes = 0L;
        int doneCount = 0;
        final List<PartRecord> pendingParts = new ArrayList<>();
        for (PartRecord part : parts) {
            if (part.isCompleted()) {
                doneBytes += part.getLength();
                doneCount++;
            } else {
                pendingParts.add(part);
            }
        }
        completedBytes.set(doneBytes);
        inFlightPartBytes.clear();

        transitionState(TransferState.DOWNLOADING, null, parts.size(), doneCount, doneBytes,
                meta.eTag, null, null);
        emitProgress(true);

        if (!pendingParts.isEmpty()) {
            downloadPendingPartsConcurrently(tempFile, meta.eTag, pendingParts, parts.size());
        }

        if (checkPauseOrCancel()) {
            return;
        }

        List<PartRecord> allParts = store.getParts(taskId);
        for (PartRecord part : allParts) {
            if (!part.isCompleted()) {
                throw new S3Exception(S3ErrorCode.UNKNOWN,
                        "分片下载不完整，缺少分片 partNumber=" + part.getPartNumber());
            }
        }

        commitTempFile(tempFile, destFile);
        store.deleteParts(taskId);
        inFlightPartBytes.clear();
        completedBytes.set(meta.contentLength);
        emitProgress(true);
        completeTask(meta.eTag, allParts.size(), allParts.size());
    }

    private void downloadPendingPartsConcurrently(final File tempFile,
                                                  final String eTag,
                                                  List<PartRecord> pendingParts,
                                                  final int totalParts) throws S3Exception {
        int threads = Math.min(config.getMaxConcurrentParts(), pendingParts.size());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        this.partExecutor = pool;

        final AtomicReference<S3Exception> firstError = new AtomicReference<>(null);
        final List<Future<?>> futures = new ArrayList<>();

        for (final PartRecord part : pendingParts) {
            futures.add(pool.submit(new Runnable() {
                @Override
                public void run() {
                    if (callController.isStopped() || firstError.get() != null) {
                        return;
                    }
                    try {
                        TransferTask current = taskRef.get();
                        restClient.downloadRange(
                                config,
                                current.getBucket(),
                                current.getObjectKey(),
                                part.getOffset(),
                                part.getLength(),
                                tempFile,
                                new FileSliceRequestBody.ProgressCallback() {
                                    @Override
                                    public void onProgress(long deltaBytes, long currentBytes) {
                                        inFlightPartBytes.put(part.getPartNumber(), currentBytes);
                                        emitProgress(false);
                                    }
                                },
                                callController
                        );

                        inFlightPartBytes.remove(part.getPartNumber());
                        if (callController.isStopped()) {
                            return;
                        }

                        final String partMarker = (eTag != null && !eTag.isEmpty()) ? eTag : "DOWNLOADED";
                        store.markPartCompleted(taskId, part.getPartNumber(), partMarker);
                        long totalDoneBytes = completedBytes.addAndGet(part.getLength());
                        updatePartProgressSnapshot(totalParts, totalDoneBytes, eTag);
                        emitProgress(true);
                    } catch (S3Exception e) {
                        inFlightPartBytes.remove(part.getPartNumber());
                        if (!callController.isStopped() && !S3ErrorCode.UPLOAD_ABORTED.equals(e.getErrorCode())) {
                            if (firstError.compareAndSet(null, e)) {
                                abortActiveIo();
                            }
                        }
                    } catch (Throwable t) {
                        inFlightPartBytes.remove(part.getPartNumber());
                        if (!callController.isStopped()) {
                            S3Exception wrapped = new S3Exception(S3ErrorCode.UNKNOWN,
                                    "分片 " + part.getPartNumber() + " 下载异常: " + t.getMessage(), t);
                            if (firstError.compareAndSet(null, wrapped)) {
                                abortActiveIo();
                            }
                        }
                    }
                }
            }));
        }

        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (Exception ignored) {
                // 已通过 firstError / stop flag 捕获
            }
        }
        shutdownPartExecutor();

        S3Exception error = firstError.get();
        if (error != null && !callController.isStopped()) {
            throw error;
        }
    }

    private synchronized void updateRemoteMetadata(long fileSize, String contentType, String eTag) {
        if (deleteRequested.get()) {
            return;
        }
        TransferTask current = taskRef.get();
        TransferTask updated = current.copyWithMetadata(
                TransferState.DOWNLOADING,
                null,
                fileSize,
                contentType,
                current.getPartSize(),
                current.getTotalParts(),
                current.getCompletedParts(),
                current.getUploadedBytes(),
                eTag,
                null,
                null,
                System.currentTimeMillis()
        );
        taskRef.set(updated);
        store.saveTask(updated);
    }

    private synchronized void updatePartProgressSnapshot(int totalParts, long doneBytes, String eTag) {
        if (deleteRequested.get()) {
            return;
        }
        TransferTask current = taskRef.get();
        int doneCount = countCompletedParts();
        TransferTask updated = current.copyWith(
                TransferState.DOWNLOADING,
                null,
                totalParts,
                doneCount,
                Math.min(doneBytes, current.getFileSize()),
                eTag,
                null,
                null,
                System.currentTimeMillis()
        );
        taskRef.set(updated);
        store.saveTask(updated);
    }

    private int countCompletedParts() {
        int count = 0;
        for (PartRecord part : store.getParts(taskId)) {
            if (part.isCompleted()) {
                count++;
            }
        }
        return count;
    }

    private static List<PartRecord> createInitialParts(String taskId, long fileSize, long partSize) {
        long effectivePartSize = partSize > 0L ? partSize : S3Config.DEFAULT_PART_SIZE_BYTES;
        if (fileSize / effectivePartSize >= S3Config.MAX_PARTS_COUNT) {
            effectivePartSize = (fileSize + S3Config.MAX_PARTS_COUNT - 1) / S3Config.MAX_PARTS_COUNT;
        }
        List<PartRecord> list = new ArrayList<>();
        long offset = 0L;
        int partNumber = 1;
        while (offset < fileSize) {
            long length = Math.min(effectivePartSize, fileSize - offset);
            list.add(new PartRecord(taskId, partNumber, offset, length, null, PartRecord.STATUS_PENDING));
            offset += length;
            partNumber++;
        }
        return list;
    }

    private static void preallocateFile(File file, long length) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建目录: " + parent.getAbsolutePath());
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(length);
        }
    }

    private void createEmptyFile(File destFile) throws S3Exception {
        try {
            if (destFile.exists() && !destFile.delete()) {
                throw new IOException("无法覆盖已有文件: " + destFile.getAbsolutePath());
            }
            if (!destFile.createNewFile()) {
                throw new IOException("无法创建空文件: " + destFile.getAbsolutePath());
            }
        } catch (IOException e) {
            throw new S3Exception(S3ErrorCode.FILE_NOT_FOUND, "创建目标文件失败: " + e.getMessage(), e);
        }
    }

    private void commitTempFile(File tempFile, File destFile) throws S3Exception {
        if (!tempFile.exists()) {
            throw new S3Exception(S3ErrorCode.FILE_NOT_FOUND, "临时下载文件丢失: " + tempFile.getAbsolutePath());
        }
        if (destFile.exists() && !destFile.delete()) {
            throw new S3Exception(S3ErrorCode.FILE_NOT_FOUND, "无法覆盖目标文件: " + destFile.getAbsolutePath());
        }
        if (tempFile.renameTo(destFile)) {
            return;
        }
        // 部分文件系统不支持跨目录/特定情况下直接 renameTo，回退为流式拷贝
        try (FileInputStream in = new FileInputStream(tempFile);
             FileOutputStream out = new FileOutputStream(destFile)) {
            byte[] buffer = new byte[COPY_BUFFER_SIZE];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        } catch (IOException e) {
            throw new S3Exception(S3ErrorCode.FILE_NOT_FOUND,
                    "提交下载文件失败: " + e.getMessage(), e);
        }
        safeDelete(tempFile);
    }

    private static void safeDelete(File file) {
        if (file != null && file.exists()) {
            file.delete();
        }
    }

    private boolean checkPauseOrCancel() {
        if (cancelRequested.get()) {
            handleStoppedState();
            return true;
        }
        if (pauseRequested.get()) {
            handleStoppedState();
            return true;
        }
        return false;
    }

    private synchronized void handleStoppedState() {
        TransferTask current = taskRef.get();
        if (current.getState().isTerminal()) {
            return;
        }
        if (cancelRequested.get()) {
            safeDelete(tempFileFor(current.getLocalFilePath()));
            if (deleteRequested.get()) {
                store.deleteTask(taskId);
                taskRef.set(current.copyWith(
                        TransferState.CANCELED,
                        null,
                        current.getTotalParts(),
                        0,
                        0L,
                        null,
                        S3ErrorCode.UPLOAD_ABORTED,
                        "任务已删除",
                        System.currentTimeMillis()
                ));
                return;
            }
            store.deleteParts(taskId);
            transitionState(TransferState.CANCELED, null, current.getTotalParts(),
                    0, 0L, null, S3ErrorCode.UPLOAD_ABORTED, "用户已取消");
        } else if (pauseRequested.get()) {
            if (current.getState() != TransferState.PAUSED) {
                long doneBytes = current.getTotalParts() > 1 ? completedBytes.get() : 0L;
                int doneCount = current.getTotalParts() > 1 ? countCompletedParts() : 0;
                transitionState(TransferState.PAUSED, null, current.getTotalParts(),
                        doneCount, doneBytes, current.getETag(), null, null);
            }
        }
    }

    private synchronized void completeTask(String eTag, int totalParts, int completedParts) {
        if (deleteRequested.get()) {
            return;
        }
        TransferTask current = taskRef.get();
        TransferTask updated = current.copyWith(
                TransferState.COMPLETED,
                null,
                totalParts,
                completedParts,
                current.getFileSize(),
                eTag,
                null,
                null,
                System.currentTimeMillis()
        );
        taskRef.set(updated);
        store.saveTask(updated);

        final TransferListener listener = listenerRef.get();
        if (listener != null) {
            final TransferTask snapshot = updated;
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    listener.onStateChanged(snapshot);
                    listener.onCompleted(snapshot);
                }
            });
        }
    }

    private synchronized void failTask(final S3Exception error) {
        if (deleteRequested.get()) {
            return;
        }
        TransferTask current = taskRef.get();
        if (current.getState().isTerminal()) {
            return;
        }
        long doneBytes = current.getTotalParts() > 1 ? completedBytes.get() : 0L;
        int doneCount = current.getTotalParts() > 1 ? countCompletedParts() : 0;
        TransferTask updated = current.copyWith(
                TransferState.FAILED,
                null,
                current.getTotalParts(),
                doneCount,
                doneBytes,
                current.getETag(),
                error.getErrorCode(),
                error.getMessage(),
                System.currentTimeMillis()
        );
        taskRef.set(updated);
        store.saveTask(updated);

        final TransferListener listener = listenerRef.get();
        if (listener != null) {
            final TransferTask snapshot = updated;
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    listener.onStateChanged(snapshot);
                    listener.onError(snapshot, error);
                }
            });
        }
    }

    private synchronized void transitionState(TransferState state,
                                              String uploadId,
                                              int totalParts,
                                              int completedParts,
                                              long uploadedBytes,
                                              String eTag,
                                              String errorCode,
                                              String errorMessage) {
        if (deleteRequested.get()) {
            return;
        }
        TransferTask current = taskRef.get();
        TransferTask updated = current.copyWith(
                state,
                uploadId,
                totalParts,
                completedParts,
                uploadedBytes,
                eTag,
                errorCode,
                errorMessage,
                System.currentTimeMillis()
        );
        taskRef.set(updated);
        store.saveTask(updated);

        final TransferListener listener = listenerRef.get();
        if (listener != null) {
            final TransferTask snapshot = updated;
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    listener.onStateChanged(snapshot);
                }
            });
        }
    }

    private void emitProgress(boolean force) {
        long now = System.currentTimeMillis();
        long last = lastProgressEmitMs.get();
        if (!force && now - last < PROGRESS_THROTTLE_MS) {
            return;
        }
        if (!force && !lastProgressEmitMs.compareAndSet(last, now)) {
            return;
        }
        lastProgressEmitMs.set(now);

        long inFlight = 0L;
        for (Long val : inFlightPartBytes.values()) {
            if (val != null) {
                inFlight += val;
            }
        }
        TransferTask current = taskRef.get();
        final long totalBytes = current.getFileSize();
        final long currentBytes = totalBytes > 0L
                ? Math.min(totalBytes, completedBytes.get() + inFlight)
                : (completedBytes.get() + inFlight);

        final TransferTask snapshot = current.copyWith(
                current.getState(),
                current.getUploadId(),
                current.getTotalParts(),
                current.getCompletedParts(),
                currentBytes,
                current.getETag(),
                current.getErrorCode(),
                current.getErrorMessage(),
                now
        );
        taskRef.set(snapshot);

        final TransferListener listener = listenerRef.get();
        if (listener != null) {
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    listener.onProgressChanged(snapshot, currentBytes, totalBytes);
                }
            });
        }
    }

    private void shutdownPartExecutor() {
        ExecutorService pool = partExecutor;
        partExecutor = null;
        if (pool != null) {
            pool.shutdownNow();
        }
    }
}
