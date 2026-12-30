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
package io.pipelite.core.source.internal;

import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.SimpleMessage;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInbox;
import io.pipelite.core.flow.internal.ExchangePostProcessor;
import io.pipelite.core.flow.internal.ExchangePreProcessor;
import io.pipelite.core.flow.internal.FlowNode;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.Headers;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointURL;
import io.pipelite.spi.source.PollingSource;
import io.pipelite.spi.source.SourceContext;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * A {@link PollingSource} may hand any number of records over from one {@code poll()}: it does so on the thread that
 * takes from the queue, so that thread must never wait for room in it, while every other sender still does.
 */
public class PollingSourceServiceTest {

    /** More than the queue lets in before it makes a sender wait. */
    private static final int RECORDS = 30;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final List<Object> processed = new CopyOnWriteArrayList<>();
    private PollingSourceService service;

    @Before
    public void setup() {
        processed.clear();
    }

    @After
    public void tearDown() {
        if (service != null) {
            service.stop();
        }
    }

    @Test
    public void givenMoreRecordsThanTheQueueHoldsInOnePoll_thenTheyAreAllProcessedInOrder() {
        final HandingOverSource source = new HandingOverSource(context -> { });
        start(source, payload -> processed.add(payload));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> processed.size() == RECORDS);

        Assert.assertEquals(records(), processed);
    }

    @Test
    public void givenMoreRecordsThanTheQueueHoldsInOnePoll_thenEachIsDurableWhenAcceptReturns() throws Exception {
        final SegmentedLogDurableInbox inbox = new SegmentedLogDurableInbox(
            temporaryFolder.newFolder("inbox").toPath(), "test-resource", new DistributedIdentityGeneratorImpl());
        final List<Integer> pendingAfterTheLastAccept = new CopyOnWriteArrayList<>();
        final HandingOverSource source = new HandingOverSource(
            context -> pendingAfterTheLastAccept.add(inbox.pendingEntries().size()));
        service = newService(source, payload -> processed.add(payload));
        service.setDurableInbox(inbox);
        service.start();

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> processed.size() == RECORDS);

        // What the source reads right before it saves its position: none of them processed yet, all of them written.
        Assert.assertEquals(List.of(RECORDS), pendingAfterTheLastAccept);
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> inbox.pendingEntries().isEmpty());
    }

    @Test
    public void givenAnotherThreadSendsToAFullQueue_thenItIsStillMadeToWait() throws Exception {
        final AtomicBoolean otherAccepted = new AtomicBoolean();
        final AtomicBoolean waitedDuringThePoll = new AtomicBoolean();
        final CountDownLatch release = new CountDownLatch(1);
        final HandingOverSource source = new HandingOverSource(context -> {
            final Thread other = context.threadFactory().newThread(() -> {
                context.accept(context.newExchange("from-another-thread"));
                otherAccepted.set(true);
            });
            other.start();
            try {
                other.join(300);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            // the poll has not returned yet: what counts is who sends, not when
            waitedDuringThePoll.set(other.isAlive());
        });
        start(source, payload -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            processed.add(payload);
        });

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(waitedDuringThePoll::get);
        Assert.assertTrue(service.isBackPressured());
        Assert.assertFalse(otherAccepted.get());

        release.countDown();
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> processed.size() == RECORDS + 1);

        Assert.assertTrue(otherAccepted.get());
        final List<Object> expected = new ArrayList<>(records());
        expected.add("from-another-thread");
        Assert.assertEquals(expected, processed);
    }

    private static List<Object> records() {
        return IntStream.range(0, RECORDS).mapToObj(index -> (Object) ("record-" + index)).collect(Collectors.toList());
    }

    private void start(PollingSource source, java.util.function.Consumer<Object> onProcess) {
        service = newService(source, onProcess);
        service.start();
    }

    private static PollingSourceService newService(PollingSource source, java.util.function.Consumer<Object> onProcess) {
        final PollingSourceService created = PollingSourceService.create(source,
            (Endpoint) () -> EndpointURL.parse("test-source?period=5&batchSize=50"), "test");
        created.setFlowName("test-flow");
        created.setSourceEndpointResource("test-source");
        created.setProcessorName("test-processor");
        created.setExchangeFactory(new TestExchangeFactory());
        created.setNext(node(exchange -> onProcess.accept(exchange.getInputPayload())));
        return created;
    }

    /** Hands {@link #RECORDS} records over from its first poll, then does {@code afterTheLast}. */
    private static final class HandingOverSource implements PollingSource {

        private final java.util.function.Consumer<SourceContext> afterTheLast;
        private SourceContext context;
        private boolean handedOver;

        private HandingOverSource(java.util.function.Consumer<SourceContext> afterTheLast) {
            this.afterTheLast = afterTheLast;
        }

        @Override
        public void start(SourceContext context) {
            this.context = context;
        }

        @Override
        public Exchange poll() {
            if (!handedOver) {
                handedOver = true;
                records().forEach(record -> context.accept(context.newExchange(record)));
                afterTheLast.accept(context);
            }
            return null;
        }
    }

    private static FlowNode node(java.util.function.Consumer<ExchangeImpl> onProcess) {
        return new FlowNode() {
            @Override public void process(ExchangeImpl exchange) { onProcess.accept(exchange); }
            @Override public void setFlowName(String flowName) { }
            @Override public void setSourceEndpointResource(String sourceEndpointResource) { }
            @Override public void setProcessorName(String processorName) { }
            @Override public void setNext(FlowNode next) { }
            @Override public boolean hasNext() { return false; }
            @Override public void addExchangePreProcessor(ExchangePreProcessor exchangePreProcessor) { }
            @Override public void addExchangePostProcessor(ExchangePostProcessor exchangePostProcessor) { }
        };
    }

    private static class TestExchangeFactory implements ExchangeFactory {
        @Override
        public String nextExchangeId() {
            return UUID.randomUUID().toString();
        }

        @Override public ExchangeImpl createExchange() { return createExchange(null, null); }
        @Override public ExchangeImpl createExchange(Headers headers) { return createExchange(headers, null); }
        @Override public ExchangeImpl createExchange(Object inputPayload) { return createExchange(null, inputPayload); }
        @Override
        public ExchangeImpl createExchange(Headers headers, Object inputPayload) {
            final ExchangeImpl exchange = new ExchangeImpl(new SimpleMessage(UUID.randomUUID().toString()), headers);
            if (inputPayload != null) {
                exchange.setInputPayload(inputPayload);
            }
            return exchange;
        }
        @Override public ExchangeImpl copyExchange(ExchangeImpl exchange) { throw new UnsupportedOperationException(); }
        @Override public ExchangeImpl nextExchange(ExchangeImpl current) { throw new UnsupportedOperationException(); }
        @Override public ExchangeImpl deriveExchange(ExchangeImpl parent, Object payload) { throw new UnsupportedOperationException(); }
    }
}
