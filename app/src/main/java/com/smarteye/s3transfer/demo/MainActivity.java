package com.smarteye.s3transfer.demo;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.smarteye.s3transfer.S3Config;
import com.smarteye.s3transfer.S3Credentials;
import com.smarteye.s3transfer.S3CredentialsProvider;
import com.smarteye.s3transfer.S3Exception;
import com.smarteye.s3transfer.S3Platform;
import com.smarteye.s3transfer.S3TransferManager;
import com.smarteye.s3transfer.TransferListener;
import com.smarteye.s3transfer.TransferTask;
import com.smarteye.s3transfer.UploadRequest;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * SmartEye S3 多平台文件传输 SDK Demo 页面。
 *
 * <p>演示：多平台切换（MinIO / AWS S3 / 阿里云 OSS / 腾讯云 COS / 自定义 S3）、
 * 12MB 测试文件一键分片上传、暂停/恢复/取消、以及进程重启后的任务列表加载与续传。</p>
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
    private TaskListAdapter taskAdapter;
    private File selectedFile;
    private final StringBuilder logBuffer = new StringBuilder();
    private int logLineCount = 0;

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
            taskAdapter.upsertTask(task);
            appendLog("[" + task.getState().name() + "] " + task.getObjectKey()
                    + " parts=" + task.getCompletedParts() + "/" + task.getTotalParts());
        }

        @Override
        public void onProgressChanged(TransferTask task, long uploadedBytes, long totalBytes) {
            taskAdapter.upsertTask(task);
        }

        @Override
        public void onCompleted(TransferTask task) {
            taskAdapter.upsertTask(task);
            appendLog("[COMPLETED] " + task.getObjectKey() + " ETag=" + task.getETag());
            Toast.makeText(MainActivity.this, "上传完成: " + task.getObjectKey(), Toast.LENGTH_SHORT).show();
        }

        @Override
        public void onError(TransferTask task, S3Exception error) {
            taskAdapter.upsertTask(task);
            appendLog("[ERROR] " + task.getObjectKey() + " " + error.getErrorCode() + ": " + error.getMessage());
            Toast.makeText(MainActivity.this, "上传失败: " + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        transferManager = S3TransferManager.getInstance(this);
        initViews();
        bindPlatformSpinner();
        loadPersistedTasks();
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
                    S3Config overrideConfig = buildCurrentConfig();
                    String configId = task.getConfigId() != null ? task.getConfigId() : task.getPlatform().name().toLowerCase(Locale.US);
                    transferManager.registerConfig(configId, overrideConfig);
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
            public void onDelete(TransferTask task) {
                transferManager.deleteTask(task.getTaskId());
                loadPersistedTasks();
                appendLog("已删除任务记录: " + task.getObjectKey());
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
        spPlatform.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                applyPlatformPreset(platforms[position]);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private void applyPlatformPreset(S3Platform platform) {
        cbPathStyle.setChecked(platform.isDefaultPathStyleAccess());
        switch (platform) {
            case MINIO:
                etEndpoint.setText("http://10.0.2.2:9000");
                etRegion.setText("us-east-1");
                etBucket.setText("smarteye-demo");
                break;
            case AWS_S3:
                etEndpoint.setText("https://s3.ap-southeast-1.amazonaws.com");
                etRegion.setText("ap-southeast-1");
                etBucket.setText("your-aws-bucket");
                break;
            case ALIYUN_OSS:
                etEndpoint.setText("https://oss-cn-hangzhou.aliyuncs.com");
                etRegion.setText("cn-hangzhou");
                etBucket.setText("your-oss-bucket");
                break;
            case TENCENT_COS:
                etEndpoint.setText("https://cos.ap-guangzhou.myqcloud.com");
                etRegion.setText("ap-guangzhou");
                etBucket.setText("your-bucket-1250000000");
                break;
            case CUSTOM:
                etEndpoint.setText("https://your-s3-endpoint.example.com");
                etRegion.setText("us-east-1");
                etBucket.setText("your-bucket");
                break;
        }
    }

    private void loadPersistedTasks() {
        taskAdapter.setTasks(transferManager.getAllTasks());
    }

    private S3Config buildCurrentConfig() {
        S3Platform platform = platforms[spPlatform.getSelectedItemPosition()];
        String endpoint = etEndpoint.getText().toString().trim();
        String region = etRegion.getText().toString().trim();
        String bucket = etBucket.getText().toString().trim();
        String ak = etAccessKey.getText().toString().trim();
        String sk = etSecretKey.getText().toString().trim();
        String token = etSessionToken.getText().toString().trim();
        boolean pathStyle = cbPathStyle.isChecked();

        final S3Credentials credentials = new S3Credentials(ak, sk, token.isEmpty() ? null : token);
        S3CredentialsProvider provider = new S3CredentialsProvider() {
            @Override
            public S3Credentials getCredentials() {
                return credentials;
            }
        };

        return new S3Config.Builder(platform)
                .endpoint(endpoint)
                .region(region)
                .defaultBucket(bucket)
                .credentialsProvider(provider)
                .pathStyleAccess(pathStyle)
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
            S3Platform platform = platforms[spPlatform.getSelectedItemPosition()];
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

            transferManager.upload(request, sharedListener);
            appendLog("已提交上传: " + objectKey + " (" + platform.getDisplayName() + ")");
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, "配置错误: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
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
