package com.smarteye.s3transfer.demo;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.smarteye.s3transfer.TransferDirection;
import com.smarteye.s3transfer.TransferState;
import com.smarteye.s3transfer.TransferTask;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 传输任务列表适配器（纯 Android 原生 BaseAdapter，无 AndroidX）。
 */
public class TaskListAdapter extends BaseAdapter {

    public interface OnTaskActionListener {
        void onPause(TransferTask task);

        void onResume(TransferTask task);

        void onCancel(TransferTask task);

        void onDelete(TransferTask task);
    }

    private final LayoutInflater inflater;
    private final OnTaskActionListener actionListener;
    private final List<TransferTask> items = new ArrayList<>();

    public TaskListAdapter(Context context, OnTaskActionListener actionListener) {
        this.inflater = LayoutInflater.from(context);
        this.actionListener = actionListener;
    }

    public void setTasks(List<TransferTask> tasks) {
        items.clear();
        if (tasks != null) {
            items.addAll(tasks);
        }
        notifyDataSetChanged();
    }

    public void upsertTask(TransferTask task) {
        if (task == null) {
            return;
        }
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).getTaskId().equals(task.getTaskId())) {
                items.set(i, task);
                notifyDataSetChanged();
                return;
            }
        }
        items.add(0, task);
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return items.size();
    }

    @Override
    public TransferTask getItem(int position) {
        return items.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        ViewHolder holder;
        if (convertView == null) {
            convertView = inflater.inflate(R.layout.item_transfer_task, parent, false);
            holder = new ViewHolder(convertView);
            convertView.setTag(holder);
        } else {
            holder = (ViewHolder) convertView.getTag();
        }

        final TransferTask task = getItem(position);
        String fileName = new File(task.getLocalFilePath()).getName();
        String dirLabel = task.getDirection() == TransferDirection.DOWNLOAD ? "下载" : "上传";
        holder.title.setText(fileName + " [" + dirLabel + " · " + task.getPlatform().getDisplayName() + "]");
        holder.state.setText(task.getState().name());
        holder.target.setText(task.getBucket() + " / " + task.getObjectKey());
        holder.progressBar.setProgress(task.getProgressPercent());

        String detail = String.format(Locale.US, "%d%% | %.2f / %.2f MB | 分片 %d/%d",
                task.getProgressPercent(),
                bytesToMb(task.getTransferredBytes()),
                bytesToMb(task.getFileSize()),
                task.getCompletedParts(),
                task.getTotalParts());
        if (task.getErrorMessage() != null && !task.getErrorMessage().isEmpty()) {
            detail += " | " + task.getErrorCode() + ": " + task.getErrorMessage();
        } else if (task.getDirection() == TransferDirection.DOWNLOAD
                && task.getState() == TransferState.COMPLETED) {
            detail += " | 已保存: " + task.getLocalFilePath();
        } else if (task.getETag() != null && !task.getETag().isEmpty()) {
            detail += " | ETag=" + task.getETag();
        }
        holder.detail.setText(detail);

        TransferState state = task.getState();
        holder.btnPause.setEnabled(state.isActive());
        holder.btnResume.setEnabled(state == TransferState.PAUSED || state == TransferState.FAILED);
        holder.btnCancel.setEnabled(!state.isTerminal());

        holder.btnPause.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                actionListener.onPause(task);
            }
        });
        holder.btnResume.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                actionListener.onResume(task);
            }
        });
        holder.btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                actionListener.onCancel(task);
            }
        });
        holder.btnDelete.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                actionListener.onDelete(task);
            }
        });

        return convertView;
    }

    private static double bytesToMb(long bytes) {
        return bytes / (1024.0 * 1024.0);
    }

    private static final class ViewHolder {
        final TextView title;
        final TextView state;
        final TextView target;
        final ProgressBar progressBar;
        final TextView detail;
        final Button btnPause;
        final Button btnResume;
        final Button btnCancel;
        final Button btnDelete;

        ViewHolder(View root) {
            title = root.findViewById(R.id.tv_item_title);
            state = root.findViewById(R.id.tv_item_state);
            target = root.findViewById(R.id.tv_item_target);
            progressBar = root.findViewById(R.id.pb_item_progress);
            detail = root.findViewById(R.id.tv_item_detail);
            btnPause = root.findViewById(R.id.btn_item_pause);
            btnResume = root.findViewById(R.id.btn_item_resume);
            btnCancel = root.findViewById(R.id.btn_item_cancel);
            btnDelete = root.findViewById(R.id.btn_item_delete);
        }
    }
}
