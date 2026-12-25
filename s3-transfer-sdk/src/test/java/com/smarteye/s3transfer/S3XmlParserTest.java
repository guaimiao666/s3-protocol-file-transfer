package com.smarteye.s3transfer;

import com.smarteye.s3transfer.internal.http.S3XmlParser;
import com.smarteye.s3transfer.internal.store.PartRecord;

import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class S3XmlParserTest {

    @Test
    public void testParseInitiateUploadId() throws Exception {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<InitiateMultipartUploadResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<Bucket>demo</Bucket><Key>a.bin</Key><UploadId>UPLOAD_XYZ_123</UploadId>"
                + "</InitiateMultipartUploadResult>";
        Assert.assertEquals("UPLOAD_XYZ_123", S3XmlParser.parseInitiateUploadId(xml));
    }

    @Test
    public void testParseCompleteResultSuccess() throws Exception {
        String xml = "<CompleteMultipartUploadResult>"
                + "<ETag>\"final-etag-abc-2\"</ETag>"
                + "</CompleteMultipartUploadResult>";
        Assert.assertEquals("final-etag-abc-2", S3XmlParser.parseCompleteResult(xml));
    }

    @Test
    public void testParseCompleteResultDetectsHttp200Error() {
        String xml = "<Error><Code>InternalError</Code><Message>We encountered an internal error.</Message>"
                + "<RequestId>REQ-999</RequestId></Error>";
        try {
            S3XmlParser.parseCompleteResult(xml);
            Assert.fail("应该抛出 S3Exception");
        } catch (S3Exception e) {
            Assert.assertEquals("InternalError", e.getS3Code());
            Assert.assertEquals("REQ-999", e.getRequestId());
            Assert.assertTrue(e.isRetryable());
        }
    }

    @Test
    public void testParseListParts() throws Exception {
        String xml = "<ListPartsResult>"
                + "<IsTruncated>true</IsTruncated>"
                + "<NextPartNumberMarker>2</NextPartNumberMarker>"
                + "<Part><PartNumber>1</PartNumber><ETag>\"etag1\"</ETag><Size>1024</Size></Part>"
                + "<Part><PartNumber>2</PartNumber><ETag>\"etag2\"</ETag><Size>512</Size></Part>"
                + "</ListPartsResult>";
        S3XmlParser.ListPartsResult result = S3XmlParser.parseListParts(xml);
        Assert.assertTrue(result.isTruncated);
        Assert.assertEquals(2, result.nextPartNumberMarker);
        Assert.assertEquals(2, result.parts.size());
        Assert.assertEquals(1, result.parts.get(0).partNumber);
        Assert.assertEquals("etag1", result.parts.get(0).eTag);
        Assert.assertEquals(1024L, result.parts.get(0).size);
    }

    @Test
    public void testBuildCompleteMultipartXmlSortsParts() {
        List<PartRecord> parts = Arrays.asList(
                new PartRecord("t1", 3, 200, 100, "e3", PartRecord.STATUS_COMPLETED),
                new PartRecord("t1", 1, 0, 100, "\"e1\"", PartRecord.STATUS_COMPLETED),
                new PartRecord("t1", 2, 100, 100, "e2", PartRecord.STATUS_COMPLETED)
        );
        String xml = S3XmlParser.buildCompleteMultipartXml(parts);
        Assert.assertEquals(
                "<CompleteMultipartUpload>"
                        + "<Part><PartNumber>1</PartNumber><ETag>\"e1\"</ETag></Part>"
                        + "<Part><PartNumber>2</PartNumber><ETag>\"e2\"</ETag></Part>"
                        + "<Part><PartNumber>3</PartNumber><ETag>\"e3\"</ETag></Part>"
                        + "</CompleteMultipartUpload>",
                xml
        );
    }

    @Test
    public void testParseNoSuchUploadAndSignatureError() {
        S3Exception noUpload = S3XmlParser.parseError(404,
                "<Error><Code>NoSuchUpload</Code><Message>Missing</Message></Error>", "R1");
        Assert.assertEquals(S3ErrorCode.NO_SUCH_UPLOAD, noUpload.getErrorCode());
        Assert.assertFalse(noUpload.isRetryable());

        S3Exception sigErr = S3XmlParser.parseError(403,
                "<Error><Code>SignatureDoesNotMatch</Code><Message>Bad sig</Message></Error>", "R2");
        Assert.assertEquals(S3ErrorCode.SIGNATURE_ERROR, sigErr.getErrorCode());
        Assert.assertFalse(sigErr.isRetryable());
    }
}
