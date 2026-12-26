package com.smarteye.s3transfer.internal.engine;

import com.smarteye.s3transfer.S3Config;
import com.smarteye.s3transfer.S3ErrorCode;
import com.smarteye.s3transfer.S3Exception;
import com.smarteye.s3transfer.TransferListener;
import com.smarteye.s3transfer.TransferState;
import com.smarteye.s3transfer.TransferTask;
import com.smarteye.s3transfer.internal.http.FileSliceRequestBody;
import com.smarteye.s3transfer.internal.http.S3RestClient;
import com.smarteye.s3transfer.internal.http.S3XmlParser;
import com.smarteye.s3transfer.internal.store.PartRecord;
import com.smarteye.s3transfer.internal.store.TransferStore;
import com.smarteye.s3transfer.internal.util.S3Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * 单个上传任务的执行器，负责单文件上传与大文件并发分片上传、断点续传、ListParts 对账、暂停与取消。
 */
final class UploadTaskRunner implements TaskRunner {

    private static final long PROGRESS_THROTTLE_MS = 100L;

    private final S3Config config;
    private final S3RestClient restClient;
    private final TransferStore store;
    private final CallbackDispatcher dispatcher;
    private final Map<String, String> userMetadata;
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

    UploadTaskRunner(TransferTask initialTask,
                     S3Config config,
                     S3RestClient restClient,
                     TransferStore store,
                     CallbackDispatcher dispatcher,
                     TransferListener listener,
                     Map<String, String> userMetadata,
                     CompletionHook completionHook) {
        this.taskId = initialTask.getTaskId();
        this.taskRef = new AtomicReference<>(initialTask);
        this.config = config;
        this.restClient = restClient;
        this.store = store;
        this.dispatcher = dispatcher;
        this.listenerRef = new AtomicReference<>(listener);
        this.userMetadata = userMetadata == null ? Collections.<String, String>emptyMap() : userMetadata;
        this.completionHook = completionHook;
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
        // 注意：此处不要调用 pool.shutdownNow()，否则队列中尚未开始的 FutureTask 会被直接丢弃，
        // 导致外层 future.get() 永久阻塞死锁。工作线程在入口处检测 isStopped() 后会立即自然退出。
    }

    @Override
    public void run() {
        try {
            if (checkPauseOrCancel()) {
                return;
            }

            TransferTask task = taskRef.get();
            File file = new File(task.getLocalFilePath());
            if (!file.exists() || !file.isFile() || !file.canRead()) {
                failTask(new S3Exception(S3ErrorCode.FILE_NOT_FOUND, "本地文件不存在或不可读: " + task.getLocalFilePath()));
                return;
            }
            if (task.getFileSize() != file.length()
                    || (task.getFileLastModified() > 0L && file.lastModified() != task.getFileLastModified())) {
                failTask(new S3Exception(S3ErrorCode.FILE_MODIFIED,
                        "本地文件已被修改（size/lastModified 不一致），无法安全断点续传"));
                return;
            }

            transitionState(TransferState.UPLOADING, task.getUploadId(), task.getTotalParts(),
                    task.getCompletedParts(), task.getUploadedBytes(), null, null, null);

            if (task.getFileSize() <= config.getMultipartThresholdBytes()) {
                runSinglePartUpload(file);
            } else {
                runMultipartUpload(file);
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
                S3Log.e("上传任务执行异常: taskId=" + taskId, t);
                failTask(new S3Exception(S3ErrorCode.UNKNOWN, "上传任务异常: " + t.getMessage(), t));
            }
        } finally {
            shutdownPartExecutor();
            completionHook.onFinished(taskId, this);
        }
    }

    private void runSinglePartUpload(File file) throws S3Exception {
        TransferTask task = taskRef.get();
        completedBytes.set(0L);
        inFlightPartBytes.clear();

        String eTag = restClient.putObject(
                config,
                task.getBucket(),
                task.getObjectKey(),
                file,
                task.getContentType(),
                userMetadata,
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
        inFlightPartBytes.clear();
        completedBytes.set(task.getFileSize());
        emitProgress(true);
        completeTask(eTag, 1, 1);
    }

    private void runMultipartUpload(File file) throws S3Exception {
        TransferTask task = taskRef.get();
        String uploadId = task.getUploadId();
        List<PartRecord> parts;

        if (uploadId == null || uploadId.isEmpty()) {
            // 全新分片上传
            uploadId = initiateAndPersistParts(file);
            parts = store.getParts(taskId);
        } else {
            // 断点续传：先用 ListParts 与服务端对账
            parts = store.getParts(taskId);
            if (parts.isEmpty()) {
                parts = createInitialParts(taskId, task.getFileSize(), task.getPartSize());
                store.replaceParts(taskId, parts);
            }
            boolean sessionAlive = reconcileWithServer(uploadId, parts);
            if (!sessionAlive) {
                // 服务端分片会话已过期（NoSuchUpload），自动重建新会话
                S3Log.w("服务端 UploadId 已失效，自动重新初始化分片上传: taskId=" + taskId);
                uploadId = initiateAndPersistParts(file);
                parts = store.getParts(taskId);
            } else {
                parts = store.getParts(taskId);
            }
        }

        if (checkPauseOrCancel()) {
            return;
        }

        // 计算已完成字节数与待传分片队列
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

        TransferTask synced = taskRef.get();
        transitionState(TransferState.UPLOADING, uploadId, parts.size(), doneCount, doneBytes,
                null, null, null);
        emitProgress(true);

        if (!pendingParts.isEmpty()) {
            uploadPendingPartsConcurrently(file, uploadId, pendingParts, parts.size());
        }

        if (checkPauseOrCancel()) {
            return;
        }

        // 重新拉取所有分片（确保包含完整 ETag）并执行合并
        List<PartRecord> allParts = store.getParts(taskId);
        for (PartRecord part : allParts) {
            if (!part.isCompleted()) {
                throw new S3Exception(S3ErrorCode.UNKNOWN,
                        "分片上传不完整，缺少分片 partNumber=" + part.getPartNumber());
            }
        }

        String finalETag = restClient.completeMultipartUpload(
                config,
                synced.getBucket(),
                synced.getObjectKey(),
                uploadId,
                allParts,
                callController
        );

        if (checkPauseOrCancel()) {
            return;
        }
        inFlightPartBytes.clear();
        completedBytes.set(synced.getFileSize());
        emitProgress(true);
        store.deleteParts(taskId);
        completeTask(finalETag, allParts.size(), allParts.size());
    }

    private String initiateAndPersistParts(File file) throws S3Exception {
        TransferTask task = taskRef.get();
        String uploadId = restClient.initiateMultipartUpload(
                config,
                task.getBucket(),
                task.getObjectKey(),
                task.getContentType(),
                userMetadata,
                callController
        );
        List<PartRecord> parts = createInitialParts(taskId, file.length(), task.getPartSize());
        store.replaceParts(taskId, parts);
        transitionState(TransferState.UPLOADING, uploadId, parts.size(), 0, 0L, null, null, null);
        return uploadId;
    }

    private boolean reconcileWithServer(String uploadId, List<PartRecord> localParts) throws S3Exception {
        TransferTask task = taskRef.get();
        List<S3XmlParser.RemotePart> remoteParts;
        try {
            remoteParts = restClient.listParts(
                    config, task.getBucket(), task.getObjectKey(), uploadId, callController);
        } catch (S3Exception e) {
            if (S3ErrorCode.NO_SUCH_UPLOAD.equals(e.getErrorCode())) {
                return false;
            }
            if (S3ErrorCode.UPLOAD_ABORTED.equals(e.getErrorCode())) {
                throw e;
            }
            // 其他临时问题（如网关未实现 ListParts 或返回 403/501），降级信任本地数据库记录
            S3Log.w("ListParts 对账失败，回退使用本地记录继续上传: " + e.getMessage());
            return true;
        }

        Map<Integer, S3XmlParser.RemotePart> remoteMap = new HashMap<>();
        for (S3XmlParser.RemotePart rp : remoteParts) {
            remoteMap.put(rp.partNumber, rp);
        }

        for (PartRecord local : localParts) {
            S3XmlParser.RemotePart remote = remoteMap.get(local.getPartNumber());
            if (remote != null && remote.size == local.getLength() && !local.isCompleted()) {
                store.markPartCompleted(taskId, local.getPartNumber(), remote.eTag);
            }
        }
        return true;
    }

    private void uploadPendingPartsConcurrently(final File file,
                                                final String uploadId,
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
                        String eTag = restClient.uploadPart(
                                config,
                                current.getBucket(),
                                current.getObjectKey(),
                                uploadId,
                                part.getPartNumber(),
                                file,
                                part.getOffset(),
                                part.getLength(),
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

                        store.markPartCompleted(taskId, part.getPartNumber(), eTag);
                        long totalDoneBytes = completedBytes.addAndGet(part.getLength());
                        updatePartProgressSnapshot(uploadId, totalParts, totalDoneBytes);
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
                                    "分片 " + part.getPartNumber() + " 上传异常: " + t.getMessage(), t);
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

    private synchronized void updatePartProgressSnapshot(String uploadId, int totalParts, long doneBytes) {
        if (deleteRequested.get()) {
            return;
        }
        TransferTask current = taskRef.get();
        int doneCount = countCompletedParts();
        TransferTask updated = current.copyWith(
                TransferState.UPLOADING,
                uploadId,
                totalParts,
                doneCount,
                Math.min(doneBytes, current.getFileSize()),
                null,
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
        long effectivePartSize = partSize;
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
            String uploadId = current.getUploadId();
            if (uploadId != null && !uploadId.isEmpty()) {
                try {
                    restClient.abortMultipartUpload(
                            config, current.getBucket(), current.getObjectKey(), uploadId);
                } catch (S3Exception e) {
                    S3Log.w("AbortMultipartUpload 失败（忽略继续本地取消）: " + e.getMessage());
                }
            }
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
                transitionState(TransferState.PAUSED, current.getUploadId(), current.getTotalParts(),
                        doneCount, doneBytes, null, null, null);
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
                current.getUploadId(),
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
                current.getUploadId(),
                current.getTotalParts(),
                doneCount,
                doneBytes,
                null,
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
        final long currentBytes = Math.min(current.getFileSize(), completedBytes.get() + inFlight);
        final long totalBytes = current.getFileSize();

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
