package com.smarteye.s3transfer;

import com.smarteye.s3transfer.internal.crypto.AwsV4Signer;

import org.junit.Assert;
import org.junit.Test;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import okhttp3.HttpUrl;
import okhttp3.Request;

public class AwsV4SignerTest {

    @Test
    public void testUriEncodeRfc3986() {
        Assert.assertEquals("hello%20world", AwsV4Signer.uriEncode("hello world", true));
        Assert.assertEquals("a/b%20c/d~e-f_g.h", AwsV4Signer.uriEncode("a/b c/d~e-f_g.h", false));
        Assert.assertEquals("a%2Fb%2Bc", AwsV4Signer.uriEncode("a/b+c", true));
        Assert.assertEquals("%E6%B5%8B%E8%AF%95.mp4", AwsV4Signer.uriEncode("测试.mp4", true));
    }

    @Test
    public void testHostHeaderOmitsDefaultPortAndKeepsCustomPort() {
        Assert.assertEquals("bucket.s3.us-east-1.amazonaws.com",
                AwsV4Signer.formatHostHeader(HttpUrl.parse("https://bucket.s3.us-east-1.amazonaws.com/key")));
        Assert.assertEquals("example.com",
                AwsV4Signer.formatHostHeader(HttpUrl.parse("http://example.com:80/key")));
        Assert.assertEquals("192.168.1.10:9000",
                AwsV4Signer.formatHostHeader(HttpUrl.parse("http://192.168.1.10:9000/bucket/key")));
    }

    @Test
    public void testDeterministicSigV4Signature() throws Exception {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        Date fixedDate = sdf.parse("20261225T080000Z");

        S3Credentials creds = new S3Credentials("AKIAEXAMPLE", "SECRETEXAMPLE", "STSTOKEN123");
        Request raw = new Request.Builder()
                .url("http://192.168.1.10:9000/my-bucket/dir/test%20file.txt?uploads=")
                .post(okhttp3.RequestBody.create(null, new byte[0]))
                .build();

        Request signed1 = AwsV4Signer.sign(raw, creds, "us-east-1", AwsV4Signer.EMPTY_SHA256, fixedDate);
        Request signed2 = AwsV4Signer.sign(raw, creds, "us-east-1", AwsV4Signer.EMPTY_SHA256, fixedDate);

        String auth1 = signed1.header("Authorization");
        String auth2 = signed2.header("Authorization");
        Assert.assertNotNull(auth1);
        Assert.assertEquals(auth1, auth2);
        Assert.assertTrue(auth1.startsWith("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261225/us-east-1/s3/aws4_request, "));
        Assert.assertTrue(auth1.contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date;x-amz-security-token"));
        Assert.assertEquals("192.168.1.10:9000", signed1.header("Host"));
        Assert.assertEquals("20261225T080000Z", signed1.header("x-amz-date"));
        Assert.assertEquals(AwsV4Signer.EMPTY_SHA256, signed1.header("x-amz-content-sha256"));
        Assert.assertEquals("STSTOKEN123", signed1.header("x-amz-security-token"));
    }
}
