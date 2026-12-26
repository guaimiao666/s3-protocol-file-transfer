package com.smarteye.s3transfer.internal.store;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.smarteye.s3transfer.S3Platform;
import com.smarteye.s3transfer.TransferDirection;
import com.smarteye.s3transfer.TransferState;
import com.smarteye.s3transfer.TransferTask;

import java.util.ArrayList;
import java.util.List;

/**
 * 基于 Android 原生 SQLite 的断点续传持久化存储。
 *
 * <p>数据库文件：{@code smarteye_s3_transfer.db}。出于安全考虑，
 * 表结构中绝不存储 AccessKey、SecretKey 或 SessionToken。</p>
 */
public final class SqliteTransferStore extends SQLiteOpenHelper implements TransferStore {

    private static final String DB_NAME = "smarteye_s3_transfer.db";
    private static final int DB_VERSION = 2;

    private static final String TABLE_TASKS = "s3_transfer_tasks";
    private static final String TABLE_PARTS = "s3_transfer_parts";

    public SqliteTransferStore(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
        normalizeStaleActiveTasks();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_TASKS + " ("
                + "task_id TEXT PRIMARY KEY,"
                + "config_id TEXT,"
                + "direction TEXT NOT NULL DEFAULT 'UPLOAD',"
                + "platform TEXT NOT NULL,"
                + "endpoint TEXT NOT NULL,"
                + "region TEXT NOT NULL,"
                + "bucket TEXT NOT NULL,"
                + "object_key TEXT NOT NULL,"
                + "local_file_path TEXT NOT NULL,"
                + "content_type TEXT,"
                + "file_size INTEGER NOT NULL,"
                + "file_last_modified INTEGER NOT NULL,"
                + "upload_id TEXT,"
                + "part_size INTEGER NOT NULL,"
                + "total_parts INTEGER NOT NULL,"
                + "completed_parts INTEGER NOT NULL,"
                + "uploaded_bytes INTEGER NOT NULL,"
                + "state TEXT NOT NULL,"
                + "etag TEXT,"
                + "error_code TEXT,"
                + "error_message TEXT,"
                + "created_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL"
                + ")");

        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_PARTS + " ("
                + "task_id TEXT NOT NULL,"
                + "part_number INTEGER NOT NULL,"
                + "offset_bytes INTEGER NOT NULL,"
                + "length_bytes INTEGER NOT NULL,"
                + "etag TEXT,"
                + "status INTEGER NOT NULL,"
                + "PRIMARY KEY (task_id, part_number)"
                + ")");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE " + TABLE_TASKS
                    + " ADD COLUMN direction TEXT NOT NULL DEFAULT 'UPLOAD'");
        }
    }

    /**
     * 进程重启初始化时，将上次被杀进程遗留的 WAITING / UPLOADING / DOWNLOADING 任务重置为 PAUSED，
     * 方便业务侧直接调用 resume 恢复断点续传。
     */
    private synchronized void normalizeStaleActiveTasks() {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("state", TransferState.PAUSED.name());
        cv.put("updated_at", System.currentTimeMillis());
        db.update(TABLE_TASKS, cv, "state IN (?, ?, ?)",
                new String[]{TransferState.WAITING.name(), TransferState.UPLOADING.name(),
                        TransferState.DOWNLOADING.name()});
    }

    @Override
    public synchronized void saveTask(TransferTask task) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("task_id", task.getTaskId());
        cv.put("config_id", task.getConfigId());
        cv.put("direction", task.getDirection() == null
                ? TransferDirection.UPLOAD.name() : task.getDirection().name());
        cv.put("platform", task.getPlatform() == null ? S3Platform.CUSTOM.name() : task.getPlatform().name());
        cv.put("endpoint", task.getEndpoint());
        cv.put("region", task.getRegion());
        cv.put("bucket", task.getBucket());
        cv.put("object_key", task.getObjectKey());
        cv.put("local_file_path", task.getLocalFilePath());
        cv.put("content_type", task.getContentType());
        cv.put("file_size", task.getFileSize());
        cv.put("file_last_modified", task.getFileLastModified());
        cv.put("upload_id", task.getUploadId());
        cv.put("part_size", task.getPartSize());
        cv.put("total_parts", task.getTotalParts());
        cv.put("completed_parts", task.getCompletedParts());
        cv.put("uploaded_bytes", task.getUploadedBytes());
        cv.put("state", task.getState().name());
        cv.put("etag", task.getETag());
        cv.put("error_code", task.getErrorCode());
        cv.put("error_message", task.getErrorMessage());
        cv.put("created_at", task.getCreatedAt());
        cv.put("updated_at", task.getUpdatedAt());
        db.insertWithOnConflict(TABLE_TASKS, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @Override
    public synchronized TransferTask getTask(String taskId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor cursor = db.query(TABLE_TASKS, null, "task_id = ?",
                new String[]{taskId}, null, null, null)) {
            if (cursor.moveToFirst()) {
                return readTask(cursor);
            }
            return null;
        }
    }

    @Override
    public synchronized List<TransferTask> getAllTasks() {
        List<TransferTask> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor cursor = db.query(TABLE_TASKS, null, null, null, null, null, "created_at DESC")) {
            while (cursor.moveToNext()) {
                list.add(readTask(cursor));
            }
        }
        return list;
    }

    @Override
    public synchronized void deleteTask(String taskId) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete(TABLE_PARTS, "task_id = ?", new String[]{taskId});
            db.delete(TABLE_TASKS, "task_id = ?", new String[]{taskId});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    @Override
    public synchronized void replaceParts(String taskId, List<PartRecord> parts) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete(TABLE_PARTS, "task_id = ?", new String[]{taskId});
            for (PartRecord part : parts) {
                ContentValues cv = new ContentValues();
                cv.put("task_id", part.getTaskId());
                cv.put("part_number", part.getPartNumber());
                cv.put("offset_bytes", part.getOffset());
                cv.put("length_bytes", part.getLength());
                cv.put("etag", part.getETag());
                cv.put("status", part.getStatus());
                db.insert(TABLE_PARTS, null, cv);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    @Override
    public synchronized void markPartCompleted(String taskId, int partNumber, String eTag) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("etag", eTag);
        cv.put("status", PartRecord.STATUS_COMPLETED);
        db.update(TABLE_PARTS, cv, "task_id = ? AND part_number = ?",
                new String[]{taskId, String.valueOf(partNumber)});
    }

    @Override
    public synchronized List<PartRecord> getParts(String taskId) {
        List<PartRecord> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor cursor = db.query(TABLE_PARTS, null, "task_id = ?",
                new String[]{taskId}, null, null, "part_number ASC")) {
            while (cursor.moveToNext()) {
                list.add(new PartRecord(
                        cursor.getString(cursor.getColumnIndexOrThrow("task_id")),
                        cursor.getInt(cursor.getColumnIndexOrThrow("part_number")),
                        cursor.getLong(cursor.getColumnIndexOrThrow("offset_bytes")),
                        cursor.getLong(cursor.getColumnIndexOrThrow("length_bytes")),
                        cursor.getString(cursor.getColumnIndexOrThrow("etag")),
                        cursor.getInt(cursor.getColumnIndexOrThrow("status"))
                ));
            }
        }
        return list;
    }

    @Override
    public synchronized void deleteParts(String taskId) {
        SQLiteDatabase db = getWritableDatabase();
        db.delete(TABLE_PARTS, "task_id = ?", new String[]{taskId});
    }

    private TransferTask readTask(Cursor cursor) {
        String platformStr = cursor.getString(cursor.getColumnIndexOrThrow("platform"));
        S3Platform platform;
        try {
            platform = S3Platform.valueOf(platformStr);
        } catch (Exception ignored) {
            platform = S3Platform.CUSTOM;
        }
        String stateStr = cursor.getString(cursor.getColumnIndexOrThrow("state"));
        TransferState state;
        try {
            state = TransferState.valueOf(stateStr);
        } catch (Exception ignored) {
            state = TransferState.PAUSED;
        }
        TransferDirection direction = TransferDirection.UPLOAD;
        int directionIdx = cursor.getColumnIndex("direction");
        if (directionIdx >= 0) {
            String dirStr = cursor.getString(directionIdx);
            if (dirStr != null && !dirStr.isEmpty()) {
                try {
                    direction = TransferDirection.valueOf(dirStr);
                } catch (Exception ignored) {
                    direction = TransferDirection.UPLOAD;
                }
            }
        }
        return new TransferTask(
                cursor.getString(cursor.getColumnIndexOrThrow("task_id")),
                cursor.getString(cursor.getColumnIndexOrThrow("config_id")),
                direction,
                platform,
                cursor.getString(cursor.getColumnIndexOrThrow("endpoint")),
                cursor.getString(cursor.getColumnIndexOrThrow("region")),
                cursor.getString(cursor.getColumnIndexOrThrow("bucket")),
                cursor.getString(cursor.getColumnIndexOrThrow("object_key")),
                cursor.getString(cursor.getColumnIndexOrThrow("local_file_path")),
                cursor.getString(cursor.getColumnIndexOrThrow("content_type")),
                cursor.getLong(cursor.getColumnIndexOrThrow("file_size")),
                cursor.getLong(cursor.getColumnIndexOrThrow("file_last_modified")),
                cursor.getString(cursor.getColumnIndexOrThrow("upload_id")),
                cursor.getLong(cursor.getColumnIndexOrThrow("part_size")),
                cursor.getInt(cursor.getColumnIndexOrThrow("total_parts")),
                cursor.getInt(cursor.getColumnIndexOrThrow("completed_parts")),
                cursor.getLong(cursor.getColumnIndexOrThrow("uploaded_bytes")),
                state,
                cursor.getString(cursor.getColumnIndexOrThrow("etag")),
                cursor.getString(cursor.getColumnIndexOrThrow("error_code")),
                cursor.getString(cursor.getColumnIndexOrThrow("error_message")),
                cursor.getLong(cursor.getColumnIndexOrThrow("created_at")),
                cursor.getLong(cursor.getColumnIndexOrThrow("updated_at"))
        );
    }
}
