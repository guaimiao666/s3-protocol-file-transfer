# Consumer ProGuard rules for s3-transfer-sdk
-keep class com.smarteye.s3transfer.** { *; }
-dontwarn com.smarteye.s3transfer.**

# OkHttp 3.12.x / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
