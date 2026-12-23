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

import io.pipelite.spi.source.SourceContext;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.awaitility.Awaitility;
import org.junit.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

public class KafkaRestartTest {

    private final List<Consumer<Object, Object>> consumers = new ArrayList<>();

    @Test
    public void aSourceStartedAgainReadsWithANewConsumer() {
        final KafkaSource source = new KafkaSource(this::consumer, "orders", Duration.ofMillis(10));

        final SourceContext first = context();
        source.start(first);
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> verify(consumers.get(0), atLeastOnce()).poll(any(Duration.class)));
        Mockito.when(first.isRunning()).thenReturn(false);
        source.stop();
        verify(consumers.get(0)).close();

        final SourceContext second = context();
        source.start(second);
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> verify(consumers.get(1), atLeastOnce()).poll(any(Duration.class)));
        Mockito.when(second.isRunning()).thenReturn(false);
        source.stop();
    }

    @SuppressWarnings("unchecked")
    private Consumer<Object, Object> consumer() {
        final Consumer<Object, Object> consumer = Mockito.mock(Consumer.class);
        Mockito.when(consumer.poll(any(Duration.class))).thenReturn(ConsumerRecords.empty());
        consumers.add(consumer);
        return consumer;
    }

    private static SourceContext context() {
        final SourceContext context = Mockito.mock(SourceContext.class);
        Mockito.when(context.threadFactory()).thenReturn(Thread::new);
        Mockito.when(context.isRunning()).thenReturn(true);
        return context;
    }

}
