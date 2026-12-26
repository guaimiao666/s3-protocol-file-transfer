# 01. 集成指南与多平台配置

本文档说明如何打包、集成 `:s3-transfer-sdk`，以及如何正确配置 **MinIO / AWS S3 / 阿里云 OSS / 腾讯云 COS / 自定义 S3 网关**。

---

## 一、打包 AAR

在项目根目录执行：

```powershell
.\gradlew.bat :s3-transfer-sdk:assembleRelease
```

产物路径：

```text
s3-transfer-sdk/build/outputs/aar/s3-transfer-sdk-release.aar
```

> **提示**：由于项目使用 AGP `3.5.4` + Gradle `5.4.1`，执行 Gradle 构建与单元测试前需确保 `JAVA_HOME` 指向 **JDK 8 或 JDK 11**（JDK 17+ 不兼容）。

---

## 二、集成方式

### 方式 A：源码模块依赖（推荐用于同工程）

1. 在 `settings.gradle` 中加入：

```groovy
include ':app', ':s3-transfer-sdk'
```

2. 在 `:app/build.gradle` 中加入：

```groovy
dependencies {
    implementation project(':s3-transfer-sdk')
}
```

### 方式 B：独立 AAR 集成（推荐给第三方宿主 App）

1. 将 `s3-transfer-sdk-release.aar` 复制到宿主 App 的 `app/libs/` 目录。
2. 在宿主 App 的 `app/build.gradle` 中配置（注意：本地 AAR 不会自动传递 Maven 依赖，需要显式声明 `okhttp:3.12.13`）：

```groovy
android {
    compileOptions {
        sourceCompatibility JavaVersion.VERSION_1_8
        targetCompatibility JavaVersion.VERSION_1_8
    }

    repositories {
        flatDir {
            dirs 'libs'
        }
    }
}

dependencies {
    implementation(name: 's3-transfer-sdk-release', ext: 'aar')
    // 必须显式添加 OkHttp 3.12.x（纯 Java、非 AndroidX 兼容版本）
    implementation 'com.squareup.okhttp3:okhttp:3.12.13'
}
```

> **提示**：SDK 已兼容 **AGP 3.5.4 + Gradle 5.4.1 + `minSdkVersion 21` + 无 AndroidX**。请不要将 OkHttp 升级到 `4.x`（OkHttp 4.x 是 Kotlin 编写，会引入 Kotlin stdlib 与更高版本编译要求）。

---

## 三、权限与网络安全配置

SDK 的 `AndroidManifest.xml` 已自动声明：

```xml
<uses-permission android:name="android.permission.INTERNET" />
```

### 1. 读写本地文件权限

- 若上传的是 **App 私有目录文件**（`getFilesDir()`、`getCacheDir()`、`getExternalFilesDir()`），**无需**申请存储权限。
- 若上传的是共享外部存储文件（如 `/sdcard/...`），请自行申请 `READ_EXTERNAL_STORAGE` 动态权限（Android 6.0+），或者使用 `Intent.ACTION_OPEN_DOCUMENT` 选择文件后拷贝到缓存目录再上传（见 Demo `MainActivity.java`）。
- 若下载到 **App 私有目录**（`getExternalFilesDir(null)`、`getFilesDir()`、`getCacheDir()`），**无需**申请存储权限；若需写入共享外部存储目录，Android 6–9 需自行申请 `WRITE_EXTERNAL_STORAGE` 权限（Android 10+ 建议使用 App 私有目录或 MediaStore）。

### 2. 对接内网 HTTP MinIO（Android 9+ 明文限制）

Android 9（API 28）起默认禁止明文 HTTP 请求。如果你对接的是 `http://192.168.1.10:9000` 或模拟器 `http://10.0.2.2:9000`，请在宿主 App 的 `AndroidManifest.xml` 中配置：

```xml
<application
    ...
    android:usesCleartextTraffic="true">
```

如果生产环境需要更细粒度控制（仅允许指定内网域名走 HTTP，公网强制 HTTPS），推荐使用 `res/xml/network_security_config.xml`：

```xml
<?xml version="1.0" encoding="utf-8"?>
<network-security-config>
    <domain-config cleartextTrafficPermitted="true">
        <domain includeSubdomains="false">10.0.2.2</domain>
        <domain includeSubdomains="false">192.168.1.10</domain>
    </domain-config>
</network-security-config>
```

并在 `<application>` 中添加：

```xml
android:networkSecurityConfig="@xml/network_security_config"
```

---

## 四、混淆（ProGuard / R8）

`:s3-transfer-sdk` 已通过 `consumerProguardFiles 'consumer-rules.pro'` 自动将以下规则打包进 AAR：

```proguard
-keep class com.smarteye.s3transfer.** { *; }
-dontwarn com.smarteye.s3transfer.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
```

正常情况下宿主 App 开启 `minifyEnabled true` 无需额外手写规则。

---

## 五、多平台配置对照表（关键避坑）

不同云厂商虽然都兼容 S3 协议，但在 **Endpoint、Region、Bucket 命名和寻址风格** 上有差异。下表总结了最容易踩坑的参数：

| 平台 | 工厂方法 | `endpoint` 示例 | `region` 示例 | `bucket` 要求 | `pathStyleAccess` |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **MinIO** | `S3Config.minio(...)` | `http://192.168.1.10:9000` | `us-east-1`（或服务端配置值） | 普通名称，如 `videos` | **`true`（推荐/常用）** |
| **AWS S3** | `S3Config.awsS3(...)` | 自动生成 `https://s3.<region>.amazonaws.com` | `ap-southeast-1` / `us-east-1` | 全局唯一名称 | **`false`（默认）** |
| **阿里云 OSS** | `S3Config.aliyunOss(...)` | `https://oss-cn-hangzhou.aliyuncs.com` | `cn-hangzhou`（**不带 `oss-` 前缀**） | 普通名称 | **`false`（强制！）** |
| **腾讯云 COS** | `S3Config.tencentCos(...)` | `https://cos.ap-guangzhou.myqcloud.com` | `ap-guangzhou` | **必须带 `-APPID`**，如 `demo-1250000000` | **`false`（推荐）** |
| **自定义网关** | `S3Config.custom(...)` | `https://s3.example.com` | 按网关要求 | 按网关要求 | 默认 `true`，可手动改 |

### 特别注意

1. **阿里云 OSS 必须关闭 Path-Style (`pathStyleAccess = false`)**
   - 如果错误开启 `true`，阿里云会返回 `403 SecondLevelDomainForbidden`。
   - `endpoint` 不要包含 bucket 名（正确：`https://oss-cn-hangzhou.aliyuncs.com`；错误：`https://mybucket.oss-cn-hangzhou.aliyuncs.com`）。
   - `region` 传 `cn-hangzhou`（若使用 V4 签名，阿里云 S3 兼容接口要求匹配对应 Region）。
2. **腾讯云 COS Bucket 名称必须带 APPID**
   - 例如控制台中桶名为 `smarteye-1251234567`，配置 `bucket` 时要完整传 `smarteye-1251234567`。
3. **Android 模拟器连本机 MinIO**
   - 本机（PC）的 `localhost:9000` 在 Android 模拟器中需要填 **`http://10.0.2.2:9000`**。
4. **真机连内网 MinIO**
   - 确保手机和电脑在同一局域网，填电脑局域网 IP（如 `http://192.168.1.10:9000`），并放行 Windows 防火墙 9000 端口。
5. **本地使用 RustFS 替代 MinIO 测试**
   - RustFS（S3 API 默认 `9000` 端口 + Web 控制台默认 `9001` 端口）可直接使用 Demo 的 **MinIO** 预设（`pathStyleAccess = true`、`region = us-east-1`）。

---

## 六、常见错误排查

| 报错现象 / ErrorCode | 常见原因 | 解决办法 |
| :--- | :--- | :--- |
| `SignatureDoesNotMatch` (`SIGNATURE_ERROR`) | 1. SK 填错；2. `region` 与平台实际 Region 不符；3. 手机系统时间与服务器偏差超过 15 分钟 | 核对 AK/SK、Region，校准设备时间 |
| `InvalidAccessKeyId` (`SIGNATURE_ERROR`) | AK 不存在或已禁用 | 检查 AK 或 STS 是否过期 |
| `SecondLevelDomainForbidden` | 阿里云 OSS 错误开启了 `pathStyleAccess(true)` | 改为 `pathStyleAccess(false)` |
| `RequestTimeTooSkewed` | 客户端与服务端时钟偏差过大（通常 > 15 分钟） | 开启设备自动网络校时 |
| `Cleartext HTTP traffic not permitted` | Android 9+ 默认禁止 `http://` | 开启 `usesCleartextTraffic` 或配置 `network_security_config` |
| `NoSuchBucket` | Bucket 名拼写错误或腾讯云漏了 `-APPID` | 核对控制台桶名与所在 Region |
| `FILE_MODIFIED` | 暂停后本地文件被覆盖/修改 | 无法安全续传，需删除旧任务重新上传 |
| `CONFIG_NOT_FOUND` | 进程重启后调用 `resume(taskId, listener)` 但尚未重新 `registerConfig` | 先重新注册对应 `configId`，或调用 `resume(taskId, overrideConfig, listener)` |
| `NoSuchUpload` | 服务端已过期清理该 `UploadId` | SDK 内部会在恢复时自动重新初始化新会话，一般无需人工介入 |
| `OBJECT_NOT_FOUND` (`404 / NoSuchKey`) | 远端对象不存在或 `objectKey` / `bucket` 拼写错误 | 核对桶内真实对象路径（前导 `/` 会被自动去除） |
| `目标文件已存在且未允许覆盖` (`INVALID_ARGUMENT`) | `DownloadRequest` 设置了 `overwrite(false)` 且本地目标路径已存在文件 | 改为 `overwrite(true)`（默认）或更换 `destinationFile` |
