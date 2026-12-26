package com.smarteye.s3transfer.internal.engine;

import com.smarteye.s3transfer.TransferListener;
import com.smarteye.s3transfer.TransferTask;

/**
 * 传输任务执行器统一接口（上传 / 下载共用）。
 */
interface TaskRunner extends Runnable {

    interface CompletionHook {
        void onFinished(String taskId, TaskRunner runner);
    }

    void setListener(TransferListener listener);

    void requestPause();

    void requestCancel();

    /** 删除任务时调用：中止网络请求与清理远端/临时资源，但不回写 CANCELED 状态到持久化存储。 */
    void requestDelete();

    TransferTask getCurrentTask();
}
