# ProGuard rules for s3-transfer-sdk release build
-keep class com.smarteye.s3transfer.** { *; }
-dontwarn com.smarteye.s3transfer.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
