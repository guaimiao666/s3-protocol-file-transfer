package com.smarteye.s3transfer;

import com.smarteye.s3transfer.internal.engine.CallbackDispatcher;
import com.smarteye.s3transfer.internal.store.InMemoryTransferStore;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * 基于 MockWebServer 的内存 S3 服务端端到端集成测试。
 * 验证完整 SigV4 签名、单文件上传、分片并发上传、暂停/恢复跳过已完成分片、
 * 取消 AbortMultipartUpload、重启恢复、本地文件变更检测、503 自动重试。
 */
public class S3TransferEngineTest {

    private MockWebServer server;
    private FakeS3Dispatcher fakeS3;
    private InMemoryTransferStore store;
    private S3TransferManager manager;
    private S3Config config;
    private File tempDir;

    private static final CallbackDispatcher SYNC_DISPATCHER = new CallbackDispatcher() {
        @Override
        public void dispatch(Runnable runnable) {
            runnable.run();
        }
    };

    @Before
    public void setUp() throws Exception {
        fakeS3 = new FakeS3Dispatcher();
        server = new MockWebServer();
        server.setDispatcher(fakeS3);
        server.start();

        tempDir = File.createTempFile("s3test_", "_dir");
        Assert.assertTrue(tempDir.delete());
        Assert.assertTrue(tempDir.mkdirs());

        String endpoint = server.url("/").toString();
        config = S3Config.minio(endpoint, "testAK", "testSK")
                .defaultBucket("test-bucket")
                .partSizeBytes(128 * 1024)
                .multipartThresholdBytes(128 * 1024)
                .enforceMinPartSize(false)
                .maxConcurrentParts(2)
                .maxRetries(2)
                .build();

        store = new InMemoryTransferStore();
        manager = new S3TransferManager(store, SYNC_DISPATCHER);
        manager.registerConfig("minio", config);
    }

    @After
    public void tearDown() throws Exception {
        if (manager != null) {
            manager.shutdown();
        }
        if (server != null) {
            server.shutdown();
        }
        if (tempDir != null && tempDir.exists()) {
            File[] files = tempDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    f.delete();
                }
            }
            tempDir.delete();
        }
    }

    @Test
    public void testSinglePartUploadSuccess() throws Exception {
        byte[] content = "hello-smarteye-s3-single-part".getBytes(StandardCharsets.UTF_8);
        File file = writeTempFile("small.txt", content);

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();
        AtomicReference<TransferTask> completedRef = new AtomicReference<>();

        manager.upload(UploadRequest.newBuilder()
                .configId("minio")
                .objectKey("docs/small.txt")
                .file(file)
                .contentType("text/plain")
                .putMetadata("author", "smarteye")
                .build(), new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                completedRef.set(task);
                done.countDown();
            }

            @Override
            public void onError(TransferTask task, S3Exception error) {
                errRef.set(error);
                done.countDown();
            }
        });

        Assert.assertTrue(done.await(10, TimeUnit.SECONDS));
        Assert.assertNull(errRef.get());
        Assert.assertNotNull(completedRef.get());
        Assert.assertEquals(TransferState.COMPLETED, completedRef.get().getState());
        Assert.assertArrayEquals(content, fakeS3.objects.get("/test-bucket/docs/small.txt"));
        Assert.assertTrue(fakeS3.allRequestsSigned);
    }

    @Test
    public void testMultipartUploadSuccess() throws Exception {
        byte[] content = createRandomBytes(400 * 1024); // 4 个分片: 128K + 128K + 128K + 16K
        File file = writeTempFile("big.bin", content);

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<TransferTask> completedRef = new AtomicReference<>();
        AtomicReference<S3Exception> errRef = new AtomicReference<>();

        manager.upload(UploadRequest.newBuilder()
                .configId("minio")
                .objectKey("videos/big.bin")
                .file(file)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                completedRef.set(task);
                done.countDown();
            }

            @Override
            public void onError(TransferTask task, S3Exception error) {
                errRef.set(error);
                done.countDown();
            }
        });

        Assert.assertTrue(done.await(15, TimeUnit.SECONDS));
        Assert.assertNull(errRef.get());
        Assert.assertEquals(TransferState.COMPLETED, completedRef.get().getState());
        Assert.assertEquals(4, completedRef.get().getTotalParts());
        Assert.assertEquals(4, completedRef.get().getCompletedParts());
        Assert.assertArrayEquals(content, fakeS3.objects.get("/test-bucket/videos/big.bin"));
        Assert.assertTrue(fakeS3.allRequestsSigned);
    }

    @Test
    public void testPauseAndResumeSkipsCompletedParts() throws Exception {
        S3Config serialConfig = S3Config.minio(server.url("/").toString(), "testAK", "testSK")
                .defaultBucket("test-bucket")
                .partSizeBytes(128 * 1024)
                .multipartThresholdBytes(128 * 1024)
                .enforceMinPartSize(false)
                .maxConcurrentParts(1) // 串行确保分片1先完成后触发暂停
                .maxRetries(1)
                .build();
        manager.registerConfig("serial", serialConfig);

        byte[] content = createRandomBytes(384 * 1024); // 3 个分片
        File file = writeTempFile("resume.bin", content);

        String taskId = "pause-resume-task-1";
        CountDownLatch pausedLatch = new CountDownLatch(1);
        CountDownLatch part1CompletedInStore = new CountDownLatch(1);

        fakeS3.beforePart2Response = new Runnable() {
            @Override
            public void run() {
                // 等分片 1 已写入本地 store 后，在分片 2 返回前触发暂停，确保测试确定性
                try {
                    part1CompletedInStore.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                manager.pause(taskId);
            }
        };

        TransferHandle handle = manager.upload(UploadRequest.newBuilder()
                .taskId(taskId)
                .configId("serial")
                .objectKey("resume.bin")
                .file(file)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onStateChanged(TransferTask task) {
                if (task.getState() == TransferState.PAUSED) {
                    pausedLatch.countDown();
                }
            }

            @Override
            public void onProgressChanged(TransferTask task, long uploadedBytes, long totalBytes) {
                if (task.getCompletedParts() >= 1) {
                    part1CompletedInStore.countDown();
                }
            }
        });

        Assert.assertTrue("任务未在预期时间内进入 PAUSED 状态", pausedLatch.await(10, TimeUnit.SECONDS));
        fakeS3.beforePart2Response = null;

        int part1CallsBeforeResume = fakeS3.uploadPartCalls.get(1).get();
        Assert.assertEquals(1, part1CallsBeforeResume);

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();
        handle.resume(new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                done.countDown();
            }

            @Override
            public void onError(TransferTask task, S3Exception error) {
                errRef.set(error);
                done.countDown();
            }
        });

        Assert.assertTrue(done.await(15, TimeUnit.SECONDS));
        Assert.assertNull(errRef.get());
        // 分片 1 绝不能被重复上传
        Assert.assertEquals(1, fakeS3.uploadPartCalls.get(1).get());
        Assert.assertArrayEquals(content, fakeS3.objects.get("/test-bucket/resume.bin"));
    }

    @Test
    public void testCancelAbortsMultipartUpload() throws Exception {
        S3Config serialConfig = S3Config.minio(server.url("/").toString(), "testAK", "testSK")
                .defaultBucket("test-bucket")
                .partSizeBytes(128 * 1024)
                .multipartThresholdBytes(128 * 1024)
                .enforceMinPartSize(false)
                .maxConcurrentParts(1)
                .build();
        manager.registerConfig("cancel-cfg", serialConfig);

        byte[] content = createRandomBytes(384 * 1024);
        File file = writeTempFile("cancel.bin", content);
        String taskId = "cancel-task-1";
        CountDownLatch canceledLatch = new CountDownLatch(1);

        fakeS3.beforePart2Response = new Runnable() {
            @Override
            public void run() {
                manager.cancel(taskId);
            }
        };

        TransferHandle handle = manager.upload(UploadRequest.newBuilder()
                .taskId(taskId)
                .configId("cancel-cfg")
                .objectKey("cancel.bin")
                .file(file)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onStateChanged(TransferTask task) {
                if (task.getState() == TransferState.CANCELED) {
                    canceledLatch.countDown();
                }
            }
        });

        Assert.assertTrue("任务未在预期时间内进入 CANCELED 状态", canceledLatch.await(10, TimeUnit.SECONDS));
        fakeS3.beforePart2Response = null;
        Assert.assertTrue(fakeS3.abortedUploadIds.size() >= 1);
        Assert.assertEquals(TransferState.CANCELED, handle.getTask().getState());
    }

    @Test
    public void testResumeAfterEngineRestart() throws Exception {
        byte[] content = createRandomBytes(260 * 1024);
        File file = writeTempFile("restart.bin", content);

        String taskId = "task-restart-1";
        TransferTask preSaved = new TransferTask(
                taskId, "minio", S3Platform.MINIO, config.getEndpoint(), config.getRegion(),
                "test-bucket", "restart.bin", file.getAbsolutePath(), "application/octet-stream",
                content.length, file.lastModified(), "upload-restart-1",
                128 * 1024, 3, 0, 0L, TransferState.UPLOADING, null, null, null,
                System.currentTimeMillis(), System.currentTimeMillis()
        );
        store.saveTask(preSaved);
        // 预先在服务端记录第 1 片已上传
        Map<Integer, byte[]> serverParts = new TreeMap<>();
        byte[] part1 = new byte[128 * 1024];
        System.arraycopy(content, 0, part1, 0, part1.length);
        serverParts.put(1, part1);
        fakeS3.multipartSessions.put("upload-restart-1", serverParts);

        // 模拟进程重启后重建 Manager
        store.simulateProcessRestart();
        S3TransferManager restarted = new S3TransferManager(store, SYNC_DISPATCHER);
        restarted.registerConfig("minio", config);

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();
        restarted.resume(taskId, new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                done.countDown();
            }

            @Override
            public void onError(TransferTask task, S3Exception error) {
                errRef.set(error);
                done.countDown();
            }
        });

        Assert.assertTrue(done.await(15, TimeUnit.SECONDS));
        restarted.shutdown();
        Assert.assertNull(errRef.get());
        // 通过 ListParts 对账发现第 1 片已在服务端，直接跳过！
        Assert.assertNull(fakeS3.uploadPartCalls.get(1));
        Assert.assertArrayEquals(content, fakeS3.objects.get("/test-bucket/restart.bin"));
    }

    @Test
    public void testResumeFailsWhenLocalFileModified() throws Exception {
        byte[] content = createRandomBytes(200 * 1024);
        File file = writeTempFile("modified.bin", content);

        String taskId = "task-mod-1";
        TransferTask preSaved = new TransferTask(
                taskId, "minio", S3Platform.MINIO, config.getEndpoint(), config.getRegion(),
                "test-bucket", "modified.bin", file.getAbsolutePath(), "application/octet-stream",
                content.length, file.lastModified(), "upload-mod-1",
                128 * 1024, 2, 0, 0L, TransferState.PAUSED, null, null, null,
                System.currentTimeMillis(), System.currentTimeMillis()
        );
        store.saveTask(preSaved);

        // 修改本地文件大小
        try (FileOutputStream fos = new FileOutputStream(file, true)) {
            fos.write(new byte[]{1, 2, 3, 4});
        }

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();
        manager.resume(taskId, new TransferListenerAdapter() {
            @Override
            public void onError(TransferTask task, S3Exception error) {
                errRef.set(error);
                done.countDown();
            }
        });

        Assert.assertTrue(done.await(5, TimeUnit.SECONDS));
        Assert.assertNotNull(errRef.get());
        Assert.assertEquals(S3ErrorCode.FILE_MODIFIED, errRef.get().getErrorCode());
    }

    @Test
    public void testTransientServerErrorAutoRetries() throws Exception {
        fakeS3.failOncePartNumber = 2;
        byte[] content = createRandomBytes(300 * 1024);
        File file = writeTempFile("retry.bin", content);

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();
        manager.upload(UploadRequest.newBuilder()
                .configId("minio")
                .objectKey("retry.bin")
                .file(file)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                done.countDown();
            }

            @Override
            public void onError(TransferTask task, S3Exception error) {
                errRef.set(error);
                done.countDown();
            }
        });

        Assert.assertTrue(done.await(15, TimeUnit.SECONDS));
        Assert.assertNull(errRef.get());
        Assert.assertEquals(2, fakeS3.uploadPartCalls.get(2).get());
        Assert.assertArrayEquals(content, fakeS3.objects.get("/test-bucket/retry.bin"));
    }

    @Test
    public void testDeleteCompletedTaskDeletesRemoteObject() throws Exception {
        byte[] content = "delete-me".getBytes(StandardCharsets.UTF_8);
        File file = writeTempFile("del.bin", content);

        CountDownLatch uploadDone = new CountDownLatch(1);
        AtomicReference<S3Exception> uploadErr = new AtomicReference<>();
        TransferHandle handle = manager.upload(UploadRequest.newBuilder()
                .configId("minio")
                .objectKey("del/file.bin")
                .file(file)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                uploadDone.countDown();
            }

            @Override
            public void onError(TransferTask task, S3Exception error) {
                uploadErr.set(error);
                uploadDone.countDown();
            }
        });

        Assert.assertTrue(uploadDone.await(10, TimeUnit.SECONDS));
        Assert.assertNull(uploadErr.get());
        Assert.assertTrue(fakeS3.objects.containsKey("/test-bucket/del/file.bin"));

        CountDownLatch deleteDone = new CountDownLatch(1);
        AtomicReference<S3Exception> deleteErr = new AtomicReference<>();
        manager.deleteTask(handle.getTaskId(), true, new DeleteCallback() {
            @Override
            public void onSuccess() {
                deleteDone.countDown();
            }

            @Override
            public void onError(S3Exception error) {
                deleteErr.set(error);
                deleteDone.countDown();
            }
        });

        Assert.assertTrue(deleteDone.await(10, TimeUnit.SECONDS));
        Assert.assertNull(deleteErr.get());
        Assert.assertFalse(fakeS3.objects.containsKey("/test-bucket/del/file.bin"));
        Assert.assertTrue(fakeS3.deletedObjectPaths.contains("/test-bucket/del/file.bin"));
        Assert.assertNull(manager.getTask(handle.getTaskId()));
        Assert.assertTrue(fakeS3.allRequestsSigned);
    }

    @Test
    public void testDeleteRemoteObjectDirectAndIdempotent() throws Exception {
        byte[] content = "delete-direct".getBytes(StandardCharsets.UTF_8);
        File file = writeTempFile("direct.bin", content);

        CountDownLatch uploadDone = new CountDownLatch(1);
        manager.upload(UploadRequest.newBuilder()
                .configId("minio")
                .objectKey("del/direct.bin")
                .file(file)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                uploadDone.countDown();
            }
        });
        Assert.assertTrue(uploadDone.await(10, TimeUnit.SECONDS));
        Assert.assertTrue(fakeS3.objects.containsKey("/test-bucket/del/direct.bin"));

        // 第一次删除：远端存在，返回 204
        CountDownLatch del1 = new CountDownLatch(1);
        AtomicReference<S3Exception> err1 = new AtomicReference<>();
        manager.deleteRemoteObject("minio", "test-bucket", "del/direct.bin", new DeleteCallback() {
            @Override
            public void onSuccess() {
                del1.countDown();
            }

            @Override
            public void onError(S3Exception error) {
                err1.set(error);
                del1.countDown();
            }
        });
        Assert.assertTrue(del1.await(10, TimeUnit.SECONDS));
        Assert.assertNull(err1.get());
        Assert.assertFalse(fakeS3.objects.containsKey("/test-bucket/del/direct.bin"));

        // 第二次删除：远端已不存在返回 404 NoSuchKey，应幂等视为成功
        CountDownLatch del2 = new CountDownLatch(1);
        AtomicReference<S3Exception> err2 = new AtomicReference<>();
        manager.deleteRemoteObject("minio", "test-bucket", "del/direct.bin", new DeleteCallback() {
            @Override
            public void onSuccess() {
                del2.countDown();
            }

            @Override
            public void onError(S3Exception error) {
                err2.set(error);
                del2.countDown();
            }
        });
        Assert.assertTrue(del2.await(10, TimeUnit.SECONDS));
        Assert.assertNull(err2.get());
        Assert.assertTrue(fakeS3.allRequestsSigned);
    }

    private File writeTempFile(String name, byte[] data) throws IOException {
        File f = new File(tempDir, name);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
        return f;
    }

    private static byte[] createRandomBytes(int size) {
        byte[] data = new byte[size];
        new Random(42).nextBytes(data);
        return data;
    }

    private static final class FakeS3Dispatcher extends Dispatcher {
        final ConcurrentHashMap<String, byte[]> objects = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, Map<Integer, byte[]>> multipartSessions = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Integer, AtomicInteger> uploadPartCalls = new ConcurrentHashMap<>();
        final List<String> abortedUploadIds = Collections.synchronizedList(new ArrayList<String>());
        final List<String> deletedObjectPaths = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger uploadIdSeq = new AtomicInteger(1);
        volatile boolean allRequestsSigned = true;
        volatile Runnable beforePart2Response;
        volatile int failOncePartNumber = -1;
        volatile boolean failedOnce = false;

        @Override
        public MockResponse dispatch(RecordedRequest request) {
            String auth = request.getHeader("Authorization");
            if (auth == null || !auth.startsWith("AWS4-HMAC-SHA256 ")) {
                allRequestsSigned = false;
                return new MockResponse().setResponseCode(403)
                        .setBody("<Error><Code>AccessDenied</Code><Message>Missing SigV4</Message></Error>");
            }

            String method = request.getMethod();
            String path = request.getRequestUrl().encodedPath();
            String uploadId = request.getRequestUrl().queryParameter("uploadId");
            String partNumberStr = request.getRequestUrl().queryParameter("partNumber");
            boolean isInitiate = request.getRequestUrl().queryParameterNames().contains("uploads");

            // POST ?uploads -> InitiateMultipartUpload
            if ("POST".equals(method) && isInitiate) {
                String newId = "upload-" + uploadIdSeq.getAndIncrement();
                multipartSessions.put(newId, new TreeMap<Integer, byte[]>());
                return new MockResponse().setResponseCode(200)
                        .setBody("<InitiateMultipartUploadResult><UploadId>" + newId + "</UploadId></InitiateMultipartUploadResult>");
            }

            // PUT ?partNumber=N&uploadId=ID -> UploadPart
            if ("PUT".equals(method) && uploadId != null && partNumberStr != null) {
                int partNum = Integer.parseInt(partNumberStr);
                uploadPartCalls.computeIfAbsent(partNum, k -> new AtomicInteger(0)).incrementAndGet();

                if (failOncePartNumber == partNum && !failedOnce) {
                    failedOnce = true;
                    return new MockResponse().setResponseCode(503)
                            .setBody("<Error><Code>ServiceUnavailable</Code><Message>Retry me</Message></Error>");
                }

                Map<Integer, byte[]> session = multipartSessions.get(uploadId);
                if (session == null) {
                    return new MockResponse().setResponseCode(404)
                            .setBody("<Error><Code>NoSuchUpload</Code><Message>Missing</Message></Error>");
                }
                byte[] bytes = request.getBody().readByteArray();
                synchronized (session) {
                    session.put(partNum, bytes);
                }
                String eTag = "etag-part-" + partNum;
                if (partNum == 2) {
                    Runnable hook = beforePart2Response;
                    if (hook != null) {
                        hook.run();
                        try {
                            Thread.sleep(150L);
                        } catch (InterruptedException ignored) {
                        }
                    }
                }
                return new MockResponse().setResponseCode(200).addHeader("ETag", "\"" + eTag + "\"");
            }

            // GET ?uploadId=ID -> ListParts
            if ("GET".equals(method) && uploadId != null) {
                Map<Integer, byte[]> session = multipartSessions.get(uploadId);
                if (session == null) {
                    return new MockResponse().setResponseCode(404)
                            .setBody("<Error><Code>NoSuchUpload</Code><Message>Missing</Message></Error>");
                }
                StringBuilder xml = new StringBuilder("<ListPartsResult><IsTruncated>false</IsTruncated>");
                synchronized (session) {
                    for (Map.Entry<Integer, byte[]> entry : session.entrySet()) {
                        xml.append("<Part><PartNumber>").append(entry.getKey()).append("</PartNumber>")
                                .append("<ETag>\"etag-part-").append(entry.getKey()).append("\"</ETag>")
                                .append("<Size>").append(entry.getValue().length).append("</Size></Part>");
                    }
                }
                xml.append("</ListPartsResult>");
                return new MockResponse().setResponseCode(200).setBody(xml.toString());
            }

            // POST ?uploadId=ID -> CompleteMultipartUpload
            if ("POST".equals(method) && uploadId != null) {
                Map<Integer, byte[]> session = multipartSessions.remove(uploadId);
                if (session == null) {
                    return new MockResponse().setResponseCode(404)
                            .setBody("<Error><Code>NoSuchUpload</Code><Message>Missing</Message></Error>");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                synchronized (session) {
                    for (byte[] chunk : session.values()) {
                        out.write(chunk, 0, chunk.length);
                    }
                }
                objects.put(path, out.toByteArray());
                return new MockResponse().setResponseCode(200)
                        .setBody("<CompleteMultipartUploadResult><ETag>\"final-etag-" + session.size() + "\"</ETag></CompleteMultipartUploadResult>");
            }

            // DELETE ?uploadId=ID -> AbortMultipartUpload
            if ("DELETE".equals(method) && uploadId != null) {
                multipartSessions.remove(uploadId);
                abortedUploadIds.add(uploadId);
                return new MockResponse().setResponseCode(204);
            }

            // DELETE /bucket/key -> DeleteObject
            if ("DELETE".equals(method)) {
                deletedObjectPaths.add(path);
                if (objects.remove(path) != null) {
                    return new MockResponse().setResponseCode(204);
                }
                return new MockResponse().setResponseCode(404)
                        .setBody("<Error><Code>NoSuchKey</Code><Message>Not found</Message></Error>");
            }

            // PUT /bucket/key -> PutObject
            if ("PUT".equals(method)) {
                byte[] bytes = request.getBody().readByteArray();
                objects.put(path, bytes);
                return new MockResponse().setResponseCode(200).addHeader("ETag", "\"single-etag\"");
            }

            return new MockResponse().setResponseCode(400);
        }
    }
}
