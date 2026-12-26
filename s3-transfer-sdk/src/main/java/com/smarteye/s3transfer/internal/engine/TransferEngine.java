package com.smarteye.s3transfer.internal.engine;

import com.smarteye.s3transfer.DeleteCallback;
import com.smarteye.s3transfer.DownloadRequest;
import com.smarteye.s3transfer.ListObjectsCallback;
import com.smarteye.s3transfer.ListObjectsResult;
import com.smarteye.s3transfer.S3Config;
import com.smarteye.s3transfer.S3ErrorCode;
import com.smarteye.s3transfer.S3Exception;
import com.smarteye.s3transfer.TransferDirection;
import com.smarteye.s3transfer.TransferListener;
import com.smarteye.s3transfer.TransferState;
import com.smarteye.s3transfer.TransferTask;
import com.smarteye.s3transfer.UploadRequest;
import com.smarteye.s3transfer.internal.http.S3RestClient;
import com.smarteye.s3transfer.internal.store.TransferStore;
import com.smarteye.s3transfer.internal.util.S3Log;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 传输调度核心引擎：管理多平台配置、任务队列、监听器绑定、暂停/恢复/取消与生命周期清理。
 */
public final class TransferEngine {

    private static final int MAX_CONCURRENT_TASKS = 3;

    private final TransferStore store;
    private final CallbackDispatcher dispatcher;
    private final S3RestClient restClient;
    private final ExecutorService taskExecutor;
    private final ExecutorService controlExecutor;

    private final ConcurrentHashMap<String, S3Config> configs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TaskRunner> activeRunners = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TransferListener> listeners = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Map<String, String>> metadataCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, S3Config> inlineConfigCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> downloadOverwriteCache = new ConcurrentHashMap<>();

    public TransferEngine(TransferStore store, CallbackDispatcher dispatcher) {
        this.store = store;
        this.dispatcher = dispatcher;
        this.restClient = new S3RestClient();
        this.taskExecutor = Executors.newFixedThreadPool(MAX_CONCURRENT_TASKS);
        this.controlExecutor = Executors.newCachedThreadPool();
    }

    public void registerConfig(String configId, S3Config config) {
        if (configId == null || configId.trim().isEmpty()) {
            throw new IllegalArgumentException("configId 不能为空");
        }
        if (config == null) {
            throw new IllegalArgumentException("config 不能为空");
        }
        configs.put(configId.trim(), config);
    }

    public void unregisterConfig(String configId) {
        if (configId != null) {
            configs.remove(configId.trim());
        }
    }

    public S3Config getConfig(String configId) {
        return configId == null ? null : configs.get(configId.trim());
    }

    public String enqueueUpload(UploadRequest request, TransferListener listener) {
        String configId = request.getConfigId();
        S3Config config = request.getInlineConfig();
        if (config == null && configId != null) {
            config = configs.get(configId);
        }
        if (config == null) {
            throw new IllegalStateException("未找到 configId 对应的配置: " + configId);
        }

        String bucket = request.getBucket();
        if (bucket == null || bucket.isEmpty()) {
            bucket = config.getDefaultBucket();
        }
        if (bucket == null || bucket.isEmpty()) {
            throw new IllegalArgumentException("必须在 UploadRequest 或 S3Config.defaultBucket 中指定 bucket");
        }

        File file = request.getFile();
        long now = System.currentTimeMillis();
        String taskId = request.getTaskId() != null ? request.getTaskId() : UUID.randomUUID().toString();
        long fileSize = file.exists() ? file.length() : 0L;
        long lastModified = file.exists() ? file.lastModified() : 0L;
        long partSize = config.getPartSizeBytes();
        int initialTotalParts = fileSize <= config.getMultipartThresholdBytes()
                ? (fileSize > 0L ? 1 : 0)
                : (int) ((fileSize + partSize - 1) / partSize);

        String contentType = request.getContentType();
        if (contentType == null || contentType.isEmpty()) {
            contentType = "application/octet-stream";
        }

        TransferTask task = new TransferTask(
                taskId,
                configId,
                config.getPlatform(),
                config.getEndpoint(),
                config.getRegion(),
                bucket,
                request.getObjectKey(),
                file.getAbsolutePath(),
                contentType,
                fileSize,
                lastModified,
                null,
                partSize,
                initialTotalParts,
                0,
                0L,
                TransferState.WAITING,
                null,
                null,
                null,
                now,
                now
        );

        store.saveTask(task);
        metadataCache.put(taskId, request.getUserMetadata());
        if (request.getInlineConfig() != null) {
            inlineConfigCache.put(taskId, request.getInlineConfig());
        }
        if (listener != null) {
            listeners.put(taskId, listener);
        }

        launchUploadRunner(task, config, listener, request.getUserMetadata());
        return taskId;
    }

    public String enqueueDownload(DownloadRequest request, TransferListener listener) {
        String configId = request.getConfigId();
        S3Config config = request.getInlineConfig();
        if (config == null && configId != null) {
            config = configs.get(configId);
        }
        if (config == null) {
            throw new IllegalStateException("未找到 configId 对应的配置: " + configId);
        }

        String bucket = request.getBucket();
        if (bucket == null || bucket.isEmpty()) {
            bucket = config.getDefaultBucket();
        }
        if (bucket == null || bucket.isEmpty()) {
            throw new IllegalArgumentException("必须在 DownloadRequest 或 S3Config.defaultBucket 中指定 bucket");
        }

        File destinationFile = request.getDestinationFile();
        long now = System.currentTimeMillis();
        String taskId = request.getTaskId() != null ? request.getTaskId() : UUID.randomUUID().toString();

        TransferTask task = new TransferTask(
                taskId,
                configId,
                TransferDirection.DOWNLOAD,
                config.getPlatform(),
                config.getEndpoint(),
                config.getRegion(),
                bucket,
                request.getObjectKey(),
                destinationFile.getAbsolutePath(),
                "application/octet-stream",
                0L,
                0L,
                null,
                config.getPartSizeBytes(),
                0,
                0,
                0L,
                TransferState.WAITING,
                null,
                null,
                null,
                now,
                now
        );

        store.saveTask(task);
        downloadOverwriteCache.put(taskId, request.isOverwrite());
        if (request.getInlineConfig() != null) {
            inlineConfigCache.put(taskId, request.getInlineConfig());
        }
        if (listener != null) {
            listeners.put(taskId, listener);
        }

        launchDownloadRunner(task, config, listener, request.isOverwrite());
        return taskId;
    }

    public void pause(String taskId) {
        if (taskId == null) {
            return;
        }
        TaskRunner runner = activeRunners.get(taskId);
        if (runner != null) {
            runner.requestPause();
            return;
        }
        TransferTask task = store.getTask(taskId);
        if (task != null && task.getState().isActive()) {
            TransferTask updated = task.copyWith(
                    TransferState.PAUSED,
                    task.getUploadId(),
                    task.getTotalParts(),
                    task.getCompletedParts(),
                    task.getUploadedBytes(),
                    task.getETag(),
                    null,
                    null,
                    System.currentTimeMillis()
            );
            store.saveTask(updated);
            emitStateChanged(taskId, updated);
        }
    }

    public void pauseAll() {
        for (TaskRunner runner : activeRunners.values()) {
            runner.requestPause();
        }
    }

    public void resume(String taskId, S3Config overrideConfig, TransferListener listener) {
        if (taskId == null) {
            return;
        }
        if (listener != null) {
            listeners.put(taskId, listener);
        }
        TaskRunner active = activeRunners.get(taskId);
        if (active != null) {
            if (listener != null) {
                active.setListener(listener);
            }
            return;
        }

        TransferTask task = store.getTask(taskId);
        if (task == null) {
            return;
        }
        if (task.getState().isTerminal()) {
            return;
        }

        S3Config config = overrideConfig;
        if (config == null && task.getConfigId() != null) {
            config = configs.get(task.getConfigId());
        }
        if (config == null) {
            config = inlineConfigCache.get(taskId);
        }
        if (config == null) {
            S3Exception err = new S3Exception(S3ErrorCode.CONFIG_NOT_FOUND,
                    "找不到恢复任务所需的 S3Config (configId=" + task.getConfigId()
                            + ")，请先 registerConfig 或调用 resume(taskId, overrideConfig, listener)");
            TransferTask failed = task.copyWith(
                    TransferState.FAILED,
                    task.getUploadId(),
                    task.getTotalParts(),
                    task.getCompletedParts(),
                    task.getUploadedBytes(),
                    task.getETag(),
                    err.getErrorCode(),
                    err.getMessage(),
                    System.currentTimeMillis()
            );
            store.saveTask(failed);
            emitError(taskId, failed, err);
            return;
        }

        TransferTask waiting = task.copyWith(
                TransferState.WAITING,
                task.getUploadId(),
                task.getTotalParts(),
                task.getCompletedParts(),
                task.getUploadedBytes(),
                task.getETag(),
                null,
                null,
                System.currentTimeMillis()
        );
        store.saveTask(waiting);
        emitStateChanged(taskId, waiting);

        if (waiting.getDirection() == TransferDirection.DOWNLOAD) {
            Boolean overwrite = downloadOverwriteCache.get(taskId);
            launchDownloadRunner(waiting, config, listeners.get(taskId),
                    overwrite == null ? true : overwrite.booleanValue());
        } else {
            launchUploadRunner(waiting, config, listeners.get(taskId), metadataCache.get(taskId));
        }
    }

    public void cancel(String taskId) {
        if (taskId == null) {
            return;
        }
        TaskRunner runner = activeRunners.get(taskId);
        if (runner != null) {
            runner.requestCancel();
            return;
        }

        TransferTask task = store.getTask(taskId);
        if (task == null || task.getState().isTerminal()) {
            return;
        }

        if (task.getDirection() == TransferDirection.DOWNLOAD) {
            File tmp = DownloadTaskRunner.tempFileFor(task.getLocalFilePath());
            if (tmp.exists()) {
                tmp.delete();
            }
        } else {
            final String uploadId = task.getUploadId();
            final S3Config config = resolveConfigForTask(task);
            if (uploadId != null && !uploadId.isEmpty() && config != null) {
                final TransferTask snapshot = task;
                controlExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            restClient.abortMultipartUpload(
                                    config, snapshot.getBucket(), snapshot.getObjectKey(), uploadId);
                        } catch (S3Exception e) {
                            S3Log.w("离线取消 AbortMultipartUpload 失败（忽略）: " + e.getMessage());
                        }
                    }
                });
            }
        }

        store.deleteParts(taskId);
        TransferTask canceled = task.copyWith(
                TransferState.CANCELED,
                null,
                task.getTotalParts(),
                0,
                0L,
                null,
                S3ErrorCode.UPLOAD_ABORTED,
                "用户已取消",
                System.currentTimeMillis()
        );
        store.saveTask(canceled);
        emitStateChanged(taskId, canceled);
    }

    public void deleteTask(String taskId) {
        if (taskId == null) {
            return;
        }
        TaskRunner runner = activeRunners.get(taskId);
        if (runner != null) {
            runner.requestDelete();
        } else {
            TransferTask existing = store.getTask(taskId);
            if (existing != null && existing.getDirection() == TransferDirection.DOWNLOAD
                    && existing.getState() != TransferState.COMPLETED) {
                File tmp = DownloadTaskRunner.tempFileFor(existing.getLocalFilePath());
                if (tmp.exists()) {
                    tmp.delete();
                }
            }
        }
        listeners.remove(taskId);
        metadataCache.remove(taskId);
        inlineConfigCache.remove(taskId);
        downloadOverwriteCache.remove(taskId);
        store.deleteTask(taskId);
    }

    public void deleteTask(final String taskId,
                           final S3Config overrideConfig,
                           boolean deleteRemoteObject,
                           final DeleteCallback callback) {
        if (taskId == null) {
            emitDeleteSuccess(callback);
            return;
        }
        if (!deleteRemoteObject) {
            deleteTask(taskId);
            emitDeleteSuccess(callback);
            return;
        }

        final TransferTask task = getTask(taskId);
        if (task == null) {
            deleteTask(taskId);
            emitDeleteSuccess(callback);
            return;
        }

        final S3Config config = overrideConfig != null ? overrideConfig : resolveConfigForTask(task);
        if (task.getState() == TransferState.COMPLETED) {
            if (config == null) {
                emitDeleteError(callback, new S3Exception(S3ErrorCode.CONFIG_NOT_FOUND,
                        "找不到删除远端文件所需的 S3Config (configId=" + task.getConfigId() + ")"));
                return;
            }
            controlExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        restClient.deleteObject(config, task.getBucket(), task.getObjectKey());
                        listeners.remove(taskId);
                        metadataCache.remove(taskId);
                        inlineConfigCache.remove(taskId);
                        downloadOverwriteCache.remove(taskId);
                        store.deleteTask(taskId);
                        emitDeleteSuccess(callback);
                    } catch (S3Exception e) {
                        emitDeleteError(callback, e);
                    } catch (Throwable t) {
                        emitDeleteError(callback, new S3Exception(
                                S3ErrorCode.UNKNOWN, "删除远端文件异常: " + t.getMessage(), t));
                    }
                }
            });
            return;
        }

        TaskRunner runner = activeRunners.get(taskId);
        if (runner != null) {
            runner.requestDelete();
        } else if (task.getDirection() == TransferDirection.DOWNLOAD) {
            File tmp = DownloadTaskRunner.tempFileFor(task.getLocalFilePath());
            if (tmp.exists()) {
                tmp.delete();
            }
        } else {
            final String uploadId = task.getUploadId();
            if (uploadId != null && !uploadId.isEmpty() && config != null) {
                controlExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            restClient.abortMultipartUpload(
                                    config, task.getBucket(), task.getObjectKey(), uploadId);
                        } catch (S3Exception e) {
                            S3Log.w("删除任务时 AbortMultipartUpload 失败（忽略）: " + e.getMessage());
                        }
                    }
                });
            }
        }
        listeners.remove(taskId);
        metadataCache.remove(taskId);
        inlineConfigCache.remove(taskId);
        downloadOverwriteCache.remove(taskId);
        store.deleteTask(taskId);
        emitDeleteSuccess(callback);
    }

    public void deleteRemoteObject(String configId,
                                   String bucket,
                                   String objectKey,
                                   DeleteCallback callback) {
        S3Config config = getConfig(configId);
        if (config == null) {
            emitDeleteError(callback, new S3Exception(S3ErrorCode.CONFIG_NOT_FOUND,
                    "未找到 configId 对应的配置: " + configId));
            return;
        }
        deleteRemoteObject(config, bucket, objectKey, callback);
    }

    public void deleteRemoteObject(final S3Config config,
                                   String bucket,
                                   final String objectKey,
                                   final DeleteCallback callback) {
        if (config == null) {
            emitDeleteError(callback, new S3Exception(S3ErrorCode.INVALID_ARGUMENT, "config 不能为空"));
            return;
        }
        final String effectiveBucket = (bucket != null && !bucket.trim().isEmpty())
                ? bucket.trim() : config.getDefaultBucket();
        if (effectiveBucket == null || effectiveBucket.trim().isEmpty()) {
            emitDeleteError(callback, new S3Exception(S3ErrorCode.INVALID_ARGUMENT,
                    "必须在参数或 S3Config.defaultBucket 中指定 bucket"));
            return;
        }
        if (objectKey == null || objectKey.trim().isEmpty()) {
            emitDeleteError(callback, new S3Exception(S3ErrorCode.INVALID_ARGUMENT, "objectKey 不能为空"));
            return;
        }
        controlExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    restClient.deleteObject(config, effectiveBucket, objectKey);
                    emitDeleteSuccess(callback);
                } catch (S3Exception e) {
                    emitDeleteError(callback, e);
                } catch (Throwable t) {
                    emitDeleteError(callback, new S3Exception(
                            S3ErrorCode.UNKNOWN, "删除远端文件异常: " + t.getMessage(), t));
                }
            }
        });
    }

    public void listObjects(String configId,
                            String bucket,
                            String prefix,
                            int maxKeys,
                            String continuationToken,
                            ListObjectsCallback callback) {
        S3Config config = getConfig(configId);
        if (config == null) {
            emitListError(callback, new S3Exception(S3ErrorCode.CONFIG_NOT_FOUND,
                    "未找到 configId 对应的配置: " + configId));
            return;
        }
        listObjects(config, bucket, prefix, maxKeys, continuationToken, callback);
    }

    public void listObjects(final S3Config config,
                            String bucket,
                            final String prefix,
                            final int maxKeys,
                            final String continuationToken,
                            final ListObjectsCallback callback) {
        if (config == null) {
            emitListError(callback, new S3Exception(S3ErrorCode.INVALID_ARGUMENT, "config 不能为空"));
            return;
        }
        final String effectiveBucket = (bucket != null && !bucket.trim().isEmpty())
                ? bucket.trim() : config.getDefaultBucket();
        if (effectiveBucket == null || effectiveBucket.trim().isEmpty()) {
            emitListError(callback, new S3Exception(S3ErrorCode.INVALID_ARGUMENT,
                    "必须在参数或 S3Config.defaultBucket 中指定 bucket"));
            return;
        }
        controlExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    ListObjectsResult result = restClient.listObjectsV2(
                            config, effectiveBucket, prefix, maxKeys, continuationToken);
                    emitListSuccess(callback, result);
                } catch (S3Exception e) {
                    emitListError(callback, e);
                } catch (Throwable t) {
                    emitListError(callback, new S3Exception(
                            S3ErrorCode.UNKNOWN, "列举远端文件异常: " + t.getMessage(), t));
                }
            }
        });
    }

    public TransferTask getTask(String taskId) {
        if (taskId == null) {
            return null;
        }
        TaskRunner runner = activeRunners.get(taskId);
        if (runner != null) {
            return runner.getCurrentTask();
        }
        return store.getTask(taskId);
    }

    public List<TransferTask> getAllTasks() {
        List<TransferTask> stored = store.getAllTasks();
        for (int i = 0; i < stored.size(); i++) {
            TransferTask task = stored.get(i);
            TaskRunner runner = activeRunners.get(task.getTaskId());
            if (runner != null) {
                stored.set(i, runner.getCurrentTask());
            }
        }
        return stored;
    }

    public void setListener(String taskId, TransferListener listener) {
        if (taskId == null) {
            return;
        }
        if (listener == null) {
            removeListener(taskId);
            return;
        }
        listeners.put(taskId, listener);
        TaskRunner runner = activeRunners.get(taskId);
        if (runner != null) {
            runner.setListener(listener);
        }
    }

    public void removeListener(String taskId) {
        if (taskId == null) {
            return;
        }
        listeners.remove(taskId);
        TaskRunner runner = activeRunners.get(taskId);
        if (runner != null) {
            runner.setListener(null);
        }
    }

    public void shutdown() {
        pauseAll();
        taskExecutor.shutdownNow();
        controlExecutor.shutdownNow();
    }

    private S3Config resolveConfigForTask(TransferTask task) {
        if (task.getConfigId() != null) {
            S3Config registered = configs.get(task.getConfigId());
            if (registered != null) {
                return registered;
            }
        }
        return inlineConfigCache.get(task.getTaskId());
    }

    private void launchUploadRunner(TransferTask task,
                                    S3Config config,
                                    TransferListener listener,
                                    Map<String, String> userMetadata) {
        final String taskId = task.getTaskId();
        UploadTaskRunner runner = new UploadTaskRunner(
                task,
                config,
                restClient,
                store,
                dispatcher,
                listener,
                userMetadata,
                new TaskRunner.CompletionHook() {
                    @Override
                    public void onFinished(String id, TaskRunner finishedRunner) {
                        activeRunners.remove(id, finishedRunner);
                    }
                }
        );
        activeRunners.put(taskId, runner);
        taskExecutor.execute(runner);
    }

    private void launchDownloadRunner(TransferTask task,
                                      S3Config config,
                                      TransferListener listener,
                                      boolean overwrite) {
        final String taskId = task.getTaskId();
        DownloadTaskRunner runner = new DownloadTaskRunner(
                task,
                config,
                restClient,
                store,
                dispatcher,
                listener,
                overwrite,
                new TaskRunner.CompletionHook() {
                    @Override
                    public void onFinished(String id, TaskRunner finishedRunner) {
                        activeRunners.remove(id, finishedRunner);
                    }
                }
        );
        activeRunners.put(taskId, runner);
        taskExecutor.execute(runner);
    }

    private void emitStateChanged(String taskId, final TransferTask task) {
        final TransferListener listener = listeners.get(taskId);
        if (listener != null) {
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    listener.onStateChanged(task);
                }
            });
        }
    }

    private void emitError(String taskId, final TransferTask task, final S3Exception error) {
        final TransferListener listener = listeners.get(taskId);
        if (listener != null) {
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    listener.onStateChanged(task);
                    listener.onError(task, error);
                }
            });
        }
    }

    private void emitDeleteSuccess(final DeleteCallback callback) {
        if (callback != null) {
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    callback.onSuccess();
                }
            });
        }
    }

    private void emitDeleteError(final DeleteCallback callback, final S3Exception error) {
        if (callback != null) {
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    callback.onError(error);
                }
            });
        }
    }

    private void emitListSuccess(final ListObjectsCallback callback, final ListObjectsResult result) {
        if (callback != null) {
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    callback.onSuccess(result);
                }
            });
        }
    }

    private void emitListError(final ListObjectsCallback callback, final S3Exception error) {
        if (callback != null) {
            dispatcher.dispatch(new Runnable() {
                @Override
                public void run() {
                    callback.onError(error);
                }
            });
        }
    }
}
