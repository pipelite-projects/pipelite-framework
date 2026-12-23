/*
 * Copyright (C) 2023-2024 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.pipelite.channels.kafka;

import io.pipelite.spi.endpoint.Endpoint;

import io.pipelite.channels.kafka.config.KafkaChannelConfiguration;
import io.pipelite.channels.kafka.support.KafkaConstants;
import io.pipelite.spi.endpoint.EndpointStatus;
import io.pipelite.spi.endpoint.EndpointURL;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the Kafka producer does with an exchange, and, since issue #159, that it releases the Kafka
 * producer it holds when it is closed. Before, the producer of a flow was never closed (its
 * context-stopped hook was never called), and neither was the one created for every exchange
 * supplied to a {@code kafka://} destination: a connection and a sender thread leaked each time.
 * <p>
 * A send that fails is thrown, so that the flow does not take the record as delivered.
 */
public class DefaultKafkaProducerTest {

    private KafkaProducer<Object, Object> kafkaProducer;
    private DefaultKafkaProducer subject;

    @SuppressWarnings("unchecked")
    @Before
    public void setup() {
        kafkaProducer = mock(KafkaProducer.class);
        when(kafkaProducer.send(any())).thenReturn(CompletableFuture.completedFuture(null));
        subject = new DefaultKafkaProducer((Endpoint) () -> EndpointURL.parse("orders"),
            mock(KafkaChannelConfiguration.class), kafkaProducer);
    }

    private static StubExchange exchangeWith(Object payload, Object key) {
        final StubExchange exchange = new StubExchange();
        exchange.setInputPayload(payload);
        if (key != null) {
            exchange.putHeader(KafkaConstants.KAFKA_RECORD_KEY_EXCHANGE_HEADER_NAME, key);
        }
        return exchange;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void givenAnExchange_thenTheRecordIsSentToTheTopicWithTheKeyHeaderAndTheValuePayloadAndFlushed() {
        subject.produce(exchangeWith("a value", "a key"));

        final ArgumentCaptor<ProducerRecord<Object, Object>> record = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaProducer).send(record.capture());
        Assert.assertEquals("orders", record.getValue().topic());
        Assert.assertEquals("a key", record.getValue().key());
        Assert.assertEquals("a value", record.getValue().value());
        verify(kafkaProducer).flush();
    }

    /** Issue #171: the headers the flow chose to hand over are the headers of the record, written as UTF-8 text. */
    @Test
    @SuppressWarnings("unchecked")
    public void givenHeadersChosenByTheFlow_thenTheyAreTheHeadersOfTheRecord() {
        subject.produce(exchangeWith("a value", "a key"), java.util.Map.of("Idempotency-Key", "req-1"));

        final ArgumentCaptor<ProducerRecord<Object, Object>> record = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaProducer).send(record.capture());
        final org.apache.kafka.common.header.Header header = record.getValue().headers().lastHeader("Idempotency-Key");
        Assert.assertNotNull(header);
        Assert.assertEquals("req-1", new String(header.value(), java.nio.charset.StandardCharsets.UTF_8));
        Assert.assertEquals("a key", record.getValue().key());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void givenNoHeadersChosen_thenTheRecordHasNone() {
        subject.produce(exchangeWith("a value", "a key"), java.util.Map.of());

        final ArgumentCaptor<ProducerRecord<Object, Object>> record = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaProducer).send(record.capture());
        Assert.assertFalse(record.getValue().headers().iterator().hasNext());
    }

    @Test
    public void givenAnExchangeWithoutPayload_thenNothingIsSent() {
        subject.produce(exchangeWith(null, "a key"));

        verify(kafkaProducer, never()).send(org.mockito.ArgumentMatchers.any());
    }

    @Test
    public void givenTheRecordIsDelivered_thenTheEndpointIsUp() {
        subject.produce(exchangeWith("a value", "a key"));

        Assert.assertEquals(EndpointStatus.State.UP, subject.getStatus().state());
    }

    @Test
    public void givenTheSendFails_thenTheExceptionOfKafkaIsThrownAndTheEndpointIsDown() {
        final TimeoutException failure = new TimeoutException("expired");
        sendFailsWith(failure);

        final TimeoutException thrown = Assert.assertThrows(TimeoutException.class,
            () -> subject.produce(exchangeWith("a value", "a key"), java.util.Map.of()));

        Assert.assertSame(failure, thrown);
        Assert.assertEquals(EndpointStatus.State.DOWN, subject.getStatus().state());
    }

    @Test
    public void givenTheRecordIsTooLarge_thenItIsThrownAndTheStatusDoesNotChange() {
        sendFailsWith(new RecordTooLargeException("too large"));

        Assert.assertThrows(RecordTooLargeException.class, () -> subject.produce(exchangeWith("a value", "a key")));

        Assert.assertEquals(EndpointStatus.State.UNKNOWN, subject.getStatus().state());
    }

    @Test
    public void givenTheSendFailsWithACheckedException_thenItIsTheCauseOfAKafkaException() {
        final Exception failure = new Exception("refused");
        sendFailsWith(failure);

        final KafkaException thrown = Assert.assertThrows(KafkaException.class,
            () -> subject.produce(exchangeWith("a value", "a key")));

        Assert.assertSame(failure, thrown.getCause());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void givenTheThreadIsInterruptedWhileWaiting_thenItIsThrownAndTheThreadStaysInterrupted() throws Exception {
        final Future<RecordMetadata> sent = mock(Future.class);
        when(sent.get()).thenThrow(new InterruptedException());
        when(kafkaProducer.send(any())).thenReturn(sent);

        try {
            Assert.assertThrows(InterruptException.class, () -> subject.produce(exchangeWith("a value", "a key")));
            Assert.assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private void sendFailsWith(Exception failure) {
        when(kafkaProducer.send(any())).thenReturn(CompletableFuture.failedFuture(failure));
    }

    @Test
    public void givenTheProducerIsClosed_thenTheKafkaProducerIsClosedOnce() {
        subject.close();

        verify(kafkaProducer, times(1)).close();
    }
}
