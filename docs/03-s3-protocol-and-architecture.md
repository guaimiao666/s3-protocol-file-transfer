# 03. S3 协议零基础讲解与 SDK 实现原理

如果你之前没有接触过 S3 协议，这篇文档会带你从零理解 **S3 核心概念、AWS SigV4 签名算法、分片上传协议流程**，以及 `:s3-transfer-sdk` 内部每一层是如何落地的。

---

## 一、S3 协议零基础速懂

**Amazon S3（Simple Storage Service）** 本质上是一套基于 **HTTP/HTTPS + XML** 的对象存储 REST API。因为接口简单、语义统一，MinIO、阿里云 OSS、腾讯云 COS、华为云 OBS、Ceph 等都实现了兼容层。

| 术语 | 通俗理解 | 示例 |
| :--- | :--- | :--- |
| **Endpoint** | 服务器接入地址 | `https://oss-cn-hangzhou.aliyuncs.com` / `http://192.168.1.10:9000` |
| **Region** | 数据中心区域标识（参与签名计算） | `us-east-1` / `cn-hangzhou` / `ap-guangzhou` |
| **Bucket（桶）** | 顶层容器，类似于磁盘分区或根目录 | `smarteye-media`（腾讯云需带 `-APPID`） |
| **Object Key（键）** | 文件在桶内的“完整路径”，S3 本身没有真正的文件夹 | `videos/2026/demo.mp4` |
| **ETag** | 服务端给文件/分片计算的唯一指纹（通常带双引号 `"..."`） | `"d41d8cd98f00b204e9800998ecf8427e"` |
| **UploadId** | 一次分片上传任务的全局会话 ID | `UPLOAD_XYZ_123` |
| **STS Token** | 服务端签发的临时访问凭证，避免在 App 里硬编码永久 AK/SK | `x-amz-security-token` 请求头 |

### 两种 URL 寻址风格（最常踩坑！）

1. **Path-Style（路径风格）**：`pathStyleAccess = true`
   ```text
   http://192.168.1.10:9000/smarteye-media/videos/2026/demo.mp4
                            └─ Bucket ──┘ └─ Object Key ─────┘
   ```
   常用于：**MinIO、内网 IP 部署、自定义测试环境**。

2. **Virtual-Hosted-Style（虚拟主机风格）**：`pathStyleAccess = false`
   ```text
   https://smarteye-media.oss-cn-hangzhou.aliyuncs.com/videos/2026/demo.mp4
           └─ Bucket ───┘ └──────── Endpoint ─────────┘ └─ Object Key ─────┘
   ```
   常用于：**AWS S3、阿里云 OSS（强制）、腾讯云 COS**。

---

## 二、AWS Signature Version 4 (SigV4) 签名详解

S3 不使用传统 Cookie/Bearer Token，而是**对每一个 HTTP 请求做 HMAC-SHA256 签名**，保证请求途中无法被篡改、也无法被重放。对应源码：[AwsV4Signer.java](../s3-transfer-sdk/src/main/java/com/smarteye/s3transfer/internal/crypto/AwsV4Signer.java)。

SigV4 签名固定分 **6 步**：

### Step 1：准备公共请求头
- `Host`：如果端口是默认端口（http:80 / https:443），**必须去掉端口**；否则**必须保留端口**（如 `192.168.1.10:9000`）。
- `x-amz-date`：UTC 时间，格式 `yyyyMMdd'T'HHmmss'Z'`（如 `20261225T080000Z`）。
- `x-amz-content-sha256`：请求体的 SHA-256 十六进制（小写），空 body 为固定值 `e3b0c44...b855`。
- `x-amz-security-token`：仅 STS 临时凭证时携带。

### Step 2：构造 CanonicalRequest（规范化请求）
```text
<HTTPMethod>\n
<CanonicalURI>\n
<CanonicalQueryString>\n
<CanonicalHeaders>\n
<SignedHeaders>\n
<HashedPayload>
```
**三个常见踩坑点（SDK 均已处理）：**
1. **URI 编码必须是 RFC 3986**：空格编成 `%20`（不能是 `+`），保留 `A-Z a-z 0-9 - _ . ~`，十六进制字母必须大写（如中文 `测试.mp4` -> `%E6%B5%8B%E8%AF%95.mp4`）。
2. **Query 参数必须排序且带等号**：例如初始化分片上传的 `?uploads`，在 `CanonicalQueryString` 里必须写成 **`uploads=`**。
3. **Header 名称全小写并按字典序排列**。

### Step 3：构造 StringToSign（待签名字符串）
```text
AWS4-HMAC-SHA256
20261225T080000Z
20261225/us-east-1/s3/aws4_request
<Hex(SHA256(CanonicalRequest))>
```

### Step 4：逐级派生 SigningKey（HMAC 链）
```text
kDate    = HMAC-SHA256("AWS4" + SecretKey, "20261225")
kRegion  = HMAC-SHA256(kDate, "us-east-1")
kService = HMAC-SHA256(kRegion, "s3")
kSigning = HMAC-SHA256(kService, "aws4_request")
```

### Step 5：计算最终 Signature
```text
signature = Hex(HMAC-SHA256(kSigning, StringToSign))
```

### Step 6：拼装 Authorization 请求头
```text
Authorization: AWS4-HMAC-SHA256 Credential=AKIA.../20261225/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=abcdef...
```

---

## 三、S3 Multipart Upload 分片上传协议流程

大文件（大于 5MB）不会一次性 `PUT`，而是拆成多个独立分片并发上传，最后通知服务端合并。S3 标准规定：
- 除最后一片外，每片大小 **>= 5MB**。
- 单个文件最多 **10,000** 片（SDK 遇到超大文件会自动放大 `partSize` 保证不超过 10,000 片）。

### 完整时序图

```mermaid
sequenceDiagram
    participant App as Android App
    participant SDK as S3TransferManager
    participant DB as SQLite 本地库
    participant S3 as S3 兼容平台

    App->>SDK: upload(file > 5MB)
    SDK->>S3: 1. POST /bucket/key?uploads
    S3-->>SDK: 200 XML <UploadId>xyz</UploadId>
    SDK->>DB: 保存 task(uploadId) 与所有 pending 分片

    par 并发上传分片 (默认 3 并发)
        SDK->>S3: 2. PUT ?partNumber=1&uploadId=xyz (0~5MB)
        S3-->>SDK: 200 Header ETag: "e1"
        SDK->>DB: 更新分片 1 = COMPLETED, ETag="e1"
    and
        SDK->>S3: 2. PUT ?partNumber=2&uploadId=xyz (5~10MB)
        S3-->>SDK: 200 Header ETag: "e2"
        SDK->>DB: 更新分片 2 = COMPLETED, ETag="e2"
    end

    Note over SDK,S3: 若中途暂停/杀进程，下次 resume() 先执行对账：
    opt 断点恢复 (resume)
        SDK->>S3: 3. GET ?uploadId=xyz (ListParts)
        S3-->>SDK: 200 XML 已收到的分片列表 (若 404 NoSuchUpload 则自动重头 Init)
        Note over SDK: 仅上传未完成的分片，跳过已上传分片
    end

    SDK->>S3: 4. POST ?uploadId=xyz (CompleteMultipartUpload XML)
    S3-->>SDK: 200 XML <ETag>"final-etag"</ETag>
    SDK->>DB: 更新 task = COMPLETED，清理分片行
    SDK-->>App: 主线程回调 onCompleted(task)

    opt 用户取消 (cancel)
        SDK->>S3: 5. DELETE ?uploadId=xyz (AbortMultipartUpload)
        S3-->>SDK: 204 No Content
        SDK->>DB: 更新 task = CANCELED，清理分片行
    end
```

### 各阶段真实 HTTP / XML 示例

1. **初始化（InitiateMultipartUpload）**
   - 请求：`POST /bucket/demo.mp4?uploads`
   - 响应：
     ```xml
     <InitiateMultipartUploadResult>
       <Bucket>bucket</Bucket>
       <Key>demo.mp4</Key>
       <UploadId>UPLOAD_XYZ_123</UploadId>
     </InitiateMultipartUploadResult>
     ```

2. **上传分片（UploadPart）**
   - 请求：`PUT /bucket/demo.mp4?partNumber=1&uploadId=UPLOAD_XYZ_123`（Body 为分片原始字节）
   - 响应：`200 OK`，响应头携带 `ETag: "5d41402abc4b2a76b9719d911017c592"`。

3. **合并分片（CompleteMultipartUpload）**
   - 请求：`POST /bucket/demo.mp4?uploadId=UPLOAD_XYZ_123`
     ```xml
     <CompleteMultipartUpload>
       <Part><PartNumber>1</PartNumber><ETag>"e1"</ETag></Part>
       <Part><PartNumber>2</PartNumber><ETag>"e2"</ETag></Part>
     </CompleteMultipartUpload>
     ```
   - **经典协议坑（HTTP 200 返回 Error）**：在合并阶段，AWS S3 及部分兼容平台可能先返回 HTTP `200 OK` 状态码，然后在响应体 XML 里返回 `<Error>` 节点。SDK 的 `S3XmlParser.parseCompleteResult()` 已显式检查根节点名，不会误判为成功！

---

## 四、SDK 内部架构与关键实现原理

```mermaid
flowchart TD
    A[宿主 App / Demo] --> B[S3TransferManager 公共门面]
    B --> C[TransferEngine 任务调度与配置中心]
    C --> D[UploadTaskRunner 上传状态机与并发分片]
    C --> L[DownloadTaskRunner 下载状态机与并发 Range]
    C -->|ListObjectsV2 / DeleteObject / 离线 Abort| E[S3RestClient 10 个核心 REST 接口与指数退避重试]
    D --> E
    L --> E
    E --> F[S3EndpointResolver 寻址风格转换]
    E --> G[AwsV4Signer SigV4 签名与流式 SHA-256]
    E --> H[FileSliceRequestBody RandomAccessFile 零 OOM 流式读取]
    E --> I[S3XmlParser XML 解析与构造]
    C --> J[SqliteTransferStore 断点元数据持久化 v2]
    D --> J
    L --> J
    C --> K[MainThreadDispatcher UI 线程回调派发]
    D --> K
    L --> K
```

### 1. 零 OOM 大文件分片读取（`FileSliceRequestBody`）
- 不把分片读进 `byte[]`。
- 使用 `RandomAccessFile.seek(offset)` 按固定 `32KB` 缓冲区边读边写入 OkHttp 的 `BufferedSink`。
- 计算分片 `SHA-256` 同样使用 `64KB` 流式缓冲区（`AwsV4Signer.sha256Hex(file, offset, length)`），上传数 GB 文件内存占用依然极低。

### 2. 秒级暂停与取消（`CallController`）
- 每个正在执行的 `OkHttp Call` 都会注册到 `activeCalls` 集合中。
- 当用户调用 `pause()` 或 `cancel()` 时：
  1. 原子置位 `pauseRequested` / `cancelRequested`；
  2. 立刻遍历调用 `call.cancel()` 中断阻塞中的 Socket IO；
  3. 同时在 `FileSliceRequestBody.writeTo()` 每个 32KB 循环检测 `isStopped()`；
  4. 工作分片线程在入口处检测到 `isStopped()` 后立即自然退出（避免 `shutdownNow()` 丢弃未执行 `FutureTask` 引发 `future.get()` 死锁），随后在主任务线程统一关闭线程池；
  5. 暂停时保留 SQLite 中的 `upload_id` 与已完成分片；取消时异步发送 `AbortMultipartUpload` 释放服务端存储空间。

### 3. SQLite 断点表设计与安全性（`SqliteTransferStore`）
数据库文件：`smarteye_s3_transfer.db`，包含两张表：

- **`s3_transfer_tasks`**：记录任务元信息（`task_id`、`config_id`、`direction`、`platform`、`endpoint`、`region`、`bucket`、`object_key`、`local_file_path`、`file_size`、`file_last_modified`、`upload_id`、`part_size`、`total_parts`、`completed_parts`、`uploaded_bytes`、`state`、`etag`、`error_code`、`error_message`、`created_at`、`updated_at`）。（Schema v2 通过 `ALTER TABLE` 平滑升级 `direction` 列，默认 `'UPLOAD'`。）
- **`s3_transfer_parts`**：记录每个分片的偏移量、长度、状态与服务端返回的 `etag`（联合主键 `(task_id, part_number)`）。

**两项安全保障**：
1. **绝不存储凭证**：`AccessKey`、`SecretKey`、`SessionToken` 从不落盘，重启后由宿主 App 通过 `registerConfig` 或 `overrideConfig` 重新注入。
2. **文件篡改校验**：恢复时对比本地文件的 `length()` 与 `lastModified()`，若与创建任务时不一致立即报 `FILE_MODIFIED`，防止把两个不同文件拼成一个损坏对象。

### 4. `ListParts` 对账与 `NoSuchUpload` 自愈
恢复分片上传时，SDK 先调用 `GET ?uploadId=...` 查询服务端已接收分片：
- 如果服务端已收到某分片（如上次上传完分片但写 SQLite 前 App 崩溃），自动补齐本地记录并**跳过重传**。
- 如果服务端返回 `404 NoSuchUpload`（分片会话已过期被清理），自动清空旧 `uploadId` 并重新 `InitiateMultipartUpload`。
- 如果网关未实现 `ListParts` 或暂时不可用，降级信任本地 SQLite 记录继续上传。

### 5. 瞬时错误自动重试
- 仅对**可重试错误**重试：网络 IO 异常、超时、HTTP `408 / 429 / 5xx`，以及 S3 XML 中的 `InternalError / SlowDown / ServiceUnavailable / RequestTimeout`。
- 对 `403 SignatureDoesNotMatch`、`InvalidAccessKeyId`、`AccessDenied`、`NoSuchUpload` 等不可重试错误直接失败，避免无效重试拖慢反馈。
- 退避策略：`300ms -> 600ms -> 1200ms ...`，并在等待期间每 50ms 检查暂停/取消标志。

### 6. 远端对象删除（`DeleteObject`）与独立控制线程池
- **协议细节**：发送标准 S3 `DELETE /bucket/key` 请求，空请求体携带 `x-amz-content-sha256: e3b0c44...b855`（`EMPTY_SHA256`）并经 SigV4 签名与指数退避重试；返回 `204 No Content`（或 2xx）表示成功，若返回 HTTP `404` 或 `NoSuchKey` 则按幂等语义视为已删除成功。
- **独立 `controlExecutor` 线程池**：`TransferEngine` 的上传调度线程池 `taskExecutor` 限制为最大 3 个并发任务。远端删除（`DeleteObject`）与离线取消（`AbortMultipartUpload`）均提交至独立的 `controlExecutor`（`Executors.newCachedThreadPool()`）执行，避免控制类请求在大文件上传占满工作线程时被排队阻塞。
- **`deleteTask(..., deleteRemoteObject = true)` 状态语义**：
  - 任务状态为 `COMPLETED`：先调用 `DeleteObject`，**远端删除成功后才清理本地 SQLite 记录与缓存**；若远端删除失败或缺少配置，则保留本地记录并回调 `DeleteCallback.onError(...)` 以便用户重试。
  - 任务未完成（`PENDING` / `WAITING` / `UPLOADING` / `DOWNLOADING` / `PAUSED` / `FAILED`）：若任务活跃则调用 `TaskRunner.requestDelete()`（先置位删除标记并解绑监听器，再中断网络 IO、清理远端分片或本地 `.s3tmp`，且禁止后续回调回写 `CANCELED` 到 SQLite，防止已删除记录“复活”）；非活跃任务则由上传在 `controlExecutor` 异步发送 `AbortMultipartUpload` 清理服务端碎片、下载直接删除 `.s3tmp`，同时立即删除本地记录并回调 `onSuccess()`。

### 7. 大文件并发 Range 分片下载（`DownloadTaskRunner`）
```mermaid
sequenceDiagram
    participant App as Android App
    participant SDK as DownloadTaskRunner
    participant DB as SQLite v2
    participant S3 as S3 兼容平台

    App->>SDK: download(objectKey, destFile)
    SDK->>S3: 1. HEAD /bucket/key (HeadObject)
    S3-->>SDK: 200 Content-Length, ETag, Accept-Ranges
    Note over SDK: 若续传时发现远端 ETag 或 size 变更，清理旧 .s3tmp 与分片记录重下

    alt 文件大小 <= 阈值 或 不支持 Range
        SDK->>S3: 2. GET /bucket/key (单流写入 .s3tmp)
    else 大文件且支持 Range
        SDK->>DB: 预分配 .s3tmp 并初始化分片表
        par 并发 Range 下载 (默认 3 并发)
            SDK->>S3: 2. GET Range: bytes=0-5242879
            S3-->>SDK: 206 Partial Content
            SDK->>DB: 标记分片 1 = COMPLETED
        and
            SDK->>S3: 2. GET Range: bytes=5242880-10485759
            S3-->>SDK: 206 Partial Content
            SDK->>DB: 标记分片 2 = COMPLETED
        end
    end

    SDK->>SDK: 3. 全部分片完成后原子 rename .s3tmp -> destFile (失败回退流式拷贝)
    SDK->>DB: 更新 task = COMPLETED，清理分片行
    SDK-->>App: 主线程回调 onCompleted(task)
```
- **零 OOM 流式写入**：使用固定 `32KB` 缓冲区边读网络流边通过 `RandomAccessFile.seek(offset)` 写入目标区间；若单分片下载字节数与预期不符则抛出可重试网络异常重新拉取该分片。
- **临时文件保护**：下载过程全部写入 `<destFile>.s3tmp`，仅在全部分片校验完毕后才原子提交到最终目标路径，避免半成品文件污染业务目录。
- **断点与变更检测**：暂停或进程被杀后保留 `.s3tmp` 与 SQLite 已完成分片；恢复时先 `HEAD` 校验远端 `size` 与 `ETag` 并严格检查 `tempFile.length() == meta.contentLength`，一致则跳过已完成分片续传，变更或尺寸异常则自动清理重下；若服务端未返回 `ETag`，分片完成标记自动使用占位值 `"DOWNLOADED"` 以保证续传校验正常通过。

### 8. 存储桶对象列举（`ListObjectsV2`）
- 发送 `GET /bucket?list-type=2`（可选 `prefix`、`max-keys`、`continuation-token`），携带 `EMPTY_SHA256` 经 SigV4 签名并在独立 `controlExecutor` 上异步执行。
- `S3XmlParser.parseListObjectsV2()` 使用原生 DOM 解析 `<ListBucketResult>` 中的 `<Contents>`、`<IsTruncated>` 和 `<NextContinuationToken>`（兼容带 XML 命名空间的响应并禁用外部实体防 XXE）。
