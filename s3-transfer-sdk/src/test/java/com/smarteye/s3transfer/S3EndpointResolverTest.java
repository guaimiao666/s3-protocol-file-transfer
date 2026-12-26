package com.smarteye.s3transfer;

import com.smarteye.s3transfer.internal.http.S3EndpointResolver;

import org.junit.Assert;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import okhttp3.HttpUrl;

public class S3EndpointResolverTest {

    @Test
    public void testMinioPathStyleWithCustomPort() {
        S3Config config = S3Config.minio("http://192.168.1.10:9000/", "ak", "sk").build();
        Map<String, String> query = new LinkedHashMap<>();
        query.put("partNumber", "2");
        query.put("uploadId", "abc123");
        HttpUrl url = S3EndpointResolver.resolveUrl(config, "videos", "/2026/demo.mp4", query);
        Assert.assertEquals("http://192.168.1.10:9000/videos/2026/demo.mp4?partNumber=2&uploadId=abc123",
                url.toString());
    }

    @Test
    public void testAwsS3VirtualHostStyle() {
        S3Config config = S3Config.awsS3("ap-southeast-1", "ak", "sk").build();
        HttpUrl url = S3EndpointResolver.resolveUrl(config, "my-bucket", "a/b c.bin", null);
        Assert.assertEquals("https://my-bucket.s3.ap-southeast-1.amazonaws.com/a/b%20c.bin",
                url.toString());
    }

    @Test
    public void testAliyunOssVirtualHostStyle() {
        S3Config config = S3Config.aliyunOss("https://oss-cn-hangzhou.aliyuncs.com", "cn-hangzhou", "ak", "sk").build();
        HttpUrl url = S3EndpointResolver.resolveUrl(config, "smarteye-bucket", "logs/app.log", null);
        Assert.assertEquals("https://smarteye-bucket.oss-cn-hangzhou.aliyuncs.com/logs/app.log",
                url.toString());
    }

    @Test
    public void testTencentCosVirtualHostStyle() {
        S3Config config = S3Config.tencentCos("https://cos.ap-guangzhou.myqcloud.com", "ap-guangzhou", "ak", "sk").build();
        HttpUrl url = S3EndpointResolver.resolveUrl(config, "demo-1250000000", "video.mp4", null);
        Assert.assertEquals("https://demo-1250000000.cos.ap-guangzhou.myqcloud.com/video.mp4",
                url.toString());
    }

    @Test
    public void testListObjectsV2BucketRootUrls() {
        S3Config minio = S3Config.minio("http://192.168.1.10:9000", "ak", "sk").build();
        Map<String, String> query = new LinkedHashMap<>();
        query.put("list-type", "2");
        query.put("prefix", "demo/");
        HttpUrl pathUrl = S3EndpointResolver.resolveUrl(minio, "videos", "", query);
        Assert.assertEquals("http://192.168.1.10:9000/videos?list-type=2&prefix=demo%2F",
                pathUrl.toString());

        S3Config oss = S3Config.aliyunOss("https://oss-cn-hangzhou.aliyuncs.com", "cn-hangzhou", "ak", "sk").build();
        Map<String, String> q2 = new LinkedHashMap<>();
        q2.put("list-type", "2");
        HttpUrl vhostUrl = S3EndpointResolver.resolveUrl(oss, "videos", "", q2);
        Assert.assertEquals("https://videos.oss-cn-hangzhou.aliyuncs.com/?list-type=2",
                vhostUrl.toString());
    }
}
