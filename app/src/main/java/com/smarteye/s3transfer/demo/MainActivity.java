package com.smarteye.s3transfer.demo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.smarteye.s3transfer.DeleteCallback;
import com.smarteye.s3transfer.DownloadRequest;
import com.smarteye.s3transfer.ListObjectsCallback;
import com.smarteye.s3transfer.ListObjectsResult;
import com.smarteye.s3transfer.S3Config;
import com.smarteye.s3transfer.S3Credentials;
import com.smarteye.s3transfer.S3CredentialsProvider;
import com.smarteye.s3transfer.S3Exception;
import com.smarteye.s3transfer.S3ObjectInfo;
import com.smarteye.s3transfer.S3Platform;
import com.smarteye.s3transfer.S3TransferManager;
import com.smarteye.s3transfer.TransferDirection;
import com.smarteye.s3transfer.TransferListener;
import com.smarteye.s3transfer.TransferState;
import com.smarteye.s3transfer.TransferTask;
import com.smarteye.s3transfer.UploadRequest;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * SmartEye S3 多平台文件传输 SDK Demo 页面。
 *
 * <p>演示：多平台切换与配置持久化（MinIO / AWS S3 / 阿里云 OSS / 腾讯云 COS / 自定义 S3）、
 * 12MB 测试文件一键分片上传、桶文件列表浏览（ListObjectsV2）、文件下载与 Range 分片续传、
 * 暂停/恢复/取消、远端对象删除以及进程重启后的任务列表加载与续传。</p>
 */
public class MainActivity extends Activity {

    private static final int REQUEST_PICK_FILE = 1001;
    private static final int MAX_LOG_LINES = 40;

    private Spinner spPlatform;
    private EditText etEndpoint;
    private EditText etRegion;
    private EditText etBucket;
    private EditText etAccessKey;
    private EditText etSecretKey;
    private EditText etSessionToken;
    private EditText etObjectKey;
    private CheckBox cbPathStyle;
    private TextView tvSelectedFile;
    private TextView tvLogs;

    private S3TransferManager transferManager;
    private PlatformConfigStore configStore;
    private TaskListAdapter taskAdapter;
    private File selectedFile;
    private S3Platform currentPlatform = S3Platform.MINIO;
    private boolean isApplyingConfig = false;
    private final StringBuilder logBuffer = new StringBuilder();
    private int logLineCount = 0;
    private final Set<String> boundTaskIds = new HashSet<>();

    private final S3Platform[] platforms = new S3Platform[]{
            S3Platform.MINIO,
            S3Platform.AWS_S3,
            S3Platform.ALIYUN_OSS,
            S3Platform.TENCENT_COS,
            S3Platform.CUSTOM
    };

    private final TransferListener sharedListener = new TransferListener() {
        @Override
        public void onStateChanged(TransferTask task) {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            taskAdapter.upsertTask(task);
            appendLog("[" + task.getState().name() + "] " + task.getObjectKey()
                    + " parts=" + task.getCompletedParts() + "/" + task.getTotalParts());
        }

        @Override
        public void onProgressChanged(TransferTask task, long uploadedBytes, long totalBytes) {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            taskAdapter.upsertTask(task);
        }

        @Override
        public void onCompleted(TransferTask task) {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            taskAdapter.upsertTask(task);
            if (task.getDirection() == TransferDirection.DOWNLOAD) {
                appendLog("[DOWNLOAD COMPLETED] " + task.getObjectKey() + " -> " + task.getLocalFilePath());
                Toast.makeText(MainActivity.this,
                        "下载完成: " + new File(task.getLocalFilePath()).getName(),
                        Toast.LENGTH_SHORT).show();
            } else {
                appendLog("[COMPLETED] " + task.getObjectKey() + " ETag=" + task.getETag());
                Toast.makeText(MainActivity.this, "上传完成: " + task.getObjectKey(), Toast.LENGTH_SHORT).show();
            }
        }

        @Override
        public void onError(TransferTask task, S3Exception error) {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            taskAdapter.upsertTask(task);
            String action = task.getDirection() == TransferDirection.DOWNLOAD ? "下载" : "上传";
            appendLog("[ERROR] " + action + " " + task.getObjectKey() + " " + error.getErrorCode() + ": " + error.getMessage());
            Toast.makeText(MainActivity.this, action + "失败: " + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        transferManager = S3TransferManager.getInstance(this);
        configStore = new PlatformConfigStore(this);
        initViews();
        bindPlatformSpinner();
        attachConfigAutoSaveListeners();
        loadPersistedTasks();
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveCurrentFormConfig();
    }

    @Override
    protected void onDestroy() {
        for (String taskId : boundTaskIds) {
            transferManager.removeListener(taskId);
        }
        boundTaskIds.clear();
        super.onDestroy();
    }

    private void initViews() {
        spPlatform = findViewById(R.id.sp_platform);
        etEndpoint = findViewById(R.id.et_endpoint);
        etRegion = findViewById(R.id.et_region);
        etBucket = findViewById(R.id.et_bucket);
        etAccessKey = findViewById(R.id.et_access_key);
        etSecretKey = findViewById(R.id.et_secret_key);
        etSessionToken = findViewById(R.id.et_session_token);
        etObjectKey = findViewById(R.id.et_object_key);
        cbPathStyle = findViewById(R.id.cb_path_style);
        tvSelectedFile = findViewById(R.id.tv_selected_file);
        tvLogs = findViewById(R.id.tv_logs);

        Button btnPickFile = findViewById(R.id.btn_pick_file);
        Button btnCreateSample = findViewById(R.id.btn_create_sample);
        Button btnUpload = findViewById(R.id.btn_upload);
        Button btnBrowseBucket = findViewById(R.id.btn_browse_bucket);
        Button btnDownload = findViewById(R.id.btn_download);
        Button btnPauseAll = findViewById(R.id.btn_pause_all);
        ListView lvTasks = findViewById(R.id.lv_tasks);

        taskAdapter = new TaskListAdapter(this, new TaskListAdapter.OnTaskActionListener() {
            @Override
            public void onPause(TransferTask task) {
                transferManager.pause(task.getTaskId());
                appendLog("请求暂停: " + task.getObjectKey());
            }

            @Override
            public void onResume(TransferTask task) {
                try {
                    S3Config overrideConfig = resolveConfigForTask(task);
                    String configId = task.getConfigId() != null ? task.getConfigId() : task.getPlatform().name().toLowerCase(Locale.US);
                    transferManager.registerConfig(configId, overrideConfig);
                    boundTaskIds.add(task.getTaskId());
                    transferManager.resume(task.getTaskId(), overrideConfig, sharedListener);
                    appendLog("请求恢复: " + task.getObjectKey());
                } catch (IllegalArgumentException e) {
                    Toast.makeText(MainActivity.this, "请先填好当前平台配置再恢复: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }

            @Override
            public void onCancel(TransferTask task) {
                transferManager.cancel(task.getTaskId());
                appendLog("请求取消: " + task.getObjectKey());
            }

            @Override
            public void onDelete(final TransferTask task) {
                if (task.getDirection() == TransferDirection.DOWNLOAD
                        && task.getState() == TransferState.COMPLETED) {
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("删除下载记录")
                            .setMessage("本地文件: " + task.getLocalFilePath()
                                    + "\n\n是否同时删除已下载到本地的文件？（不会删除远端桶文件）")
                            .setPositiveButton("删除本地文件及记录", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    File local = new File(task.getLocalFilePath());
                                    if (local.exists()) {
                                        local.delete();
                                    }
                                    transferManager.deleteTask(task.getTaskId());
                                    loadPersistedTasks();
                                    appendLog("已删除本地下载文件与记录: " + local.getName());
                                }
                            })
                            .setNeutralButton("仅删任务记录", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    transferManager.deleteTask(task.getTaskId());
                                    loadPersistedTasks();
                                    appendLog("已仅删除下载任务记录: " + task.getObjectKey());
                                }
                            })
                            .setNegativeButton("取消", null)
                            .show();
                } else if (task.getState() == TransferState.COMPLETED) {
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("删除任务")
                            .setMessage("目标对象: " + task.getBucket() + "/" + task.getObjectKey()
                                    + "\n\n是否同时删除远端存储桶中的文件？")
                            .setPositiveButton("同时删除远端文件", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    S3Config overrideConfig;
                                    try {
                                        overrideConfig = resolveConfigForTask(task);
                                    } catch (IllegalArgumentException e) {
                                        Toast.makeText(MainActivity.this,
                                                "请先填好当前平台配置再删除远端文件: " + e.getMessage(),
                                                Toast.LENGTH_LONG).show();
                                        return;
                                    }
                                    appendLog("正在删除远端文件: " + task.getBucket() + "/" + task.getObjectKey());
                                    transferManager.deleteTask(task.getTaskId(), overrideConfig, true, new DeleteCallback() {
                                        @Override
                                        public void onSuccess() {
                                            if (isFinishing() || isDestroyed()) {
                                                return;
                                            }
                                            loadPersistedTasks();
                                            appendLog("已删除远端文件与本地记录: " + task.getObjectKey());
                                            Toast.makeText(MainActivity.this, "已删除远端文件与本地记录", Toast.LENGTH_SHORT).show();
                                        }

                                        @Override
                                        public void onError(S3Exception error) {
                                            if (isFinishing() || isDestroyed()) {
                                                return;
                                            }
                                            loadPersistedTasks();
                                            appendLog("[DELETE ERROR] " + task.getObjectKey() + " "
                                                    + error.getErrorCode() + ": " + error.getMessage());
                                            Toast.makeText(MainActivity.this,
                                                    "远端删除失败: " + error.getMessage(),
                                                    Toast.LENGTH_LONG).show();
                                        }
                                    });
                                }
                            })
                            .setNeutralButton("仅删本地记录", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    transferManager.deleteTask(task.getTaskId());
                                    loadPersistedTasks();
                                    appendLog("已仅删除本地记录: " + task.getObjectKey());
                                }
                            })
                            .setNegativeButton("取消", null)
                            .show();
                } else {
                    S3Config overrideConfig = null;
                    try {
                        overrideConfig = resolveConfigForTask(task);
                    } catch (IllegalArgumentException ignored) {
                    }
                    final boolean isDownload = task.getDirection() == TransferDirection.DOWNLOAD;
                    transferManager.deleteTask(task.getTaskId(), overrideConfig, true, new DeleteCallback() {
                        @Override
                        public void onSuccess() {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            loadPersistedTasks();
                            appendLog(isDownload
                                    ? "已删除下载任务并清理临时文件: " + task.getObjectKey()
                                    : "已删除任务记录并清理远端未完成分片: " + task.getObjectKey());
                        }

                        @Override
                        public void onError(S3Exception error) {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            loadPersistedTasks();
                            appendLog("[DELETE ERROR] " + task.getObjectKey() + ": " + error.getMessage());
                        }
                    });
                }
            }
        });
        lvTasks.setAdapter(taskAdapter);

        btnPickFile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openDocumentPicker();
            }
        });
        btnCreateSample.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                createSampleFile12Mb();
            }
        });
        btnUpload.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startUpload();
            }
        });
        btnBrowseBucket.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openBucketBrowserDialog(null);
            }
        });
        btnDownload.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startDownload();
            }
        });
        btnPauseAll.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                transferManager.pauseAll();
                appendLog("已发送暂停全部指令");
            }
        });
    }

    private void bindPlatformSpinner() {
        String[] labels = new String[platforms.length];
        for (int i = 0; i < platforms.length; i++) {
            labels[i] = platforms[i].getDisplayName();
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spPlatform.setAdapter(adapter);

        S3Platform lastPlatform = configStore.getLastPlatform();
        int initialIndex = 0;
        for (int i = 0; i < platforms.length; i++) {
            if (platforms[i] == lastPlatform) {
                initialIndex = i;
                break;
            }
        }
        currentPlatform = platforms[initialIndex];
        spPlatform.setSelection(initialIndex, false);
        applyPlatformConfig(configStore.load(currentPlatform));
        if (configStore.hasSavedConfig(currentPlatform)) {
            appendLog("已恢复上次保存的配置: " + currentPlatform.getDisplayName());
        }

        spPlatform.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                S3Platform selected = platforms[position];
                if (selected == currentPlatform) {
                    return;
                }
                saveCurrentFormConfig();
                currentPlatform = selected;
                configStore.setLastPlatform(selected);
                applyPlatformConfig(configStore.load(selected));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private void attachConfigAutoSaveListeners() {
        TextWatcher configWatcher = new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                saveCurrentFormConfig();
            }
        };
        etEndpoint.addTextChangedListener(configWatcher);
        etRegion.addTextChangedListener(configWatcher);
        etBucket.addTextChangedListener(configWatcher);
        etAccessKey.addTextChangedListener(configWatcher);
        etSecretKey.addTextChangedListener(configWatcher);
        etSessionToken.addTextChangedListener(configWatcher);
        cbPathStyle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                saveCurrentFormConfig();
            }
        });
    }

    private void applyPlatformConfig(PlatformConfigStore.PlatformConfigRecord record) {
        isApplyingConfig = true;
        try {
            cbPathStyle.setChecked(record.pathStyle);
            etEndpoint.setText(record.endpoint);
            etRegion.setText(record.region);
            etBucket.setText(record.bucket);
            etAccessKey.setText(record.accessKey);
            etSecretKey.setText(record.secretKey);
            etSessionToken.setText(record.sessionToken);
        } finally {
            isApplyingConfig = false;
        }
    }

    private PlatformConfigStore.PlatformConfigRecord readFormRecord(S3Platform platform) {
        return new PlatformConfigStore.PlatformConfigRecord(
                platform,
                etEndpoint.getText().toString().trim(),
                etRegion.getText().toString().trim(),
                etBucket.getText().toString().trim(),
                etAccessKey.getText().toString().trim(),
                etSecretKey.getText().toString().trim(),
                etSessionToken.getText().toString().trim(),
                cbPathStyle.isChecked()
        );
    }

    private void saveCurrentFormConfig() {
        if (isApplyingConfig || configStore == null || currentPlatform == null) {
            return;
        }
        configStore.save(readFormRecord(currentPlatform));
    }

    private void loadPersistedTasks() {
        taskAdapter.setTasks(transferManager.getAllTasks());
    }

    private S3Config resolveConfigForTask(TransferTask task) {
        if (task.getPlatform() != null
                && task.getPlatform() != currentPlatform
                && configStore.hasSavedConfig(task.getPlatform())) {
            return buildS3Config(configStore.load(task.getPlatform()));
        }
        saveCurrentFormConfig();
        return buildCurrentConfig();
    }

    private S3Config buildCurrentConfig() {
        return buildS3Config(readFormRecord(currentPlatform));
    }

    private S3Config buildS3Config(PlatformConfigStore.PlatformConfigRecord record) {
        final S3Credentials credentials = new S3Credentials(
                record.accessKey,
                record.secretKey,
                record.sessionToken.isEmpty() ? null : record.sessionToken
        );
        S3CredentialsProvider provider = new S3CredentialsProvider() {
            @Override
            public S3Credentials getCredentials() {
                return credentials;
            }
        };

        return new S3Config.Builder(record.platform)
                .endpoint(record.endpoint)
                .region(record.region)
                .defaultBucket(record.bucket)
                .credentialsProvider(provider)
                .pathStyleAccess(record.pathStyle)
                .partSizeBytes(S3Config.DEFAULT_PART_SIZE_BYTES)
                .multipartThresholdBytes(S3Config.DEFAULT_MULTIPART_THRESHOLD_BYTES)
                .maxConcurrentParts(3)
                .maxRetries(3)
                .build();
    }

    private void startUpload() {
        if (selectedFile == null || !selectedFile.exists()) {
            Toast.makeText(this, "请先选择本地文件或点击“生成12MB测试”", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            saveCurrentFormConfig();
            S3Platform platform = currentPlatform;
            String configId = platform.name().toLowerCase(Locale.US);
            S3Config config = buildCurrentConfig();
            transferManager.registerConfig(configId, config);

            String objectKey = etObjectKey.getText().toString().trim();
            if (objectKey.isEmpty()) {
                objectKey = "demo/" + selectedFile.getName();
                etObjectKey.setText(objectKey);
            }

            UploadRequest request = UploadRequest.newBuilder()
                    .configId(configId)
                    .bucket(config.getDefaultBucket())
                    .objectKey(objectKey)
                    .file(selectedFile)
                    .putMetadata("source", "smarteye-demo")
                    .build();

            boundTaskIds.add(transferManager.upload(request, sharedListener).getTaskId());
            appendLog("已提交上传: " + objectKey + " (" + platform.getDisplayName() + ")");
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, "配置错误: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void startDownload() {
        startDownloadForKey(etObjectKey.getText().toString().trim());
    }

    private void startDownloadForKey(String rawObjectKey) {
        String objectKey = rawObjectKey == null ? "" : rawObjectKey.trim();
        while (objectKey.startsWith("/")) {
            objectKey = objectKey.substring(1);
        }
        if (objectKey.isEmpty()) {
            Toast.makeText(this, "请输入要下载的 ObjectKey", Toast.LENGTH_SHORT).show();
            return;
        }
        if (objectKey.endsWith("/")) {
            Toast.makeText(this, "目录对象不可直接下载，请输入具体文件路径", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            saveCurrentFormConfig();
            S3Platform platform = currentPlatform;
            String configId = platform.name().toLowerCase(Locale.US);
            S3Config config = buildCurrentConfig();
            transferManager.registerConfig(configId, config);

            File baseDir = getExternalFilesDir(null);
            if (baseDir == null) {
                baseDir = getCacheDir();
            }
            File downloadDir = new File(baseDir, "s3_downloads");
            if (!downloadDir.exists()) {
                downloadDir.mkdirs();
            }
            String fileName = objectKey;
            int slash = fileName.lastIndexOf('/');
            if (slash >= 0 && slash < fileName.length() - 1) {
                fileName = fileName.substring(slash + 1);
            }
            if (fileName.trim().isEmpty()) {
                fileName = "download_" + System.currentTimeMillis() + ".bin";
            }
            File destFile = new File(downloadDir, fileName);

            DownloadRequest request = DownloadRequest.newBuilder()
                    .configId(configId)
                    .bucket(config.getDefaultBucket())
                    .objectKey(objectKey)
                    .destinationFile(destFile)
                    .overwrite(true)
                    .build();

            boundTaskIds.add(transferManager.download(request, sharedListener).getTaskId());
            appendLog("已提交下载: " + objectKey + " -> " + destFile.getAbsolutePath());
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, "配置错误: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void openBucketBrowserDialog(final String continuationToken) {
        final S3Config config;
        final String bucket;
        try {
            saveCurrentFormConfig();
            config = buildCurrentConfig();
            bucket = config.getDefaultBucket();
            if (bucket == null || bucket.trim().isEmpty()) {
                Toast.makeText(this, "请先填写 Bucket 名称", Toast.LENGTH_SHORT).show();
                return;
            }
            String configId = currentPlatform.name().toLowerCase(Locale.US);
            transferManager.registerConfig(configId, config);
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, "配置错误: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }

        appendLog("正在拉取桶文件列表: " + bucket + (continuationToken != null ? " (下一页)" : ""));
        transferManager.listObjects(config, bucket, null, 100, continuationToken, new ListObjectsCallback() {
            @Override
            public void onSuccess(final ListObjectsResult result) {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                final List<S3ObjectInfo> files = new ArrayList<>();
                for (S3ObjectInfo obj : result.getObjects()) {
                    if (obj.getKey().endsWith("/") && obj.getSize() == 0L) {
                        continue;
                    }
                    files.add(obj);
                }
                if (files.isEmpty()) {
                    appendLog("桶内暂无可下载文件: " + bucket);
                    Toast.makeText(MainActivity.this, "桶内暂无可下载文件", Toast.LENGTH_SHORT).show();
                    return;
                }

                String[] labels = new String[files.size()];
                for (int i = 0; i < files.size(); i++) {
                    S3ObjectInfo info = files.get(i);
                    String line = info.getKey() + "\n" + formatBytes(info.getSize());
                    String lastModified = info.getLastModified();
                    if (lastModified != null && !lastModified.isEmpty()) {
                        String shortTime = lastModified.length() >= 19
                                ? lastModified.substring(0, 19).replace('T', ' ')
                                : lastModified;
                        line += " · " + shortTime;
                    }
                    labels[i] = line;
                }

                AlertDialog.Builder builder = new AlertDialog.Builder(MainActivity.this)
                        .setTitle("桶文件列表 (" + bucket + ", " + files.size() + " 项)")
                        .setItems(labels, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                S3ObjectInfo chosen = files.get(which);
                                etObjectKey.setText(chosen.getKey());
                                startDownloadForKey(chosen.getKey());
                            }
                        })
                        .setNeutralButton("刷新", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                openBucketBrowserDialog(null);
                            }
                        })
                        .setNegativeButton("关闭", null);

                if (result.isTruncated() && result.getNextContinuationToken() != null) {
                    builder.setPositiveButton("下一页", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            openBucketBrowserDialog(result.getNextContinuationToken());
                        }
                    });
                }

                appendLog("已加载桶文件列表: " + files.size() + " 项"
                        + (result.isTruncated() ? "（还有更多）" : ""));
                builder.show();
            }

            @Override
            public void onError(S3Exception error) {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                appendLog("[LIST ERROR] " + bucket + " " + error.getErrorCode() + ": " + error.getMessage());
                Toast.makeText(MainActivity.this,
                        "拉取桶文件列表失败: " + error.getMessage(),
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.US, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return String.format(Locale.US, "%.2f MB", mb);
        }
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    private void openDocumentPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_PICK_FILE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_PICK_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            copyUriToCacheAsync(uri);
        }
    }

    private void copyUriToCacheAsync(final Uri uri) {
        final String displayName = queryDisplayName(uri);
        tvSelectedFile.setText("正在准备文件: " + displayName + " ...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                File outDir = new File(getCacheDir(), "picked_uploads");
                if (!outDir.exists()) {
                    outDir.mkdirs();
                }
                final File outFile = new File(outDir, displayName);
                try (InputStream in = getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(outFile)) {
                    if (in == null) {
                        throw new IllegalStateException("无法打开文件输入流");
                    }
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            selectedFile = outFile;
                            tvSelectedFile.setText(String.format(Locale.US, "已选文件: %s (%.2f MB)",
                                    outFile.getName(), outFile.length() / (1024.0 * 1024.0)));
                            etObjectKey.setText("demo/" + outFile.getName());
                            appendLog("已加载本地文件: " + outFile.getAbsolutePath());
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            tvSelectedFile.setText("文件复制失败: " + e.getMessage());
                            Toast.makeText(MainActivity.this, "文件读取失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    private void createSampleFile12Mb() {
        tvSelectedFile.setText("正在生成 12MB 测试文件...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                File dir = new File(getCacheDir(), "sample_uploads");
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                final File file = new File(dir, "sample_12mb_" + System.currentTimeMillis() + ".bin");
                byte[] chunk = new byte[64 * 1024];
                for (int i = 0; i < chunk.length; i++) {
                    chunk[i] = (byte) (i % 251);
                }
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    // 192 * 64KB = 12MB（上传时会拆分成 3 个分片：5MB + 5MB + 2MB）
                    for (int i = 0; i < 192; i++) {
                        fos.write(chunk);
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            selectedFile = file;
                            tvSelectedFile.setText(String.format(Locale.US, "测试文件就绪: %s (%.2f MB, 3分片)",
                                    file.getName(), file.length() / (1024.0 * 1024.0)));
                            etObjectKey.setText("demo/" + file.getName());
                            appendLog("已生成 12MB 测试文件（将切分为 5MB + 5MB + 2MB 共 3 个分片）");
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            tvSelectedFile.setText("生成失败: " + e.getMessage());
                        }
                    });
                }
            }
        }).start();
    }

    private String queryDisplayName(Uri uri) {
        String name = "upload_" + System.currentTimeMillis() + ".bin";
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String value = cursor.getString(idx);
                    if (value != null && !value.trim().isEmpty()) {
                        name = value.trim();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return name;
    }

    private void appendLog(String msg) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        if (logLineCount >= MAX_LOG_LINES) {
            int firstNewline = logBuffer.indexOf("\n");
            if (firstNewline >= 0) {
                logBuffer.delete(0, firstNewline + 1);
            }
            logLineCount--;
        }
        if (logBuffer.length() > 0) {
            logBuffer.append('\n');
        }
        logBuffer.append(time).append(" ").append(msg);
        logLineCount++;
        tvLogs.setText(logBuffer.toString());
    }
}
