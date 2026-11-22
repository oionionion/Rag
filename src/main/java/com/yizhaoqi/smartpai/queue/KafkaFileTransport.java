package com.yizhaoqi.smartpai.queue;

import com.yizhaoqi.smartpai.config.KafkaConfig;
import com.yizhaoqi.smartpai.consumer.FileProcessingConsumer;
import com.yizhaoqi.smartpai.consumer.FileProcessingListenerGate;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name="file.processing.transport", havingValue="kafka", matchIfMissing=true)
public class KafkaFileTransport implements FileTaskPublisher {
    private final KafkaTemplate<String,Object> template;
    private final KafkaConfig config;
    private final org.springframework.beans.factory.ObjectProvider<FileProcessingConsumer> worker;

    public KafkaFileTransport(KafkaTemplate<String,Object> template, KafkaConfig config, org.springframework.beans.factory.ObjectProvider<FileProcessingConsumer> worker) {
        this.template = template;
        this.config = config;
        this.worker = worker;
    }

    public void send(long id, FileProcessingTask task, long timeoutSeconds) {
        template.executeInTransaction(ops -> {
            try {
                return ops.send(config.getFileProcessingTopic(), task.getFileMd5(), task).get(timeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted awaiting broker confirmation", ex);
            } catch (Exception ex) {
                throw new IllegalStateException("Kafka send failed", ex);
            }
        });
    }

    @KafkaListener(id=FileProcessingListenerGate.LISTENER_ID, topics="#{kafkaConfig.getFileProcessingTopic()}", groupId="#{kafkaConfig.getFileProcessingGroupId()}")
    public void receive(FileProcessingTask task) { worker.getObject().processTask(task); }
}
