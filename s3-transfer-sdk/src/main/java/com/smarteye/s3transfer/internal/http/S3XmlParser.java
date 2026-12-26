package com.smarteye.s3transfer.internal.http;

import com.smarteye.s3transfer.ListObjectsResult;
import com.smarteye.s3transfer.S3ErrorCode;
import com.smarteye.s3transfer.S3Exception;
import com.smarteye.s3transfer.S3ObjectInfo;
import com.smarteye.s3transfer.internal.store.PartRecord;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * S3 XML 协议解析与构造工具。
 *
 * <p>使用 JDK/Android 原生 {@link DocumentBuilderFactory} 并禁用外部实体解析（防 XXE），
 * 零第三方 XML 依赖。</p>
 */
public final class S3XmlParser {

    /** 服务端 ListParts 接口返回的分片摘要。 */
    public static final class RemotePart {
        public final int partNumber;
        public final String eTag;
        public final long size;

        public RemotePart(int partNumber, String eTag, long size) {
            this.partNumber = partNumber;
            this.eTag = eTag;
            this.size = size;
        }
    }

    /** 服务端 ListParts 接口分页结果。 */
    public static final class ListPartsResult {
        public final List<RemotePart> parts;
        public final boolean isTruncated;
        public final int nextPartNumberMarker;

        public ListPartsResult(List<RemotePart> parts, boolean isTruncated, int nextPartNumberMarker) {
            this.parts = parts;
            this.isTruncated = isTruncated;
            this.nextPartNumberMarker = nextPartNumberMarker;
        }
    }

    private S3XmlParser() {
    }

    /**
     * 解析 {@code InitiateMultipartUpload} 响应 XML，返回 {@code UploadId}。
     */
    public static String parseInitiateUploadId(String xml) throws S3Exception {
        Document doc = parseDocument(xml);
        Element root = doc.getDocumentElement();
        if ("Error".equalsIgnoreCase(localName(root))) {
            throw buildErrorException(200, root);
        }
        String uploadId = getChildText(root, "UploadId");
        if (uploadId == null || uploadId.isEmpty()) {
            throw new S3Exception(S3ErrorCode.XML_PARSE_ERROR, "InitiateMultipartUpload 响应缺少 UploadId");
        }
        return uploadId;
    }

    /**
     * 解析 {@code CompleteMultipartUpload} 响应 XML，返回合并后的对象 ETag。
     *
     * <p>注意 S3 协议的一个经典坑：合并阶段服务端可能先返回 HTTP 200，
     * 然后在 XML body 中返回 {@code <Error>} 节点，因此这里必须显式检查根节点名。</p>
     */
    public static String parseCompleteResult(String xml) throws S3Exception {
        Document doc = parseDocument(xml);
        Element root = doc.getDocumentElement();
        if ("Error".equalsIgnoreCase(localName(root))) {
            throw buildErrorException(200, root);
        }
        String eTag = getChildText(root, "ETag");
        return stripQuotes(eTag);
    }

    /**
     * 解析 {@code ListParts} 响应 XML。
     */
    public static ListPartsResult parseListParts(String xml) throws S3Exception {
        Document doc = parseDocument(xml);
        Element root = doc.getDocumentElement();
        if ("Error".equalsIgnoreCase(localName(root))) {
            throw buildErrorException(200, root);
        }

        boolean truncated = "true".equalsIgnoreCase(getChildText(root, "IsTruncated"));
        int nextMarker = 0;
        String markerText = getChildText(root, "NextPartNumberMarker");
        if (markerText != null && !markerText.isEmpty()) {
            try {
                nextMarker = Integer.parseInt(markerText);
            } catch (NumberFormatException ignored) {
                nextMarker = 0;
            }
        }

        List<RemotePart> parts = new ArrayList<>();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && "Part".equalsIgnoreCase(localName(node))) {
                Element partEl = (Element) node;
                String numStr = getChildText(partEl, "PartNumber");
                String eTag = stripQuotes(getChildText(partEl, "ETag"));
                String sizeStr = getChildText(partEl, "Size");
                if (numStr == null || numStr.isEmpty() || eTag == null || eTag.isEmpty()) {
                    continue;
                }
                int partNum;
                long size = 0L;
                try {
                    partNum = Integer.parseInt(numStr);
                    if (sizeStr != null && !sizeStr.isEmpty()) {
                        size = Long.parseLong(sizeStr);
                    }
                } catch (NumberFormatException ignored) {
                    continue;
                }
                parts.add(new RemotePart(partNum, eTag, size));
            }
        }
        return new ListPartsResult(parts, truncated, nextMarker);
    }

    /**
     * 解析 {@code ListObjectsV2} 响应 XML（{@code <ListBucketResult>}）。
     */
    public static ListObjectsResult parseListObjectsV2(String xml) throws S3Exception {
        Document doc = parseDocument(xml);
        Element root = doc.getDocumentElement();
        if ("Error".equalsIgnoreCase(localName(root))) {
            throw buildErrorException(200, root);
        }

        boolean truncated = "true".equalsIgnoreCase(getChildText(root, "IsTruncated"));
        String nextToken = getChildText(root, "NextContinuationToken");
        if (nextToken != null && nextToken.isEmpty()) {
            nextToken = null;
        }

        List<S3ObjectInfo> objects = new ArrayList<>();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && "Contents".equalsIgnoreCase(localName(node))) {
                Element el = (Element) node;
                String key = getChildText(el, "Key");
                if (key == null || key.isEmpty()) {
                    continue;
                }
                long size = 0L;
                String sizeStr = getChildText(el, "Size");
                if (sizeStr != null && !sizeStr.isEmpty()) {
                    try {
                        size = Long.parseLong(sizeStr);
                    } catch (NumberFormatException ignored) {
                        size = 0L;
                    }
                }
                String eTag = stripQuotes(getChildText(el, "ETag"));
                String lastModified = getChildText(el, "LastModified");
                String storageClass = getChildText(el, "StorageClass");
                objects.add(new S3ObjectInfo(key, size, eTag, lastModified, storageClass));
            }
        }
        return new ListObjectsResult(objects, truncated, nextToken);
    }

    /**
     * 将服务端非 2xx HTTP 响应与可选 XML body 转换为结构化 {@link S3Exception}。
     */
    public static S3Exception parseError(int httpStatus, String xml, String headerRequestId) {
        if (xml != null && xml.trim().startsWith("<")) {
            try {
                Document doc = parseDocument(xml);
                Element root = doc.getDocumentElement();
                if ("Error".equalsIgnoreCase(localName(root))) {
                    return buildErrorException(httpStatus, root, headerRequestId);
                }
            } catch (Exception ignored) {
                // Fall back to generic HTTP error below
            }
        }
        boolean retryable = isRetryableHttpStatus(httpStatus);
        String errorCode;
        if (httpStatus == 403) {
            errorCode = S3ErrorCode.SIGNATURE_ERROR;
        } else if (httpStatus == 404) {
            errorCode = S3ErrorCode.OBJECT_NOT_FOUND;
        } else {
            errorCode = S3ErrorCode.HTTP_ERROR;
        }
        String message = "HTTP " + httpStatus + (xml != null && !xml.trim().isEmpty() ? ": " + truncate(xml.trim(), 200) : "");
        return new S3Exception(errorCode, message, httpStatus, null, headerRequestId, retryable, null);
    }

    /**
     * 构造 {@code CompleteMultipartUpload} 请求 XML（按 partNumber 升序排列）。
     */
    public static String buildCompleteMultipartXml(List<PartRecord> parts) {
        List<PartRecord> sorted = new ArrayList<>(parts);
        Collections.sort(sorted, new Comparator<PartRecord>() {
            @Override
            public int compare(PartRecord a, PartRecord b) {
                return Integer.compare(a.getPartNumber(), b.getPartNumber());
            }
        });
        StringBuilder sb = new StringBuilder();
        sb.append("<CompleteMultipartUpload>");
        for (PartRecord part : sorted) {
            sb.append("<Part>");
            sb.append("<PartNumber>").append(part.getPartNumber()).append("</PartNumber>");
            sb.append("<ETag>\"").append(escapeXml(stripQuotes(part.getETag()))).append("\"</ETag>");
            sb.append("</Part>");
        }
        sb.append("</CompleteMultipartUpload>");
        return sb.toString();
    }

    /** 去除 ETag 首尾可能存在的双引号，便于统一存储与比较。 */
    public static String stripQuotes(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    public static boolean isRetryableHttpStatus(int status) {
        return status == 408 || status == 429 || (status >= 500 && status <= 599);
    }

    private static S3Exception buildErrorException(int httpStatus, Element root) {
        return buildErrorException(httpStatus, root, null);
    }

    private static S3Exception buildErrorException(int httpStatus, Element root, String headerRequestId) {
        String s3Code = getChildText(root, "Code");
        String message = getChildText(root, "Message");
        String requestId = getChildText(root, "RequestId");
        if (requestId == null || requestId.isEmpty()) {
            requestId = headerRequestId;
        }
        if (message == null || message.isEmpty()) {
            message = s3Code != null ? s3Code : ("HTTP " + httpStatus);
        }

        String errorCode = mapS3ErrorCode(httpStatus, s3Code);
        boolean retryable = isRetryableHttpStatus(httpStatus)
                || "InternalError".equalsIgnoreCase(s3Code)
                || "SlowDown".equalsIgnoreCase(s3Code)
                || "ServiceUnavailable".equalsIgnoreCase(s3Code)
                || "RequestTimeout".equalsIgnoreCase(s3Code);

        return new S3Exception(errorCode, message, httpStatus, s3Code, requestId, retryable, null);
    }

    private static String mapS3ErrorCode(int httpStatus, String s3Code) {
        if ("NoSuchUpload".equalsIgnoreCase(s3Code)) {
            return S3ErrorCode.NO_SUCH_UPLOAD;
        }
        if ("NoSuchKey".equalsIgnoreCase(s3Code) || httpStatus == 404) {
            return S3ErrorCode.OBJECT_NOT_FOUND;
        }
        if ("SignatureDoesNotMatch".equalsIgnoreCase(s3Code)
                || "InvalidAccessKeyId".equalsIgnoreCase(s3Code)
                || "AccessDenied".equalsIgnoreCase(s3Code)
                || "ExpiredToken".equalsIgnoreCase(s3Code)
                || "InvalidToken".equalsIgnoreCase(s3Code)
                || httpStatus == 403) {
            return S3ErrorCode.SIGNATURE_ERROR;
        }
        return S3ErrorCode.HTTP_ERROR;
    }

    private static Document parseDocument(String xml) throws S3Exception {
        if (xml == null || xml.trim().isEmpty()) {
            throw new S3Exception(S3ErrorCode.XML_PARSE_ERROR, "服务端返回了空的 XML 响应");
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            try {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Throwable ignored) {
                // 部分 Android 版本可能不支持该 feature，忽略即可
            }
            try {
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            } catch (Throwable ignored) {
            }
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (Exception e) {
            throw new S3Exception(S3ErrorCode.XML_PARSE_ERROR, "XML 解析失败: " + e.getMessage(), e);
        }
    }

    private static String getChildText(Element parent, String tagName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && tagName.equalsIgnoreCase(localName(node))) {
                String text = node.getTextContent();
                return text == null ? null : text.trim();
            }
        }
        return null;
    }

    private static String localName(Node node) {
        String local = node.getLocalName();
        return local != null ? local : node.getNodeName();
    }

    private static String escapeXml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static String truncate(String s, int maxLen) {
        if (s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen) + "...";
    }
}
