package com.smarteye.s3transfer;

import com.smarteye.s3transfer.internal.engine.CallbackDispatcher;
import com.smarteye.s3transfer.internal.store.InMemoryTransferStore;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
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
import okio.Buffer;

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

    @Test
    public void testSinglePartDownloadSuccess() throws Exception {
        byte[] content = "hello-smarteye-s3-download".getBytes(StandardCharsets.UTF_8);
        fakeS3.objects.put("/test-bucket/docs/single.txt", content);
        File dest = new File(tempDir, "single_down.txt");

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();
        AtomicReference<TransferTask> completedRef = new AtomicReference<>();

        manager.download(DownloadRequest.newBuilder()
                .configId("minio")
                .objectKey("docs/single.txt")
                .destinationFile(dest)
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
        Assert.assertEquals(TransferDirection.DOWNLOAD, completedRef.get().getDirection());
        Assert.assertEquals(TransferState.COMPLETED, completedRef.get().getState());
        Assert.assertArrayEquals(content, readAllBytes(dest));
        Assert.assertFalse(new File(dest.getAbsolutePath() + ".s3tmp").exists());
        Assert.assertTrue(fakeS3.allRequestsSigned);
    }

    @Test
    public void testMultipartRangeDownloadSuccess() throws Exception {
        byte[] content = createRandomBytes(400 * 1024); // 4 个 Range 分片: 128K + 128K + 128K + 16K
        fakeS3.objects.put("/test-bucket/big_down.bin", content);
        File dest = new File(tempDir, "big_down.bin");

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();
        AtomicReference<TransferTask> completedRef = new AtomicReference<>();

        manager.download(DownloadRequest.newBuilder()
                .configId("minio")
                .objectKey("big_down.bin")
                .destinationFile(dest)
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
        Assert.assertNotNull(completedRef.get());
        Assert.assertEquals(TransferState.COMPLETED, completedRef.get().getState());
        Assert.assertEquals(4, completedRef.get().getTotalParts());
        Assert.assertEquals(4, completedRef.get().getCompletedParts());
        Assert.assertArrayEquals(content, readAllBytes(dest));
        Assert.assertFalse(new File(dest.getAbsolutePath() + ".s3tmp").exists());
        Assert.assertTrue(fakeS3.downloadRangeCalls.size() >= 4);
        Assert.assertTrue(fakeS3.allRequestsSigned);
    }

    @Test
    public void testDownloadPauseAndResumeSkipsCompletedParts() throws Exception {
        byte[] content = createRandomBytes(400 * 1024);
        fakeS3.objects.put("/test-bucket/pause_down.bin", content);
        File dest = new File(tempDir, "pause_down.bin");

        S3Config serialConfig = S3Config.minio(server.url("/").toString(), "testAK", "testSK")
                .defaultBucket("test-bucket")
                .partSizeBytes(128 * 1024)
                .multipartThresholdBytes(128 * 1024)
                .enforceMinPartSize(false)
                .maxConcurrentParts(1)
                .maxRetries(1)
                .build();
        manager.registerConfig("minio-serial-dl", serialConfig);

        CountDownLatch pausedLatch = new CountDownLatch(1);
        AtomicReference<String> taskIdRef = new AtomicReference<>();

        fakeS3.beforeDownloadPart2Response = new Runnable() {
            @Override
            public void run() {
                String id = taskIdRef.get();
                if (id != null) {
                    manager.pause(id);
                }
            }
        };

        TransferHandle handle = manager.download(DownloadRequest.newBuilder()
                .configId("minio-serial-dl")
                .objectKey("pause_down.bin")
                .destinationFile(dest)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onStateChanged(TransferTask task) {
                if (task.getState() == TransferState.PAUSED) {
                    pausedLatch.countDown();
                }
            }
        });
        taskIdRef.set(handle.getTaskId());

        Assert.assertTrue(pausedLatch.await(10, TimeUnit.SECONDS));
        TransferTask pausedTask = manager.getTask(handle.getTaskId());
        Assert.assertEquals(TransferState.PAUSED, pausedTask.getState());
        Assert.assertTrue("至少应完成第 1 个分片", pausedTask.getCompletedParts() >= 1);
        Assert.assertTrue("暂停时应保留 .s3tmp 临时文件", new File(dest.getAbsolutePath() + ".s3tmp").exists());

        // 恢复下载
        fakeS3.beforeDownloadPart2Response = null;
        CountDownLatch completedLatch = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();

        manager.resume(handle.getTaskId(), new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                completedLatch.countDown();
            }

            @Override
            public void onError(TransferTask task, S3Exception error) {
                errRef.set(error);
                completedLatch.countDown();
            }
        });

        Assert.assertTrue(completedLatch.await(15, TimeUnit.SECONDS));
        Assert.assertNull(errRef.get());
        Assert.assertArrayEquals(content, readAllBytes(dest));
        // 第 1 个分片 (0..131071) 不应被重下
        Assert.assertEquals(1, fakeS3.downloadRangeCalls.get("bytes=0-131071").get());
    }

    @Test
    public void testDownloadCancelDeletesTempFile() throws Exception {
        byte[] content = createRandomBytes(400 * 1024);
        fakeS3.objects.put("/test-bucket/cancel_down.bin", content);
        File dest = new File(tempDir, "cancel_down.bin");

        S3Config serialConfig = S3Config.minio(server.url("/").toString(), "testAK", "testSK")
                .defaultBucket("test-bucket")
                .partSizeBytes(128 * 1024)
                .multipartThresholdBytes(128 * 1024)
                .enforceMinPartSize(false)
                .maxConcurrentParts(1)
                .maxRetries(0)
                .build();
        manager.registerConfig("minio-cancel-dl", serialConfig);

        CountDownLatch canceledLatch = new CountDownLatch(1);
        AtomicReference<String> taskIdRef = new AtomicReference<>();
        fakeS3.beforeDownloadPart2Response = new Runnable() {
            @Override
            public void run() {
                String id = taskIdRef.get();
                if (id != null) {
                    manager.cancel(id);
                }
            }
        };

        TransferHandle handle = manager.download(DownloadRequest.newBuilder()
                .configId("minio-cancel-dl")
                .objectKey("cancel_down.bin")
                .destinationFile(dest)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onStateChanged(TransferTask task) {
                if (task.getState() == TransferState.CANCELED) {
                    canceledLatch.countDown();
                }
            }
        });
        taskIdRef.set(handle.getTaskId());

        Assert.assertTrue(canceledLatch.await(10, TimeUnit.SECONDS));
        Assert.assertEquals(TransferState.CANCELED, manager.getTask(handle.getTaskId()).getState());
        Assert.assertFalse(new File(dest.getAbsolutePath() + ".s3tmp").exists());
        Assert.assertFalse(dest.exists());
    }

    @Test
    public void testDownloadResumeAfterEngineRestart() throws Exception {
        byte[] content = createRandomBytes(400 * 1024);
        fakeS3.objects.put("/test-bucket/restart_down.bin", content);
        File dest = new File(tempDir, "restart_down.bin");

        S3Config serialConfig = S3Config.minio(server.url("/").toString(), "testAK", "testSK")
                .defaultBucket("test-bucket")
                .partSizeBytes(128 * 1024)
                .multipartThresholdBytes(128 * 1024)
                .enforceMinPartSize(false)
                .maxConcurrentParts(1)
                .maxRetries(1)
                .build();
        manager.registerConfig("minio-restart-dl", serialConfig);

        CountDownLatch pausedLatch = new CountDownLatch(1);
        AtomicReference<String> taskIdRef = new AtomicReference<>();
        fakeS3.beforeDownloadPart2Response = new Runnable() {
            @Override
            public void run() {
                String id = taskIdRef.get();
                if (id != null) {
                    manager.pause(id);
                }
            }
        };

        TransferHandle handle = manager.download(DownloadRequest.newBuilder()
                .configId("minio-restart-dl")
                .objectKey("restart_down.bin")
                .destinationFile(dest)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onStateChanged(TransferTask task) {
                if (task.getState() == TransferState.PAUSED) {
                    pausedLatch.countDown();
                }
            }
        });
        taskIdRef.set(handle.getTaskId());
        Assert.assertTrue(pausedLatch.await(10, TimeUnit.SECONDS));

        // 模拟进程重启：关闭旧实例并新建实例（复用同一个 store）
        manager.shutdown();
        store.simulateProcessRestart();
        fakeS3.beforeDownloadPart2Response = null;

        manager = new S3TransferManager(store, SYNC_DISPATCHER);
        manager.registerConfig("minio-restart-dl", serialConfig);

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();
        manager.resume(handle.getTaskId(), new TransferListenerAdapter() {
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
        Assert.assertArrayEquals(content, readAllBytes(dest));
        Assert.assertEquals(1, fakeS3.downloadRangeCalls.get("bytes=0-131071").get());
    }

    @Test
    public void testDownloadNotFoundFailsWithObjectNotFound() throws Exception {
        File dest = new File(tempDir, "missing.bin");
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();

        manager.download(DownloadRequest.newBuilder()
                .configId("minio")
                .objectKey("no/such/file.bin")
                .destinationFile(dest)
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

        Assert.assertTrue(done.await(10, TimeUnit.SECONDS));
        Assert.assertNotNull(errRef.get());
        Assert.assertEquals(S3ErrorCode.OBJECT_NOT_FOUND, errRef.get().getErrorCode());
        Assert.assertFalse(dest.exists());
    }

    @Test
    public void testListObjectsV2PaginationAndDownload() throws Exception {
        byte[] contentA = "alpha-content".getBytes(StandardCharsets.UTF_8);
        byte[] contentB = "beta-content-123".getBytes(StandardCharsets.UTF_8);
        byte[] contentC = "other-content".getBytes(StandardCharsets.UTF_8);
        fakeS3.objects.put("/test-bucket/demo/a.txt", contentA);
        fakeS3.objects.put("/test-bucket/demo/b.txt", contentB);
        fakeS3.objects.put("/test-bucket/other/c.txt", contentC);

        // 第一页：prefix=demo/, maxKeys=1
        CountDownLatch page1Latch = new CountDownLatch(1);
        AtomicReference<ListObjectsResult> page1Ref = new AtomicReference<>();
        AtomicReference<S3Exception> err1 = new AtomicReference<>();
        manager.listObjects("minio", "test-bucket", "demo/", 1, null, new ListObjectsCallback() {
            @Override
            public void onSuccess(ListObjectsResult result) {
                page1Ref.set(result);
                page1Latch.countDown();
            }

            @Override
            public void onError(S3Exception error) {
                err1.set(error);
                page1Latch.countDown();
            }
        });
        Assert.assertTrue(page1Latch.await(10, TimeUnit.SECONDS));
        Assert.assertNull(err1.get());
        ListObjectsResult page1 = page1Ref.get();
        Assert.assertTrue(page1.isTruncated());
        Assert.assertNotNull(page1.getNextContinuationToken());
        Assert.assertEquals(1, page1.getObjects().size());
        Assert.assertEquals("demo/a.txt", page1.getObjects().get(0).getKey());

        // 第二页：携带 continuationToken
        CountDownLatch page2Latch = new CountDownLatch(1);
        AtomicReference<ListObjectsResult> page2Ref = new AtomicReference<>();
        AtomicReference<S3Exception> err2 = new AtomicReference<>();
        manager.listObjects("minio", "test-bucket", "demo/", 1,
                page1.getNextContinuationToken(), new ListObjectsCallback() {
                    @Override
                    public void onSuccess(ListObjectsResult result) {
                        page2Ref.set(result);
                        page2Latch.countDown();
                    }

                    @Override
                    public void onError(S3Exception error) {
                        err2.set(error);
                        page2Latch.countDown();
                    }
                });
        Assert.assertTrue(page2Latch.await(10, TimeUnit.SECONDS));
        Assert.assertNull(err2.get());
        ListObjectsResult page2 = page2Ref.get();
        Assert.assertFalse(page2.isTruncated());
        Assert.assertEquals(1, page2.getObjects().size());
        String keyB = page2.getObjects().get(0).getKey();
        Assert.assertEquals("demo/b.txt", keyB);

        // 按列举出的 Key 发起下载并校验字节一致
        File dest = new File(tempDir, "picked_b.txt");
        CountDownLatch dlLatch = new CountDownLatch(1);
        AtomicReference<S3Exception> dlErr = new AtomicReference<>();
        manager.download(DownloadRequest.newBuilder()
                .configId("minio")
                .objectKey(keyB)
                .destinationFile(dest)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                dlLatch.countDown();
            }

            @Override
            public void onError(TransferTask task, S3Exception error) {
                dlErr.set(error);
                dlLatch.countDown();
            }
        });
        Assert.assertTrue(dlLatch.await(10, TimeUnit.SECONDS));
        Assert.assertNull(dlErr.get());
        Assert.assertArrayEquals(contentB, readAllBytes(dest));
        Assert.assertTrue(fakeS3.allRequestsSigned);
    }

    @Test
    public void testDeleteActiveUploadDoesNotResurrectInStore() throws Exception {
        byte[] data = createRandomBytes(320 * 1024);
        File file = writeTempFile("delete_active.bin", data);
        AtomicReference<String> taskIdRef = new AtomicReference<>();
        CountDownLatch hookFired = new CountDownLatch(1);

        fakeS3.beforePart2Response = new Runnable() {
            @Override
            public void run() {
                String id = taskIdRef.get();
                if (id != null) {
                    manager.deleteTask(id);
                }
                hookFired.countDown();
            }
        };

        TransferHandle handle = manager.upload(UploadRequest.newBuilder()
                .configId("minio")
                .objectKey("test/delete_active.bin")
                .file(file)
                .build(), null);
        taskIdRef.set(handle.getTaskId());

        Assert.assertTrue(hookFired.await(10, TimeUnit.SECONDS));
        // 等待工作线程收尾并退出 activeRunners
        Thread.sleep(400L);

        Assert.assertNull(manager.getTask(handle.getTaskId()));
        Assert.assertNull(store.getTask(handle.getTaskId()));
        Assert.assertTrue(store.getParts(handle.getTaskId()).isEmpty());
    }

    @Test
    public void testMultipartDownloadWithoutETagSucceeds() throws Exception {
        fakeS3.omitHeadETag = true;
        byte[] data = createRandomBytes(320 * 1024);
        fakeS3.objects.put("/test-bucket/test/no_etag.bin", data);
        File dest = new File(tempDir, "no_etag_out.bin");

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<S3Exception> errRef = new AtomicReference<>();
        AtomicReference<TransferTask> completedRef = new AtomicReference<>();

        manager.download(DownloadRequest.newBuilder()
                .configId("minio")
                .objectKey("test/no_etag.bin")
                .destinationFile(dest)
                .build(), new TransferListenerAdapter() {
            @Override
            public void onCompleted(TransferTask task) {
                completedRef.set(task);
                latch.countDown();
            }

            @Override
            public void onError(TransferTask task, S3Exception error) {
                errRef.set(error);
                latch.countDown();
            }
        });

        Assert.assertTrue(latch.await(10, TimeUnit.SECONDS));
        Assert.assertNull(errRef.get());
        Assert.assertNotNull(completedRef.get());
        Assert.assertEquals(TransferState.COMPLETED, completedRef.get().getState());
        Assert.assertEquals(3, completedRef.get().getCompletedParts());
        Assert.assertArrayEquals(data, readAllBytes(dest));
    }

    private static byte[] readAllBytes(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) {
                out.write(buf, 0, r);
            }
            return out.toByteArray();
        }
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
        final ConcurrentHashMap<String, AtomicInteger> downloadRangeCalls = new ConcurrentHashMap<>();
        final List<String> abortedUploadIds = Collections.synchronizedList(new ArrayList<String>());
        final List<String> deletedObjectPaths = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger uploadIdSeq = new AtomicInteger(1);
        volatile boolean allRequestsSigned = true;
        volatile Runnable beforePart2Response;
        volatile Runnable beforeDownloadPart2Response;
        volatile int failOncePartNumber = -1;
        volatile boolean failedOnce = false;
        volatile boolean omitHeadETag = false;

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

            // HEAD /bucket/key -> HeadObject
            if ("HEAD".equals(method)) {
                byte[] bytes = objects.get(path);
                if (bytes == null) {
                    return new MockResponse().setResponseCode(404);
                }
                MockResponse headResp = new MockResponse().setResponseCode(200)
                        .addHeader("Content-Length", String.valueOf(bytes.length))
                        .addHeader("Content-Type", "application/octet-stream")
                        .addHeader("Accept-Ranges", "bytes");
                if (!omitHeadETag) {
                    headResp.addHeader("ETag", "\"etag-" + bytes.length + "\"");
                }
                return headResp;
            }

            // GET /bucket?list-type=2 -> ListObjectsV2
            if ("GET".equals(method) && "2".equals(request.getRequestUrl().queryParameter("list-type"))) {
                String bucketPrefix = path.endsWith("/") ? path : (path + "/");
                String prefix = request.getRequestUrl().queryParameter("prefix");
                String maxKeysStr = request.getRequestUrl().queryParameter("max-keys");
                String token = request.getRequestUrl().queryParameter("continuation-token");
                int maxKeys = 1000;
                if (maxKeysStr != null && !maxKeysStr.isEmpty()) {
                    maxKeys = Integer.parseInt(maxKeysStr);
                }
                int startIdx = 0;
                if (token != null && !token.isEmpty()) {
                    startIdx = Integer.parseInt(token);
                }

                List<String> matched = new ArrayList<>();
                for (String fullPath : objects.keySet()) {
                    if (fullPath.startsWith(bucketPrefix)) {
                        String key = fullPath.substring(bucketPrefix.length());
                        if (prefix == null || prefix.isEmpty() || key.startsWith(prefix)) {
                            matched.add(key);
                        }
                    }
                }
                Collections.sort(matched);

                int endIdx = Math.min(matched.size(), startIdx + maxKeys);
                boolean truncated = endIdx < matched.size();
                StringBuilder xml = new StringBuilder("<ListBucketResult>");
                xml.append("<IsTruncated>").append(truncated).append("</IsTruncated>");
                if (truncated) {
                    xml.append("<NextContinuationToken>").append(endIdx).append("</NextContinuationToken>");
                }
                for (int i = startIdx; i < endIdx; i++) {
                    String key = matched.get(i);
                    byte[] data = objects.get(bucketPrefix + key);
                    xml.append("<Contents>")
                            .append("<Key>").append(key).append("</Key>")
                            .append("<Size>").append(data == null ? 0 : data.length).append("</Size>")
                            .append("<ETag>\"etag-").append(data == null ? 0 : data.length).append("\"</ETag>")
                            .append("<LastModified>2026-12-26T08:00:00.000Z</LastModified>")
                            .append("</Contents>");
                }
                xml.append("</ListBucketResult>");
                return new MockResponse().setResponseCode(200).setBody(xml.toString());
            }

            // GET /bucket/key (no uploadId) -> GetObject / Range
            if ("GET".equals(method) && uploadId == null) {
                byte[] bytes = objects.get(path);
                if (bytes == null) {
                    return new MockResponse().setResponseCode(404)
                            .setBody("<Error><Code>NoSuchKey</Code><Message>Not found</Message></Error>");
                }
                String range = request.getHeader("Range");
                if (range != null && range.startsWith("bytes=")) {
                    downloadRangeCalls.computeIfAbsent(range, k -> new AtomicInteger(0)).incrementAndGet();
                    String[] parts = range.substring("bytes=".length()).split("-");
                    int start = Integer.parseInt(parts[0]);
                    int end = Integer.parseInt(parts[1]);
                    if (start > 0) {
                        Runnable hook = beforeDownloadPart2Response;
                        if (hook != null) {
                            hook.run();
                            try {
                                Thread.sleep(150L);
                            } catch (InterruptedException ignored) {
                            }
                        }
                    }
                    byte[] slice = Arrays.copyOfRange(bytes, start, end + 1);
                    Buffer body = new Buffer().write(slice);
                    MockResponse rangeResp = new MockResponse().setResponseCode(206)
                            .addHeader("Content-Range", "bytes " + start + "-" + end + "/" + bytes.length)
                            .addHeader("Content-Length", String.valueOf(slice.length))
                            .setBody(body);
                    if (!omitHeadETag) {
                        rangeResp.addHeader("ETag", "\"etag-" + bytes.length + "\"");
                    }
                    return rangeResp;
                }
                Buffer body = new Buffer().write(bytes);
                return new MockResponse().setResponseCode(200)
                        .addHeader("Content-Length", String.valueOf(bytes.length))
                        .addHeader("ETag", "\"etag-" + bytes.length + "\"")
                        .setBody(body);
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
