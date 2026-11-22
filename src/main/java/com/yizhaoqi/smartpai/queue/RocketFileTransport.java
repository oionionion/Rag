package com.yizhaoqi.smartpai.queue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.consumer.FileProcessingConsumer;
import com.yizhaoqi.smartpai.consumer.FileProcessingListenerGate;
import com.yizhaoqi.smartpai.model.FileProcessingDeadLetter;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.repository.FileProcessingDeadLetterRepository;
import jakarta.annotation.PreDestroy;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name="file.processing.transport", havingValue="rocketmq")
public class RocketFileTransport implements FileTaskPublisher {
    private static final Logger log = LoggerFactory.getLogger(RocketFileTransport.class);
    // reconsumeTimes is zero-based: deliveries 0..4 can do business, 5..8 can only archive.
    private static final int LAST_WORK_ATTEMPT = 4;
    private static final int LAST_ARCHIVE_ATTEMPT = 8;
    private final String address, topic, group;
    private final ObjectMapper mapper;
    private final ObjectProvider<FileProcessingConsumer> worker;
    private final FileProcessingDeadLetterRepository deadLetters;
    private DefaultMQProducer producer;
    private DefaultMQPushConsumer consumer;
    private boolean closed, pullSuspended;
    private final FileProcessingListenerGate gate;

    public RocketFileTransport(@Value("${file.processing.rocketmq.nameserver:127.0.0.1:9876}") String address,
                               @Value("${file.processing.rocketmq.topic:DocMindFileTasks}") String topic,
                               @Value("${file.processing.rocketmq.group:DocMindFileWorkers}") String group,
                               ObjectMapper mapper, ObjectProvider<FileProcessingConsumer> worker,
                               FileProcessingDeadLetterRepository deadLetters, FileProcessingListenerGate gate) {
        this.address = address;
        this.topic = topic;
        this.group = group;
        this.mapper = mapper;
        this.worker = worker;
        this.deadLetters = deadLetters;
        this.gate = gate;
    }

    // Startup is retried independently of application availability so intake can continue while MQ is down.
    @Scheduled(fixedDelayString="${file.processing.rocketmq.start-interval-ms:5000}")
    public synchronized void ensureConsumer() {
        if (closed) return;
        boolean paused = gate.isPaused();
        if (consumer != null) {
            if (paused != pullSuspended) {
                if (paused) consumer.suspend(); else consumer.resume();
                pullSuspended = paused;
            }
            return;
        }
        if (paused) return;
        var client = newConsumer();
        try {
            client.subscribe(topic, "*");
            client.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
                for (MessageExt message : messages) {
                    if (handle(message) == ConsumeConcurrentlyStatus.RECONSUME_LATER) return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                }
                return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            });
            client.start();
            consumer = client;
        } catch (Exception ex) {
            client.shutdown();
            log.warn("RocketMQ consumer startup failed, will retry: {}", ex.getMessage());
        }
    }

    DefaultMQPushConsumer newConsumer() {
        var client = new DefaultMQPushConsumer(group);
        client.setNamesrvAddr(address);
        client.setConsumeThreadMin(1);
        client.setConsumeThreadMax(1);
        client.setPullBatchSize(1);
        client.setPullThresholdForQueue(1);
        client.setConsumeMessageBatchMaxSize(1);
        client.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        client.setMaxReconsumeTimes(LAST_ARCHIVE_ATTEMPT);
        // The concurrent SDK cleaner resends a live callback after 15 min, including time in
        // the gate. We use a renewable DB lease, not a fixed wall-clock deadline for a document.
        // 5.3.3 has no off switch; this is in minutes and its conversion to millis must not overflow.
        client.setConsumeTimeout(Integer.MAX_VALUE);
        client.setAwaitTerminationMillisWhenShutdown(TimeUnit.SECONDS.toMillis(30));
        return client;
    }

    ConsumeConcurrentlyStatus handle(MessageExt message) {
        try {
            if (!gate.awaitRunning()) return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            long outboxId = Long.parseLong(message.getKeys());
            String source = "rocketmq:" + topic;
            if (deadLetters.existsBySourceTopicAndSourcePartitionAndSourceOffset(source, 0, outboxId)) {
                return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            }
            String reason = "Broker delivery budget exhausted; retrying dead-letter archive only";
            if (message.getReconsumeTimes() <= LAST_WORK_ATTEMPT) {
                try {
                    worker.getObject().processTask(mapper.readValue(message.getBody(), FileProcessingTask.class));
                    return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
                } catch (Exception ex) {
                    if (message.getReconsumeTimes() < LAST_WORK_ATTEMPT || Thread.currentThread().isInterrupted()) {
                        return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                    }
                    reason = String.valueOf(ex.getMessage());
                    // Broker send-back does not carry our local exception on the next delivery.
                    log.error("Final RocketMQ business attempt failed, outboxId={}", outboxId, ex);
                }
            }
            archive(message, source, outboxId, reason);
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return ConsumeConcurrentlyStatus.RECONSUME_LATER;
        } catch (RuntimeException ex) {
            log.error("Cannot confirm RocketMQ task, retaining for retry/DLQ, outboxId={}", message.getKeys(), ex);
            return ConsumeConcurrentlyStatus.RECONSUME_LATER;
        }
    }

    private void archive(MessageExt message, String source, long outboxId, String reason) {
        var row = new FileProcessingDeadLetter();
        row.setSourceTopic(source);
        row.setSourcePartition(0);
        row.setSourceOffset(outboxId);
        row.setPayload(new String(message.getBody(), StandardCharsets.UTF_8));
        try {
            var task = mapper.readValue(message.getBody(), FileProcessingTask.class);
            row.setFileMd5(task.getFileMd5());
            row.setTaskType(task.getTaskType());
        } catch (java.io.IOException ignored) { /* keep the malformed payload for investigation */ }
        row.setErrorMessage(reason.substring(0, Math.min(1000, reason.length())));
        try {
            deadLetters.save(row);
        } catch (DataIntegrityViolationException ex) {
            // A racing writer may have committed this exact outbox key. Other constraints are not ACKs.
            if (!deadLetters.existsBySourceTopicAndSourcePartitionAndSourceOffset(source, 0, outboxId)) throw ex;
            return;
        }
        log.error("RocketMQ file task exhausted retries, outboxId={}", outboxId);
    }

    static Message message(String topic, long id, byte[] body) {
        return new Message(topic, "ingest", Long.toString(id), body);
    }

    private synchronized DefaultMQProducer producer() throws Exception {
        if (closed) throw new IllegalStateException("transport closed");
        if (producer == null) {
            var client = new DefaultMQProducer(group + "Publisher");
            client.setNamesrvAddr(address);
            try { client.start(); } catch (Exception e) { client.shutdown(); throw e; }
            producer = client;
        }
        return producer;
    }

    public void send(long id, FileProcessingTask task, long timeoutSeconds) throws Exception {
        var result = producer().send(message(topic, id, mapper.writeValueAsBytes(task)), TimeUnit.SECONDS.toMillis(timeoutSeconds));
        if (result.getSendStatus() != SendStatus.SEND_OK) throw new IllegalStateException("RocketMQ send: " + result.getSendStatus());
    }

    @PreDestroy
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            gate.stopRocketDeliveries();
        }
        // Do not hold the transport lock while the SDK drains in-flight callbacks and commits offsets.
        try {
            if (consumer != null) consumer.shutdown();
        } finally {
            if (producer != null) producer.shutdown();
        }
    }
}
