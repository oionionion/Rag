package com.yizhaoqi.smartpai.queue;

import com.yizhaoqi.smartpai.model.FileProcessingTask;

public interface FileTaskPublisher {
    void send(long outboxId, FileProcessingTask task, long timeoutSeconds) throws Exception;
}
