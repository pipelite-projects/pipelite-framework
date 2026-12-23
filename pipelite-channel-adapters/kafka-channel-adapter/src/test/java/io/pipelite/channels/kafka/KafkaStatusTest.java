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

import io.pipelite.spi.endpoint.EndpointStatus;
import io.pipelite.spi.source.SourceContext;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;

public class KafkaStatusTest {

    @Test
    @SuppressWarnings("unchecked")
    public void theSourceIsDownWhileTheBrokersDoNotAnswer() {
        final Consumer<Object, Object> consumer = Mockito.mock(Consumer.class);
        final TopicPartition partition = new TopicPartition("orders", 0);
        Mockito.when(consumer.assignment()).thenReturn(Set.of(partition));
        Mockito.when(consumer.endOffsets(anySet(), any(Duration.class)))
            .thenThrow(new TimeoutException("no answer"))
            .thenReturn(Map.of(partition, 0L));
        final KafkaSource source = new KafkaSource(consumer, "orders", Duration.ofMillis(10));
        source.setCheckPeriodForTest(Duration.ZERO);

        Assert.assertEquals(EndpointStatus.State.UNKNOWN, source.getStatus().state());
        Assert.assertThrows(TimeoutException.class, source::checkConnection);
        source.checkConnection();
        Assert.assertEquals(EndpointStatus.State.UP, source.getStatus().state());
    }

    /** With the real client and nothing listening where the brokers should be. */
    @Test
    public void theSourceIsDownWhenThereIsNoBrokerAtAll() {
        final KafkaSource source = new KafkaSource(new KafkaConsumer<>(Map.of(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1",
            ConsumerConfig.GROUP_ID_CONFIG, "status-test",
            ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
            ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)),
            "orders", Duration.ofMillis(100));
        source.setCheckPeriodForTest(Duration.ofSeconds(1));
        final SourceContext context = Mockito.mock(SourceContext.class);
        Mockito.when(context.threadFactory()).thenReturn(Thread::new);
        Mockito.when(context.isRunning()).thenReturn(true);

        source.start(context);
        try {
            Awaitility.await().atMost(15, TimeUnit.SECONDS)
                .until(() -> source.getStatus().state() == EndpointStatus.State.DOWN);
            Assert.assertNotNull(source.getStatus().lastError());
        } finally {
            Mockito.when(context.isRunning()).thenReturn(false);
            source.stop();
        }
    }

}
