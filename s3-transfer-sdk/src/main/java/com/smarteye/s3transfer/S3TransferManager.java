package com.smarteye.s3transfer;

import android.content.Context;

import com.smarteye.s3transfer.internal.engine.CallbackDispatcher;
import com.smarteye.s3transfer.internal.engine.MainThreadDispatcher;
import com.smarteye.s3transfer.internal.engine.TransferEngine;
import com.smarteye.s3transfer.internal.store.SqliteTransferStore;
import com.smarteye.s3transfer.internal.store.TransferStore;
import com.smarteye.s3transfer.internal.util.S3Log;

import java.util.List;

/**
 * 多平台 S3 协议文件传输管理器（SDK 对外主入口）。
 *
 * <p>支持同时注册多个 S3 兼容平台（MinIO、AWS S3、阿里云 OSS、腾讯云 COS 等），
 * 提供大文件自动分片上传、并发 HTTP Range 分片下载、SQLite 持久化断点续传、
 * 暂停/恢复/取消、存储桶对象列举（ListObjectsV2）、远端对象删除以及实时进度回调。</p>
 *
 * <p>典型用法：</p>
 * <pre>{@code
 * S3TransferManager manager = S3TransferManager.getInstance(context);
 * manager.registerConfig("minio", S3Config.minio("http://192.168.1.10:9000", "ak", "sk")
 *         .defaultBucket("videos")
 *         .build());
 *
 * UploadRequest request = UploadRequest.newBuilder()
 *         .configId("minio")
 *         .objectKey("2026/demo.mp4")
 *         .file(localFile)
 *         .build();
 * TransferHandle handle = manager.upload(request, listener);
 * }</pre>
 */
public final class S3TransferManager {

    private static volatile S3TransferManager instance;

    private final TransferEngine engine;

    /**
     * 获取全局单例（使用 Android 原生 SQLite 持久化与主线程回调派发）。
     */
    public static S3TransferManager getInstance(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("context 不能为空");
        }
        if (instance == null) {
            synchronized (S3TransferManager.class) {
                if (instance == null) {
                    SqliteTransferStore store = new SqliteTransferStore(context.getApplicationContext());
                    MainThreadDispatcher dispatcher = new MainThreadDispatcher();
                    instance = new S3TransferManager(store, dispatcher);
                }
            }
        }
        return instance;
    }

    /**
     * 自定义存储与回调派发器构造函数（适用于单元测试或高级自定义场景）。
     */
    public S3TransferManager(TransferStore store, CallbackDispatcher dispatcher) {
        if (store == null) {
            throw new IllegalArgumentException("store 不能为空");
        }
        if (dispatcher == null) {
            throw new IllegalArgumentException("dispatcher 不能为空");
        }
        this.engine = new TransferEngine(store, dispatcher);
    }

    /**
     * 注册一个 S3 平台配置（支持同时注册多个平台，通过 {@code configId} 区分）。
     */
    public S3TransferManager registerConfig(String configId, S3Config config) {
        engine.registerConfig(configId, config);
        return this;
    }

    /**
     * 移除已注册的平台配置。
     */
    public void unregisterConfig(String configId) {
        engine.unregisterConfig(configId);
    }

    /**
     * 获取已注册的平台配置。
     */
    public S3Config getConfig(String configId) {
        return engine.getConfig(configId);
    }

    /**
     * 发起文件上传任务（异步执行）。
     *
     * @param request  上传请求参数。
     * @param listener 状态与进度回调监听器（可传 {@code null}）。
     * @return 任务控制句柄 {@link TransferHandle}。
     */
    public TransferHandle upload(UploadRequest request, TransferListener listener) {
        if (request == null) {
            throw new IllegalArgumentException("request 不能为空");
        }
        String taskId = engine.enqueueUpload(request, listener);
        return new TransferHandle(taskId, this);
    }

    /**
     * 发起文件下载任务（异步执行；大文件自动启用并发 HTTP Range 分片下载与断点续传）。
     *
     * @param request  下载请求参数。
     * @param listener 状态与进度回调监听器（可传 {@code null}）。
     * @return 任务控制句柄 {@link TransferHandle}。
     */
    public TransferHandle download(DownloadRequest request, TransferListener listener) {
        if (request == null) {
            throw new IllegalArgumentException("request 不能为空");
        }
        String taskId = engine.enqueueDownload(request, listener);
        return new TransferHandle(taskId, this);
    }

    /**
     * 暂停指定任务（立即中止当前网络 IO；上传保留 UploadId、下载保留 .s3tmp 临时文件与已完成分片以便续传）。
     */
    public void pause(String taskId) {
        engine.pause(taskId);
    }

    /**
     * 暂停全部活跃中的传输任务（上传与下载）。
     */
    public void pauseAll() {
        engine.pauseAll();
    }

    /**
     * 恢复已暂停或失败的任务（复用已注册的 {@code configId} 对应配置）。
     */
    public void resume(String taskId, TransferListener listener) {
        engine.resume(taskId, null, listener);
    }

    /**
     * 恢复已暂停或失败的任务，并显式传入覆写配置（例如 App 重启后传入最新 STS 凭证）。
     */
    public void resume(String taskId, S3Config overrideConfig, TransferListener listener) {
        engine.resume(taskId, overrideConfig, listener);
    }

    /**
     * 取消任务（中止网络请求；上传异步发送 AbortMultipartUpload 清理服务端碎片，下载删除 .s3tmp 临时文件）。
     */
    public void cancel(String taskId) {
        engine.cancel(taskId);
    }

    /**
     * 删除本地任务记录（活跃任务会先触发取消并阻止回写 SQLite；未完成下载任务会清理 .s3tmp 临时文件）。
     */
    public void deleteTask(String taskId) {
        engine.deleteTask(taskId);
    }

    /**
     * 删除任务记录，并可选同时删除远端存储桶中的对象（或中止未完成的分片会话）。
     *
     * <p>若任务状态为 {@link TransferState#COMPLETED} 且 {@code deleteRemoteObject} 为 {@code true}，
     * 会先调用 S3 {@code DeleteObject}；远端删除成功后才删除本地记录。</p>
     */
    public void deleteTask(String taskId, boolean deleteRemoteObject, DeleteCallback callback) {
        engine.deleteTask(taskId, null, deleteRemoteObject, callback);
    }

    /**
     * 删除任务记录，并可选同时删除远端存储桶中的对象（支持显式传入覆写配置）。
     */
    public void deleteTask(String taskId,
                           S3Config overrideConfig,
                           boolean deleteRemoteObject,
                           DeleteCallback callback) {
        engine.deleteTask(taskId, overrideConfig, deleteRemoteObject, callback);
    }

    /**
     * 直接删除指定已注册平台存储桶中的远端对象（异步执行，404 / NoSuchKey 幂等视为成功）。
     */
    public void deleteRemoteObject(String configId,
                                   String bucket,
                                   String objectKey,
                                   DeleteCallback callback) {
        engine.deleteRemoteObject(configId, bucket, objectKey, callback);
    }

    /**
     * 直接删除指定配置存储桶中的远端对象（异步执行，404 / NoSuchKey 幂等视为成功）。
     */
    public void deleteRemoteObject(S3Config config,
                                   String bucket,
                                   String objectKey,
                                   DeleteCallback callback) {
        engine.deleteRemoteObject(config, bucket, objectKey, callback);
    }

    /**
     * 分页列举已注册平台存储桶中的对象（默认每页最多 200 条）。
     */
    public void listObjects(String configId,
                            String bucket,
                            String prefix,
                            ListObjectsCallback callback) {
        engine.listObjects(configId, bucket, prefix, 200, null, callback);
    }

    /**
     * 分页列举指定配置存储桶中的对象（默认每页最多 200 条）。
     */
    public void listObjects(S3Config config,
                            String bucket,
                            String prefix,
                            ListObjectsCallback callback) {
        engine.listObjects(config, bucket, prefix, 200, null, callback);
    }

    /**
     * 分页列举已注册平台存储桶中的对象（{@code ListObjectsV2}）。
     */
    public void listObjects(String configId,
                            String bucket,
                            String prefix,
                            int maxKeys,
                            String continuationToken,
                            ListObjectsCallback callback) {
        engine.listObjects(configId, bucket, prefix, maxKeys, continuationToken, callback);
    }

    /**
     * 分页列举指定配置存储桶中的对象（{@code ListObjectsV2}）。
     */
    public void listObjects(S3Config config,
                            String bucket,
                            String prefix,
                            int maxKeys,
                            String continuationToken,
                            ListObjectsCallback callback) {
        engine.listObjects(config, bucket, prefix, maxKeys, continuationToken, callback);
    }

    /**
     * 查询指定任务的最新快照。
     */
    public TransferTask getTask(String taskId) {
        return engine.getTask(taskId);
    }

    /**
     * 查询本地持久化的全部任务（按创建时间倒序排列）。
     */
    public List<TransferTask> getAllTasks() {
        return engine.getAllTasks();
    }

    /**
     * 绑定或替换指定任务的监听器（例如页面重建后重新绑定）。
     */
    public void setListener(String taskId, TransferListener listener) {
        engine.setListener(taskId, listener);
    }

    /**
     * 解绑指定任务的监听器，避免内存泄漏。
     */
    public void removeListener(String taskId) {
        engine.removeListener(taskId);
    }

    /**
     * 开启或关闭 SDK 内部调试日志（默认开启）。
     */
    public void setLogEnabled(boolean enabled) {
        S3Log.setEnabled(enabled);
    }

    /**
     * 关闭调度器（通常仅在自定义实例或测试结束时调用）。
     */
    public void shutdown() {
        engine.shutdown();
    }
}
