# 02. SDK 完整 API 文档

本文档列出 `com.smarteye.s3transfer` 包下所有公开类、方法、参数说明、默认值、状态机与完整调用示例。

---

## 一、核心类总览

| 类名 | 职责说明 |
| :--- | :--- |
| `S3TransferManager` | SDK 全局主入口（单例），负责平台配置注册、发起上传/下载、暂停/恢复/取消、删除远端对象与任务查询 |
| `S3Platform` | 支持的 S3 平台枚举（`MINIO`、`AWS_S3`、`ALIYUN_OSS`、`TENCENT_COS`、`CUSTOM`） |
| `S3Config` | 单个平台的连接参数、超时、并发分片数、重试次数配置 |
| `S3Credentials` | 不可变访问凭证（AK/SK + 可选 STS `sessionToken`） |
| `S3CredentialsProvider` | 凭证提供者接口（每次签名时调用，支持 STS 自动刷新） |
| `UploadRequest` | 单次上传请求参数（目标 `configId`、`bucket`、`objectKey`、本地文件、元数据等） |
| `DownloadRequest` | 单次下载请求参数（目标 `configId`、`bucket`、`objectKey`、本地目标文件、`overwrite` 等） |
| `TransferDirection` | 传输方向枚举（`UPLOAD`、`DOWNLOAD`） |
| `TransferHandle` | 传输任务控制句柄（快捷调用 `pause()` / `resume()` / `cancel()` / `getTask()`） |
| `TransferTask` | 上传/下载任务不可变快照（方向、状态、进度、分片数、ETag、错误信息） |
| `TransferState` | 任务生命周期状态枚举 |
| `TransferListener` | 任务事件回调接口（Android 默认切回主线程） |
| `TransferListenerAdapter` | `TransferListener` 空实现基类，便于按需重写 |
| `DeleteCallback` | 远端对象删除结果回调接口（Android 默认切回主线程） |
| `ListObjectsCallback` | 远端对象列举结果回调接口（Android 默认切回主线程） |
| `ListObjectsResult` | `ListObjectsV2` 分页列举结果（`objects`、`truncated`、`nextContinuationToken`） |
| `S3ObjectInfo` | 存储桶对象摘要模型（`key`、`size`、`eTag`、`lastModified`、`storageClass`） |
| `S3ErrorCode` | SDK 错误码常量 |
| `S3Exception` | 结构化异常（含 `errorCode`、`httpStatus`、`s3Code`、`requestId`、`retryable`） |

---

## 二、任务状态机

```mermaid
stateDiagram-v2
    [*] --> WAITING : upload() / download()
    WAITING --> UPLOADING : 上传工作线程开始执行
    WAITING --> DOWNLOADING : 下载工作线程开始执行
    UPLOADING --> PAUSED : pause() 或进程重启
    DOWNLOADING --> PAUSED : pause() 或进程重启
    PAUSED --> WAITING : resume()
    UPLOADING --> COMPLETED : 上传与合并完成
    DOWNLOADING --> COMPLETED : 下载与临时文件提交完成
    UPLOADING --> FAILED : 网络/签名/文件错误
    DOWNLOADING --> FAILED : 网络/签名/404/落盘错误
    FAILED --> WAITING : resume() 重试
    WAITING --> CANCELED : cancel()
    UPLOADING --> CANCELED : cancel() + AbortMultipartUpload
    DOWNLOADING --> CANCELED : cancel() + 清理 .s3tmp 临时文件
    PAUSED --> CANCELED : cancel()
    FAILED --> CANCELED : cancel()
    COMPLETED --> [*]
    CANCELED --> [*]
```

- **终态**（`state.isTerminal() == true`）：`COMPLETED`、`CANCELED`，不可再恢复。
- **活跃态**（`state.isActive() == true`）：`WAITING`、`UPLOADING`、`DOWNLOADING`。
- **可恢复态**：`PAUSED`、`FAILED`。

---

## 三、`S3TransferManager`

### 获取实例

```java
S3TransferManager manager = S3TransferManager.getInstance(context);
```

- 内部使用 `context.getApplicationContext()`，不会泄漏 Activity。
- 自动初始化 SQLite 数据库 `smarteye_s3_transfer.db`（Schema v2），并将上次杀进程遗留的 `WAITING / UPLOADING / DOWNLOADING` 任务恢复为 `PAUSED`。

### 方法清单

| 方法签名 | 说明 |
| :--- | :--- |
| `registerConfig(String configId, S3Config config)` | 注册（或覆盖）一个平台配置，返回 `this` 支持链式调用 |
| `unregisterConfig(String configId)` | 移除已注册的平台配置 |
| `getConfig(String configId)` | 获取指定 `configId` 对应的配置，不存在返回 `null` |
| `TransferHandle upload(UploadRequest request, TransferListener listener)` | 异步发起上传任务，立即返回控制句柄 |
| `TransferHandle download(DownloadRequest request, TransferListener listener)` | 异步发起下载任务（大文件自动启用并发 HTTP Range 分片下载与断点续传），立即返回控制句柄 |
| `void pause(String taskId)` | 暂停指定任务（立即中止底层 Socket IO，上传保留 `UploadId`、下载保留 `.s3tmp` 临时文件与已完成分片） |
| `void pauseAll()` | 暂停当前所有活跃任务 |
| `void resume(String taskId, TransferListener listener)` | 恢复任务（使用已注册的 `configId` 配置） |
| `void resume(String taskId, S3Config overrideConfig, TransferListener listener)` | 恢复任务并显式传入配置（推荐用于重启后注入最新 STS 凭证） |
| `void cancel(String taskId)` | 取消任务（上传异步发送 `AbortMultipartUpload` 清理服务端碎片，下载删除 `.s3tmp` 临时文件） |
| `void deleteTask(String taskId)` | 删除本地任务与分片记录（活跃任务会先触发取消并阻止回写 SQLite 残留；未完成下载任务会同时清理 `.s3tmp`） |
| `void deleteTask(String taskId, boolean deleteRemoteObject, DeleteCallback callback)` | 删除任务记录，并可选同时删除远端存储桶中的对象（或中止未完成分片会话）；已完成任务在远端删除成功后才删本地记录 |
| `void deleteTask(String taskId, S3Config overrideConfig, boolean deleteRemoteObject, DeleteCallback callback)` | 同上，支持显式传入覆写配置（如进程重启后使用最新凭证） |
| `void deleteRemoteObject(String configId, String bucket, String objectKey, DeleteCallback callback)` | 直接删除指定已注册平台存储桶中的远端对象（404 / `NoSuchKey` 幂等视为成功） |
| `void deleteRemoteObject(S3Config config, String bucket, String objectKey, DeleteCallback callback)` | 同上，直接传入 `S3Config` 实例 |
| `void listObjects(String configId, String bucket, String prefix, ListObjectsCallback callback)` | 分页列举已注册平台存储桶中的对象（`ListObjectsV2`，默认 `maxKeys = 200`） |
| `void listObjects(S3Config config, String bucket, String prefix, ListObjectsCallback callback)` | 同上，直接传入 `S3Config` 实例 |
| `void listObjects(String configId, String bucket, String prefix, int maxKeys, String continuationToken, ListObjectsCallback callback)` | 分页列举存储桶对象（支持自定义 `maxKeys`（1~1000）与 `continuationToken` 翻页） |
| `void listObjects(S3Config config, String bucket, String prefix, int maxKeys, String continuationToken, ListObjectsCallback callback)` | 同上，直接传入 `S3Config` 实例 |
| `TransferTask getTask(String taskId)` | 查询单个任务最新快照 |
| `List<TransferTask> getAllTasks()` | 查询全部持久化任务（按创建时间倒序） |
| `void setListener(String taskId, TransferListener listener)` | 重新绑定/替换监听器（如页面重建后） |
| `void removeListener(String taskId)` | 解绑监听器，防止内存泄漏 |
| `void setLogEnabled(boolean enabled)` | 开启/关闭内部 `SmartEyeS3` 日志（默认开启） |
| `void shutdown()` | 暂停所有任务并关闭线程池（一般仅在自定义实例或测试中使用） |

---

## 四、`S3Config` 与默认值

### 快捷工厂方法

```java
S3Config.minio(endpoint, accessKey, secretKey)
S3Config.minio(endpoint, credentialsProvider)

S3Config.awsS3(region, accessKey, secretKey)
S3Config.awsS3(region, credentialsProvider)

S3Config.aliyunOss(endpoint, region, accessKey, secretKey)
S3Config.aliyunOss(endpoint, region, credentialsProvider)

S3Config.tencentCos(endpoint, region, accessKey, secretKey)
S3Config.tencentCos(endpoint, region, credentialsProvider)

S3Config.custom(endpoint, region, accessKey, secretKey)
S3Config.custom(endpoint, region, credentialsProvider)
```

### Builder 参数与默认值

| 方法 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `endpoint(String)` | 必填 | - | 必须以 `http://` 或 `https://` 开头，不含 bucket 名 |
| `region(String)` | 必填 | - | SigV4 签名使用的 Region（如 `us-east-1`、`cn-hangzhou`、`ap-guangzhou`） |
| `defaultBucket(String)` | 可选 | `null` | 默认桶名；`UploadRequest` / `DownloadRequest` 未传 bucket 时回退使用此值 |
| `credentials(ak, sk)` | 二选一 | - | 静态永久凭证 |
| `credentials(ak, sk, token)` | 二选一 | - | 静态 STS 临时凭证 |
| `credentialsProvider(provider)` | 二选一 | - | 动态凭证提供者（每次 HTTP 签名调用，强烈推荐） |
| `pathStyleAccess(boolean)` | 可选 | 随平台 | `true`: `endpoint/bucket/key`；`false`: `bucket.endpoint/key` |
| `partSizeBytes(long)` | 可选 | `5MB` | 单个分片大小，标准 S3 要求 `>= 5MB` |
| `multipartThresholdBytes(long)` | 可选 | `5MB` | 大于此大小时，上传走 `Multipart Upload`（否则单次 `PUT`），下载在服务端支持 Range 时走并发分片（否则单流 `GET`） |
| `maxConcurrentParts(int)` | 可选 | `3` | 单任务分片并发上传/下载数（`1..8`） |
| `maxRetries(int)` | 可选 | `3` | 可重试错误的最大重试次数（指数退避） |
| `connectTimeoutMs(int)` | 可选 | `15000` | 连接超时（毫秒） |
| `readTimeoutMs(int)` | 可选 | `60000` | 读取超时（毫秒） |
| `writeTimeoutMs(int)` | 可选 | `60000` | 写入超时（毫秒） |
| `unsignedPayload(boolean)` | 可选 | `false` | `false` 流式计算真实 SHA-256（兼容最佳）；`true` 使用 `UNSIGNED-PAYLOAD` 节省一次文件读取（需目标平台 HTTPS 下支持） |

### `DownloadRequest.Builder` 参数

| 方法 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `taskId(String)` | 可选 | 自动生成 UUID | 自定义任务 ID，便于业务侧关联持久化记录 |
| `configId(String)` | 二选一 | - | 已通过 `registerConfig(...)` 注册的配置 ID（推荐，便于重启后恢复） |
| `config(S3Config)` | 二选一 | - | 内联 `S3Config` 实例 |
| `bucket(String)` | 可选 | `defaultBucket` | 远端对象所在 Bucket；为空时回退使用 `S3Config.getDefaultBucket()` |
| `objectKey(String)` | 必填 | - | 远端对象路径 Key（前导 `/` 会被自动去除） |
| `destinationFile(File)` | 必填 | - | 本地落盘目标文件（下载过程中使用 `<path>.s3tmp` 临时文件） |
| `overwrite(boolean)` | 可选 | `true` | 目标文件已存在时是否允许覆盖；`false` 且文件已存在时触发 `INVALID_ARGUMENT` |

### `TransferTask` 方向与进度相关方法

| 方法签名 | 说明 |
| :--- | :--- |
| `TransferDirection getDirection()` | 返回任务方向（`UPLOAD` 或 `DOWNLOAD`，默认不会为 `null`） |
| `long getTransferredBytes()` | 返回已传输字节数（上传与下载任务均适用，等价于 `getUploadedBytes()`） |

---

## 五、回调接口与线程模型

### `TransferListener`

```java
public interface TransferListener {
    void onStateChanged(TransferTask task);
    void onProgressChanged(TransferTask task, long uploadedBytes, long totalBytes);
    void onCompleted(TransferTask task);
    void onError(TransferTask task, S3Exception error);
}
```

### `DeleteCallback`

```java
public interface DeleteCallback {
    void onSuccess();
    void onError(S3Exception error);
}
```

### `ListObjectsCallback`

```java
public interface ListObjectsCallback {
    void onSuccess(ListObjectsResult result);
    void onError(S3Exception error);
}
```

- **线程保证**：通过 `S3TransferManager.getInstance(context)` 获取的单例，`TransferListener`、`DeleteCallback` 与 `ListObjectsCallback` 的所有回调默认派发到 **Android 主线程（`Looper.getMainLooper()`）**，可直接更新 UI。
- **幂等删除语义**：当服务端返回 HTTP `404` 或 S3 错误码 `NoSuchKey` 时，`DeleteCallback.onSuccess()` 会被调用（视为远端已清理完毕）。
- **进度节流**：`onProgressChanged` 内部按约 `100ms` 节流，并在分片完成/全部完成时强制触发一次。

---

## 六、`S3ErrorCode` 错误码说明

| 错误码 | 含义 | 可否直接 `resume()` |
| :--- | :--- | :--- |
| `INVALID_ARGUMENT` | 请求参数非法 | 否，需修正参数 |
| `CONFIG_NOT_FOUND` | 未注册 `configId` 或未传 `overrideConfig` | 补齐配置后可以 |
| `FILE_NOT_FOUND` | 本地文件不存在、无法读取或无法写入/创建（含目标目录创建失败） | 文件或目录问题解决后可以 |
| `FILE_MODIFIED` | 断点期间本地文件大小或修改时间发生变化 | 否，需删除后重新上传 |
| `NETWORK_ERROR` | 超时、断网、DNS 失败 | 网络恢复后可以 |
| `HTTP_ERROR` | 服务端返回其他非 2xx 错误 | 视具体 HTTP 状态码 |
| `SIGNATURE_ERROR` | HTTP 403、AK/SK 错误、Region 不匹配或 STS 过期 | 修正凭证/配置后可以 |
| `XML_PARSE_ERROR` | XML 响应解析失败 | 排查服务端返回内容 |
| `NO_SUCH_UPLOAD` | 服务端分片会话已过期 | SDK 内部已自动重建会话 |
| `OBJECT_NOT_FOUND` | 远端对象不存在（HTTP 404 / `NoSuchKey`） | 否，需确认 `objectKey` |
| `UPLOAD_ABORTED` | 任务被用户暂停或取消 | 暂停可恢复，取消不可恢复 |
| `UNKNOWN` | 其他未预期异常 | 排查日志后重试 |

---

## 七、完整使用示例（Java）

### 1. 同时注册多个 S3 平台并上传

```java
S3TransferManager manager = S3TransferManager.getInstance(context);

// 注册 MinIO
manager.registerConfig("minio",
        S3Config.minio("http://192.168.1.10:9000", "minioadmin", "minioadmin")
                .defaultBucket("smarteye-media")
                .build());

// 注册阿里云 OSS（注意强制 Virtual-Hosted-Style，factory 已默认 false）
manager.registerConfig("oss",
        S3Config.aliyunOss("https://oss-cn-hangzhou.aliyuncs.com", "cn-hangzhou", "yourAK", "yourSK")
                .defaultBucket("your-oss-bucket")
                .build());

// 注册腾讯云 COS（注意 bucket 必须带 -APPID）
manager.registerConfig("cos",
        S3Config.tencentCos("https://cos.ap-guangzhou.myqcloud.com", "ap-guangzhou", "yourAK", "yourSK")
                .defaultBucket("your-bucket-1250000000")
                .build());

// 注册 AWS S3
manager.registerConfig("aws",
        S3Config.awsS3("ap-southeast-1", "yourAK", "yourSK")
                .defaultBucket("your-aws-bucket")
                .build());

// 发起上传到 MinIO
UploadRequest request = UploadRequest.newBuilder()
        .configId("minio")
        .objectKey("videos/2026/record.mp4")
        .file(new File(context.getFilesDir(), "record.mp4"))
        .contentType("video/mp4")
        .putMetadata("device-id", "cam-001")
        .build();

TransferHandle handle = manager.upload(request, new TransferListenerAdapter() {
    @Override
    public void onProgressChanged(TransferTask task, long uploadedBytes, long totalBytes) {
        int percent = task.getProgressPercent();
        // 直接更新 UI 进度条
    }

    @Override
    public void onCompleted(TransferTask task) {
        String eTag = task.getETag();
    }

    @Override
    public void onError(TransferTask task, S3Exception error) {
        String code = error.getErrorCode();
        String msg = error.getMessage();
    }
});
```

### 2. 暂停、恢复、取消

```java
// 暂停（保留 UploadId 与已完成分片）
handle.pause();

// 恢复（自动 ListParts 对账，跳过已上传分片）
handle.resume();

// 取消（中止网络请求 + 异步调用 AbortMultipartUpload 清理服务端碎片）
handle.cancel();
```

### 3. App 重启后恢复未完成任务

```java
S3TransferManager manager = S3TransferManager.getInstance(context);

// 重新注册平台配置（因为密钥不会落盘到 SQLite）
manager.registerConfig("oss",
        S3Config.aliyunOss("https://oss-cn-hangzhou.aliyuncs.com", "cn-hangzhou", "yourAK", "yourSK")
                .defaultBucket("your-oss-bucket")
                .build());

// 查询历史任务列表
List<TransferTask> tasks = manager.getAllTasks();
for (TransferTask task : tasks) {
    if (task.getState() == TransferState.PAUSED || task.getState() == TransferState.FAILED) {
        manager.resume(task.getTaskId(), listener);
    }
}
```

### 4. 对接 STS 临时凭证（推荐生产环境使用）

```java
S3CredentialsProvider stsProvider = new S3CredentialsProvider() {
    @Override
    public S3Credentials getCredentials() {
        // 此处通常返回内存中缓存的未过期 STS 凭证；
        // 若即将过期，可同步调用自家业务后端刷新。
        // 注意：不要在此处直接读写主线程 UI（该方法在 SDK 工作线程调用）。
        return new S3Credentials(tempAk, tempSk, tempSessionToken);
    }
};

S3Config config = S3Config.aliyunOss("https://oss-cn-hangzhou.aliyuncs.com", "cn-hangzhou", stsProvider)
        .defaultBucket("your-oss-bucket")
        .build();
```

### 5. 删除任务与远端存储桶文件

```java
// 1. 删除任务并联动删除远端存储桶中的文件（已完成任务远端删除成功后才删本地 SQLite 记录）
// 若进程重启后尚未 registerConfig，可改用带 overrideConfig 的重载：
// manager.deleteTask(taskId, overrideConfig, true, callback);
manager.deleteTask(taskId, true, new DeleteCallback() {
    @Override
    public void onSuccess() {
        // 已删除远端文件及本地记录（未完成任务则已中止远端分片并清理本地记录）
    }

    @Override
    public void onError(S3Exception error) {
        // 远端删除失败时，本地记录会被保留以便重试
    }
});

// 2. 直接按平台配置 + Bucket + ObjectKey 删除远端对象（404 / NoSuchKey 幂等视为成功）
manager.deleteRemoteObject("minio", "smarteye-media", "videos/2026/record.mp4", new DeleteCallback() {
    @Override
    public void onSuccess() { }

    @Override
    public void onError(S3Exception error) { }
});
```

### 6. 文件下载与断点续传

```java
DownloadRequest downloadRequest = DownloadRequest.newBuilder()
        .configId("minio")
        .bucket("smarteye-media")
        .objectKey("videos/2026/record.mp4")
        .destinationFile(new File(context.getExternalFilesDir(null), "record.mp4"))
        .overwrite(true) // 默认 true；设为 false 且目标文件已存在时将报错
        .build();

TransferHandle handle = manager.download(downloadRequest, new TransferListenerAdapter() {
    @Override
    public void onProgressChanged(TransferTask task, long transferredBytes, long totalBytes) {
        int percent = task.getProgressPercent();
    }

    @Override
    public void onCompleted(TransferTask task) {
        // 已原子提交到目标文件 task.getLocalFilePath()，临时文件 .s3tmp 已自动清理
    }

    @Override
    public void onError(TransferTask task, S3Exception error) {
        // 远端不存在时 error.getErrorCode() 为 S3ErrorCode.OBJECT_NOT_FOUND
    }
});

// 同样支持 pause() / resume() / cancel()
handle.pause();
handle.resume();
```

### 7. 列举存储桶文件列表（`ListObjectsV2`）

```java
manager.listObjects("minio", "smarteye-media", "demo/", 100, null, new ListObjectsCallback() {
    @Override
    public void onSuccess(ListObjectsResult result) {
        for (S3ObjectInfo obj : result.getObjects()) {
            String key = obj.getKey();
            long size = obj.getSize();
            // 可直接用 key 构建 DownloadRequest 发起下载
        }
        if (result.isTruncated() && result.getNextContinuationToken() != null) {
            // 传入 result.getNextContinuationToken() 继续拉取下一页
        }
    }

    @Override
    public void onError(S3Exception error) {
        // 错误处理
    }
});
```
