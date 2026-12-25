package com.smarteye.s3transfer;

/**
 * {@link TransferListener} 的空实现适配器，方便仅关注部分回调的调用方继承。
 */
public abstract class TransferListenerAdapter implements TransferListener {

    @Override
    public void onStateChanged(TransferTask task) {
    }

    @Override
    public void onProgressChanged(TransferTask task, long uploadedBytes, long totalBytes) {
    }

    @Override
    public void onCompleted(TransferTask task) {
    }

    @Override
    public void onError(TransferTask task, S3Exception error) {
    }
}
