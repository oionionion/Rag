package com.yizhaoqi.smartpai.queue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.consumer.FileProcessingConsumer;
import com.yizhaoqi.smartpai.consumer.FileProcessingListenerGate;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.model.FileProcessingDeadLetter;
import com.yizhaoqi.smartpai.repository.FileProcessingDeadLetterRepository;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.store.ReadOffsetType;
import org.apache.rocketmq.client.consumer.store.RemoteBrokerOffsetStore;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.impl.consumer.ProcessQueue;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageAccessor;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class RocketFileTransportTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final FileProcessingConsumer worker = mock(FileProcessingConsumer.class);
    private final FileProcessingDeadLetterRepository deadLetters = mock(FileProcessingDeadLetterRepository.class);
    private final FileProcessingListenerGate gate = new FileProcessingListenerGate(mock(ObjectProvider.class));
    private final RocketFileTransport transport = transport("unused", "FileTasks", "Workers", gate);

    private RocketFileTransport transport(String address, String topic, String group, FileProcessingListenerGate gate) {
        ObjectProvider<FileProcessingConsumer> ref = mock(ObjectProvider.class);
        when(ref.getObject()).thenReturn(worker);
        return new RocketFileTransport(address, topic, group, mapper, ref, deadLetters, gate);
    }

    private MessageExt delivery(int reconsumes) throws Exception {
        var msg = new MessageExt();
        msg.setKeys("17");
        msg.setBody(mapper.writeValueAsBytes(new FileProcessingTask("fixture", null, "file.pdf")));
        msg.setReconsumeTimes(reconsumes);
        return msg;
    }

    @Test void archiveRetryNeverReentersBusinessAndOnlySuccessfulArchiveIsAcknowledged() throws Exception {
        doThrow(new IllegalStateException("parse failed")).when(worker).processTask(any());
        when(deadLetters.save(any())).thenThrow(new IllegalStateException("database offline"))
                .thenAnswer(i -> i.getArgument(0));
        for (int n = 0; n < 4; n++) assertEquals(RECONSUME_LATER, transport.handle(delivery(n)));
        verify(deadLetters, never()).save(any());
        assertEquals(RECONSUME_LATER, transport.handle(delivery(4)));
        assertEquals(CONSUME_SUCCESS, transport.handle(delivery(5)));
        verify(worker, times(5)).processTask(any());
        var rows = ArgumentCaptor.forClass(FileProcessingDeadLetter.class);
        verify(deadLetters, times(2)).save(rows.capture());
        assertEquals("parse failed", rows.getAllValues().get(0).getErrorMessage());
        assertEquals("rocketmq:FileTasks", rows.getValue().getSourceTopic());
        assertEquals(17L, rows.getValue().getSourceOffset());
        assertEquals("fixture", rows.getValue().getFileMd5());
    }

    @Test void archivedOutboxRedeliveryIsTerminalEvenWhenRepublishedAsNew() throws Exception {
        when(deadLetters.existsBySourceTopicAndSourcePartitionAndSourceOffset("rocketmq:FileTasks", 0, 17L)).thenReturn(true);
        assertEquals(CONSUME_SUCCESS, transport.handle(delivery(0)));
        verifyNoInteractions(worker);
        verify(deadLetters, never()).save(any());
    }

    @Test void lastBrokerAttemptWithDatabaseDownIsNeverAcknowledged() throws Exception {
        when(deadLetters.save(any())).thenThrow(new IllegalStateException("database offline"));
        assertEquals(RECONSUME_LATER, transport.handle(delivery(8)));
        verifyNoInteractions(worker);
    }

    @Test void shutdownReleasesPausedDeliveryWithoutProcessingOrArchiving() throws Exception {
        var paused = spy(new FileProcessingListenerGate(mock(ObjectProvider.class)));
        var t = transport("unused", "FileTasks", "Workers", paused);
        var entered = new CountDownLatch(1);
        doAnswer(i -> { entered.countDown(); return i.callRealMethod(); }).when(paused).awaitRunning();
        paused.pause("index-switch");
        var pending = new FutureTask<>(() -> t.handle(delivery(4)));
        var thread = new Thread(pending);
        thread.setDaemon(true);
        thread.start();
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            t.close();
            assertEquals(RECONSUME_LATER, pending.get(3, TimeUnit.SECONDS));
            verifyNoInteractions(worker, deadLetters);
        } finally { thread.interrupt(); }
    }

    @Test void lastBusinessAttemptCanStillSucceedWithoutArchiving() throws Exception {
        assertEquals(CONSUME_SUCCESS, transport.handle(delivery(4)));
        verify(worker).processTask(any());
        verify(deadLetters, never()).save(any());
    }

    @Test void archiveInsertRaceIsAcknowledgedOnlyIfTheSameOutboxRowExists() throws Exception {
        when(deadLetters.save(any())).thenThrow(new DataIntegrityViolationException("constraint"));
        when(deadLetters.existsBySourceTopicAndSourcePartitionAndSourceOffset("rocketmq:FileTasks", 0, 17L))
                .thenReturn(false, false, false, true);
        assertEquals(RECONSUME_LATER, transport.handle(delivery(8)));
        assertEquals(CONSUME_SUCCESS, transport.handle(delivery(8)));
        verifyNoInteractions(worker);
    }

    @Test void onlySendOkConfirmsPublicationToTheOutbox() throws Exception {
        var producer = mock(DefaultMQProducer.class);
        var result = mock(SendResult.class);
        when(result.getSendStatus()).thenReturn(SendStatus.FLUSH_DISK_TIMEOUT, SendStatus.SEND_OK);
        when(producer.send(any(Message.class), eq(2000L))).thenReturn(result);
        ReflectionTestUtils.setField(transport, "producer", producer);
        var task = new FileProcessingTask("fixture", null, "file.pdf");
        assertThrows(IllegalStateException.class, () -> transport.send(17L, task, 2));
        transport.send(17L, task, 2);
        transport.close();
        verify(producer).shutdown();
    }

    @Test void eventKeyIdentifiesTheOutboxOperationNotTheFile() {
        var a = RocketFileTransport.message("FileTasks", 17L, new byte[]{1});
        var b = RocketFileTransport.message("FileTasks", 18L, new byte[]{1});
        assertNotEquals(a.getKeys(), b.getKeys());
        assertEquals("17", a.getKeys());
        assertArrayEquals(new byte[]{1}, a.getBody());
    }

    @Test void sdkDoesNotExpireHealthyLongRunningCallback() throws Exception {
        var client = spy(transport.newConsumer());
        // Exercise the 5.3.3 concurrent cleaner without waiting two hours or starting a broker.
        doNothing().when(client).sendMessageBack(any(), anyInt());
        var queue = new ProcessQueue();
        var msg = delivery(0);
        MessageAccessor.setConsumeStartTimeStamp(msg, Long.toString(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2)));
        queue.putMessage(List.of(msg));
        queue.cleanExpiredMsg(client);
        verify(client, never()).sendMessageBack(any(), anyInt());
        assertEquals(1, queue.getMsgCount().get());
    }

    @Test void retriesStartupHonorsAllPauseReasonsAndDoesNotRestartAfterClose() throws Exception {
        var t = spy(transport);
        var failed = mock(DefaultMQPushConsumer.class);
        var live = mock(DefaultMQPushConsumer.class);
        doThrow(new MQClientException("startup failed", null)).when(failed).start();
        doReturn(failed, live).when(t).newConsumer();
        t.ensureConsumer();
        verify(failed).shutdown();
        t.ensureConsumer();
        gate.pause("heap");
        gate.pause("index");
        t.ensureConsumer();
        gate.resume("heap");
        t.ensureConsumer();
        verify(live).suspend();
        verify(live, never()).resume();
        gate.resume("index");
        t.ensureConsumer();
        verify(live).resume();
        t.close();
        t.close();
        t.ensureConsumer();
        verify(live).start();
        verify(live).shutdown();
        verify(t, times(2)).newConsumer();
        assertThrows(IllegalStateException.class, () -> t.send(17L, new FileProcessingTask(), 1));
    }

    @Test @EnabledIfEnvironmentVariable(named="DOCMIND_TEST_ROCKETMQ", matches="127\\.0\\.0\\.1:[0-9]+")
    void publishesAndConsumesAcrossRealBroker() throws Exception {
        String tag = UUID.randomUUID().toString().replace("-", "");
        String topic = "DocMindSmoke" + tag, group = "Smoke" + tag;
        var t = spy(transport(System.getenv("DOCMIND_TEST_ROCKETMQ"), topic, group, gate));
        var client = t.newConsumer();
        doReturn(client).when(t).newConsumer();
        var received = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        doAnswer(i -> {
            assertEquals(tag, ((FileProcessingTask) i.getArgument(0)).getFileMd5());
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("smoke: retry once");
            received.countDown();
            return null;
        }).when(worker).processTask(any());
        try {
            t.ensureConsumer();
            t.send(17, new FileProcessingTask(tag, null, "public-fixture.pdf"), 15);
            assertTrue(received.await(120, TimeUnit.SECONDS), "No matching redelivery by real broker");
            // A latch in the callback does not prove ACK. Query the broker with a separate offset
            // store, so reading stale persisted offsets cannot overwrite the live consumer's cache.
            var offsets = new RemoteBrokerOffsetStore(client.getDefaultMQPushConsumerImpl().getmQClientFactory(), group);
            for (String source : List.of(topic, "%RETRY%" + group)) {
                await().alias("broker committed " + source).atMost(30, TimeUnit.SECONDS)
                        .ignoreException(MQClientException.class).until(() -> client.fetchSubscribeMessageQueues(source).stream()
                                .anyMatch(q -> offsets.readOffset(q, ReadOffsetType.READ_FROM_STORE) > 0));
            }
            verify(deadLetters, never()).save(any());
        } finally { t.close(); }
    }
}
