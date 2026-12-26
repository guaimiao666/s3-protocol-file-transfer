# SmartEye S3 Transfer Android SDK

![Java](https://img.shields.io/badge/Language-Java%208-orange)
![Android](https://img.shields.io/badge/Android-API%2021--30-green)
![AGP](https://img.shields.io/badge/AGP-3.5.4-blue)
![Gradle](https://img.shields.io/badge/Gradle-5.4.1-blue)
![AndroidX](https://img.shields.io/badge/AndroidX-None-brightgreen)
![AAR Size](https://img.shields.io/badge/Release%20AAR-~133%20KB-success)

纯 **Java** 自研的多平台 **S3 协议文件传输 Android SDK**（基于 **OkHttp 3.12.13** + **原生 SQLite** + **AWS Signature Version 4**），专为 **AGP 3.5.4 / Gradle 5.4.1 / 非 AndroidX / API 21+** 工程环境打造。零 Kotlin、零 AndroidX、零 AWS 历史包袱，独立封装为 `:s3-transfer-sdk` 模块（Release AAR 仅约 **133 KB**）。

---

## 核心特性

- **多平台统一接入**：一套 API 同时对接 **MinIO / AWS S3 / 阿里云 OSS / 腾讯云 COS / 自定义 S3 兼容网关**，支持同时注册多个平台并按 `configId` 隔离。
- **大文件自动分片上传**：文件大小 ≤ 阈值（默认 `5 MB`）走单次 `PutObject`；超过阈值自动切分片走标准 `Multipart Upload`（支持 `1~8` 并发分片上传，超大文件自动调整分片大小保证不超过 10,000 片）。
- **大文件并发 Range 分片下载**：小文件或服务端不支持 Range 时走单流 `GET`；大文件自动走 `HeadObject` + 并发 HTTP `Range` (`206 Partial Content`) 分片下载，支持临时文件（`.s3tmp`）断点续传、远端 `ETag` / 大小变更检测与完成后原子提交。
- **持久化断点续传与对账**：内置 SQLite（`smarteye_s3_transfer.db` v2）持久化任务方向、上传 `UploadId`、下载远端 `ETag` 与分片记录，进程重启后可恢复任务；上传恢复时自动调用 `ListParts` 与服务端对账跳过已完成分片；若服务端分片会话已过期（`NoSuchUpload`），自动重建会话。
- **秒级暂停 / 恢复 / 取消**：暂停与取消均立即通过 `OkHttp Call.cancel()` 中断底层 Socket IO；上传取消自动发送 `AbortMultipartUpload` 清理服务端碎片，下载取消自动清理 `.s3tmp` 临时文件。
- **远端对象列举（`ListObjectsV2`）**：支持按前缀与分页令牌列举存储桶文件列表（返回 `S3ObjectInfo`：`Key` / `Size` / `ETag` / `LastModified` / `StorageClass`），方便前端展示与点选下载。
- **远端对象删除与幂等清理**：支持通过 `deleteTask(taskId, true, callback)` 联动删除远端桶文件（已完成任务远端删除成功后再删本地记录），也支持 `deleteRemoteObject(...)` 直接删除远端对象（404 / `NoSuchKey` 幂等成功），通过独立控制线程池避免被并发上传阻塞。
- **零 OOM 流式传输**：通过 `RandomAccessFile` + 固定 `32 KB` / `64 KB` 缓冲区流式读取/写入分片并计算 SHA-256，大文件上传与下载均不占堆内存。
- **安全凭证设计**：支持永久 AK/SK 与 **STS 临时凭证动态刷新**（`S3CredentialsProvider`），**绝不将任何密钥写入 SQLite**。
- **自动错误重试**：针对超时、网络波动与 HTTP `408 / 429 / 5xx` 等可重试错误内置指数退避重试，对 `403` 签名/鉴权错误直接失败避免无效等待。
- **防协议踩坑**：严格 RFC 3986 URI 编码、非默认端口 `Host` 处理、XML 解析禁用外部实体（防 XXE）、识别 `CompleteMultipartUpload` HTTP `200` 返回 `<Error>` 陷阱。

---

## 支持平台速查

| 平台 | 工厂方法 | `endpoint` 示例 | `region` 示例 | `bucket` 说明 | 默认 `pathStyleAccess` |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **MinIO** | `S3Config.minio(...)` | `http://192.168.1.10:9000` | `us-east-1` | 普通桶名，如 `videos` | `true`（推荐） |
| **AWS S3** | `S3Config.awsS3(...)` | 自动生成 `https://s3.<region>.amazonaws.com` | `ap-southeast-1` | 全局唯一桶名 | `false`（默认） |
| **阿里云 OSS** | `S3Config.aliyunOss(...)` | `https://oss-cn-hangzhou.aliyuncs.com` | `cn-hangzhou`（无 `oss-` 前缀） | 普通桶名 | `false`（强制） |
| **腾讯云 COS** | `S3Config.tencentCos(...)` | `https://cos.ap-guangzhou.myqcloud.com` | `ap-guangzhou` | 需带 `-APPID`，如 `demo-1250000000` | `false`（推荐） |
| **自定义 S3** | `S3Config.custom(...)` | `https://s3.example.com` | 按网关要求 | 按网关要求 | `true`（可覆写） |

---

## 环境与规格

| 项目 | 规格 |
| :--- | :--- |
| 开发语言 | Java 8（无 Kotlin） |
| AGP / Gradle | `3.5.4` / `5.4.1` |
| SDK 版本 | `compileSdkVersion 30` / `minSdkVersion 21` / `targetSdkVersion 30` |
| AndroidX | 不使用（纯 Android Framework API） |
| 唯一运行时依赖 | `com.squareup.okhttp3:okhttp:3.12.13` |
| SDK 包名 | `com.smarteye.s3transfer` |
| Demo 包名 | `com.smarteye.s3transfer.demo` |

---

## 快速开始

### 1. 添加依赖

**方式 A：同工程模块依赖**

```groovy
// settings.gradle
include ':app', ':s3-transfer-sdk'

// app/build.gradle
dependencies {
    implementation project(':s3-transfer-sdk')
}
```

**方式 B：引入 Release AAR**

将 `s3-transfer-sdk/build/outputs/aar/s3-transfer-sdk-release.aar` 放入宿主 App 的 `app/libs/` 目录：

```groovy
// app/build.gradle
android {
    compileOptions {
        sourceCompatibility JavaVersion.VERSION_1_8
        targetCompatibility JavaVersion.VERSION_1_8
    }
    repositories {
        flatDir { dirs 'libs' }
    }
}

dependencies {
    implementation(name: 's3-transfer-sdk-release', ext: 'aar')
    // 本地 AAR 不会传递 Maven 依赖，需显式声明 OkHttp 3.12.x（纯 Java、非 AndroidX）
    implementation 'com.squareup.okhttp3:okhttp:3.12.13'
}
```

> 对接内网明文 `http://` MinIO 时，Android 9+ 需在 `AndroidManifest.xml` 中配置 `android:usesCleartextTraffic="true"` 或 `network_security_config.xml`，详见 [集成指南](docs/01-integration-guide.md)。

### 2. 初始化与上传（Java）

```java
// 1. 获取全局单例
S3TransferManager manager = S3TransferManager.getInstance(context);

// 2. 注册一个或多个 S3 平台配置（支持动态 STS S3CredentialsProvider）
manager.registerConfig("minio",
        S3Config.minio("http://192.168.1.10:9000", "yourAK", "yourSK")
                .defaultBucket("smarteye-media")
                .build());

// 3. 构建上传请求
UploadRequest request = UploadRequest.newBuilder()
        .configId("minio")
        .objectKey("videos/2026/demo.mp4")
        .file(localFile)
        .contentType("video/mp4")
        .putMetadata("device-id", "cam-001")
        .build();

// 4. 发起异步上传（回调默认派发到 Android 主线程，可直接更新 UI）
TransferHandle handle = manager.upload(request, new TransferListenerAdapter() {
    @Override
    public void onProgressChanged(TransferTask task, long uploadedBytes, long totalBytes) {
        int percent = task.getProgressPercent();
    }

    @Override
    public void onCompleted(TransferTask task) {
        String eTag = task.getETag();
    }

    @Override
    public void onError(TransferTask task, S3Exception error) {
        // error.getErrorCode() / error.getS3Code() / error.getMessage()
    }
});

// 5. 任务控制
handle.pause();   // 暂停（保留 UploadId 与已完成分片）
handle.resume();  // 恢复（自动 ListParts 对账并跳过已完成分片）
handle.cancel();  // 取消（中止 IO 并通知服务端 AbortMultipartUpload）

// 6. 删除远端桶文件（已完成任务远端删除成功后再删本地记录）
manager.deleteTask(handle.getTaskId(), true, new DeleteCallback() {
    @Override
    public void onSuccess() { }

    @Override
    public void onError(S3Exception error) { }
});

// 也可直接按 Bucket + ObjectKey 删除远端对象（404 / NoSuchKey 幂等视为成功）
manager.deleteRemoteObject("minio", "smarteye-media", "videos/2026/demo.mp4", null);

// 7. 发起文件下载（大文件自动启用并发 HTTP Range 分片下载与断点续传）
DownloadRequest downloadRequest = DownloadRequest.newBuilder()
        .configId("minio")
        .objectKey("videos/2026/demo.mp4")
        .destinationFile(new File(context.getExternalFilesDir(null), "demo.mp4"))
        .overwrite(true)
        .build();
TransferHandle downloadHandle = manager.download(downloadRequest, new TransferListenerAdapter() {
    @Override
    public void onProgressChanged(TransferTask task, long transferredBytes, long totalBytes) {
        int percent = task.getProgressPercent();
    }

    @Override
    public void onCompleted(TransferTask task) {
        String savedPath = task.getLocalFilePath();
    }
});
```

---

## 架构概览

```mermaid
flowchart TD
    A[宿主 App / Demo] --> B[S3TransferManager 公共门面]
    B --> C[TransferEngine 任务调度与多平台配置中心]
    C --> D[UploadTaskRunner 上传状态机与并发分片]
    C --> L[DownloadTaskRunner 下载状态机与并发 Range]
    C -->|ListObjectsV2 / DeleteObject / 离线 Abort| E[S3RestClient REST 接口封装与指数退避重试]
    D --> E
    L --> E
    E --> F[S3EndpointResolver 寻址风格转换]
    E --> G[AwsV4Signer SigV4 签名与流式 SHA-256]
    E --> H[FileSliceRequestBody RandomAccessFile 零 OOM 流式读取]
    E --> I[S3XmlParser XML 解析与构造]
    C --> J[SqliteTransferStore 断点元数据持久化]
    D --> J
    L --> J
    C --> K[MainThreadDispatcher UI 线程回调派发]
    D --> K
    L --> K
```

---

## 目录结构

```text
s3-protocol-file-transfer/
├── app/                                      # 可运行 Demo 应用（依赖 :s3-transfer-sdk）
│   └── src/main/java/com/smarteye/s3transfer/demo/
│       ├── MainActivity.java                 # 平台切换、12MB 测试文件、上传、下载、删除与实时日志
│       ├── PlatformConfigStore.java          # 按平台独立持久化缓存配置（SharedPreferences）
│       ├── ScrollableListView.java           # 嵌套 ScrollView 内可顺畅滑动的任务列表
│       └── TaskListAdapter.java              # 持久化任务列表与暂停/恢复/取消/删除
├── s3-transfer-sdk/                          # 独立 SDK Library 模块（可打 AAR）
│   ├── consumer-rules.pro                    # 下游混淆规则
│   └── src/
│       ├── main/java/com/smarteye/s3transfer/
│       │   ├── S3TransferManager.java        # SDK 对外主入口（单例）
│       │   ├── S3Config.java                 # 多平台配置与快捷工厂方法
│       │   ├── S3Platform.java               # 平台枚举与默认寻址风格
│       │   ├── S3Credentials.java            # AK/SK + 可选 STS Token
│       │   ├── S3CredentialsProvider.java    # 动态凭证提供者接口
│       │   ├── UploadRequest.java            # 上传请求构造器
│       │   ├── DownloadRequest.java          # 下载请求构造器
│       │   ├── TransferDirection.java        # 上传/下载方向枚举
│       │   ├── TransferTask.java             # 任务快照模型
│       │   ├── TransferState.java            # 状态枚举
│       │   ├── TransferHandle.java           # 单任务控制句柄
│       │   ├── TransferListener.java         # 状态与进度监听接口
│       │   ├── TransferListenerAdapter.java  # 监听空实现适配器
│       │   ├── DeleteCallback.java           # 远端对象删除结果回调
│       │   ├── ListObjectsCallback.java      # 存储桶对象列举回调
│       │   ├── ListObjectsResult.java        # ListObjectsV2 分页结果
│       │   ├── S3ObjectInfo.java             # 存储桶对象摘要模型
│       │   ├── S3ErrorCode.java              # 统一错误码常量
│       │   ├── S3Exception.java              # 结构化异常
│       │   └── internal/                     # 内部协议与调度引擎
│       │       ├── crypto/AwsV4Signer.java   # AWS Signature Version 4 签名实现
│       │       ├── http/                     # Endpoint 解析、流式分片 Body、XML 解析、REST 客户端（含 HeadObject / Range 下载 / DeleteObject）
│       │       ├── store/                    # SQLite (v2) 与内存持久化实现
│       │       ├── engine/                   # 上传/下载任务执行器、并发调度与主线程回调派发
│       │       └── util/S3Log.java           # 安全日志工具
│       └── test/java/com/smarteye/s3transfer/ # 单元测试与 MockWebServer 端到端集成测试
└── docs/
    ├── 01-integration-guide.md               # 集成指南与多平台配置对照表
    ├── 02-api-reference.md                   # 完整接口文档与代码示例
    └── 03-s3-protocol-and-architecture.md    # S3 协议零基础讲解与 SDK 实现原理
```

---

## Demo 应用功能

`:app` 模块演示了 SDK 的全部主要能力（纯 Android 原生 Framework UI，零 AndroidX）：

- 一键切换 **MinIO / AWS S3 / 阿里云 OSS / 腾讯云 COS / 自定义 S3** 预设参数（Endpoint、Region、Path-Style）。
- 按平台独立持久化缓存配置（`SharedPreferences`，记住上次选中平台，切换与杀进程重启不丢失）。
- 支持输入 AK / SK 及可选 STS SessionToken。
- 支持 **选择本地文件**（`ACTION_OPEN_DOCUMENT`）或 **一键生成 12MB 测试文件**（自动切分为 `5MB + 5MB + 2MB` 共 3 个分片），支持 **桶文件列表**（`ListObjectsV2` 分页弹窗，点选即免手敲 `ObjectKey` 下载），也可手动填写 `ObjectKey` 点击 **下载文件**（保存到 App 私有目录 `s3_downloads/`）。
- 任务列表区分 **上传 / 下载** 方向标签，支持嵌套顺畅滑动（`ScrollableListView`），支持单任务 **暂停 / 恢复 / 取消 / 删除** 以及 **暂停全部**；删除已完成上传任务可弹窗选择 **“同时删除远端文件”** 或 **“仅删本地记录”**，删除已完成下载任务可弹窗选择是否删除本地文件。
- 进程重启后自动加载历史任务记录，演示跨重启断点续传。

---

## 构建与测试

**Windows (PowerShell)：**

```powershell
# 1. 运行单元测试与 MockWebServer 端到端集成测试
.\gradlew.bat :s3-transfer-sdk:testDebugUnitTest

# 2. 打包 Release AAR（输出到 s3-transfer-sdk\build\outputs\aar\s3-transfer-sdk-release.aar）
.\gradlew.bat :s3-transfer-sdk:assembleRelease

# 3. 编译 Demo Debug APK（输出到 app\build\outputs\apk\debug\app-debug.apk）
.\gradlew.bat :app:assembleDebug
```

**macOS / Linux：**

```bash
./gradlew :s3-transfer-sdk:testDebugUnitTest
./gradlew :s3-transfer-sdk:assembleRelease
./gradlew :app:assembleDebug
```

---

## 详细文档

1. [集成指南与多平台配置（docs/01-integration-guide.md）](docs/01-integration-guide.md)
   - AAR 打包与引入方式、权限与明文 HTTP 配置、ProGuard 规则、MinIO / AWS S3 / 阿里云 OSS / 腾讯云 COS 参数对照表与常见错误排查。
2. [完整 API 文档（docs/02-api-reference.md）](docs/02-api-reference.md)
   - 全部公开类、方法签名、参数含义与默认值、状态机 Mermaid 图、错误码表、多平台切换 / 断点续传 / STS 动态刷新 Java 示例。
3. [S3 协议零基础讲解与 SDK 实现原理（docs/03-s3-protocol-and-architecture.md）](docs/03-s3-protocol-and-architecture.md)
   - 零基础看懂 Bucket / Key / Endpoint / Region / Path-Style / ETag、SigV4 签名 6 步推导、Multipart Upload HTTP/XML 时序图、HeadObject + 并发 HTTP Range 下载与 `.s3tmp` 断点续传、零 OOM 流式读取、SQLite 断点表设计与 `ListParts` 对账实现。
