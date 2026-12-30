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
package io.pipelite.core.consumer.internal;

import io.pipelite.core.context.impl.DefaultExchangeFactory;
import io.pipelite.core.context.impl.DefaultMessageFactory;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.flow.internal.AbstractFlowNode;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointURL;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** How many exchanges the queue of a flow has been given (issue #257). */
public class EventDrivenConsumerReceivedExchangesTest {

    private static final class CountingNode extends AbstractFlowNode {

        final AtomicInteger processed = new AtomicInteger();

        @Override
        public void process(ExchangeImpl exchange) {
            processed.incrementAndGet();
        }
    }

    private final ExchangeFactory exchangeFactory =
        new DefaultExchangeFactory(new DefaultMessageFactory(new DistributedIdentityGeneratorImpl()));
    private final CountingNode node = new CountingNode();
    private EventDrivenConsumerService subject;
    private ExecutorService pool;

    private EventDrivenConsumerService build(String url, int queueSize) {
        final Endpoint endpoint = (Endpoint) () -> EndpointURL.parse(url);
        subject = new EventDrivenConsumerService(new EventDrivenConsumer(endpoint, queueSize));
        subject.setFlowName("ship-order");
        subject.setProcessorName("ship-order-source");
        subject.setExchangeFactory(exchangeFactory);
        pool = Executors.newFixedThreadPool(8);
        subject.setSourceWorkerPool(pool);
        subject.setNext(node);
        return subject;
    }

    private void start(String url) {
        build(url, 20).start();
    }

    @After
    public void tearDown() {
        if (subject != null) {
            subject.stop();
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @Test
    public void everyExchangeGivenIsCounted_alsoWhenItIsTakenAtOnce() {
        start("start-endpoint");
        Assert.assertEquals(0, subject.receivedExchanges());

        for (int i = 1; i <= 3; i++) {
            final int expected = i;
            subject.consume(exchangeFactory.createExchange("order-" + i));
            Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> node.processed.get() == expected);

            Assert.assertEquals(0, subject.queuedExchanges());
            Assert.assertEquals(expected, subject.receivedExchanges());
        }
    }

    @Test
    public void thePoisonPillOfTheShutdownIsNotCounted() {
        start("start-endpoint");
        subject.consume(exchangeFactory.createExchange("order"));
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> node.processed.get() == 1);

        subject.stop();

        Assert.assertEquals(1, subject.receivedExchanges());
    }

    @Test
    public void thePoisonPillsOfAFlowWithSeveralDispatchersAreNotCounted() {
        start("start-endpoint?concurrency=8");

        subject.stop();

        Assert.assertEquals(0, subject.receivedExchanges());
    }

    @Test
    public void theRestOfARunIsNotCounted() {
        start("start-endpoint");
        final AtomicInteger completed = new AtomicInteger();

        subject.resumeAt(node, exchangeFactory.createExchange("resumed"), completed::incrementAndGet);
        subject.dispatchToNode(node, exchangeFactory.createExchange("retried"), completed::incrementAndGet);
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> completed.get() == 2);

        Assert.assertEquals(0, subject.receivedExchanges());
    }

    @Test
    public void anExchangeThatStartsARunOfItsOwnIsCounted() {
        start("start-endpoint");
        final AtomicInteger completed = new AtomicInteger();

        subject.startRunAt(node, exchangeFactory.createExchange("resubmitted"), completed::incrementAndGet);
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> completed.get() == 1);

        Assert.assertEquals(1, subject.receivedExchanges());
    }

    @Test
    public void anExchangeThatFailsToBeQueuedIsCounted() {
        start("start-endpoint");

        // what cannot be serialized cannot be written to the inbox
        Assert.assertThrows(RuntimeException.class,
            () -> subject.process(exchangeFactory.createExchange(new Object())));

        Assert.assertEquals(0, subject.queuedExchanges());
        Assert.assertEquals(1, subject.receivedExchanges());
    }

    @Test
    public void anExchangeWhoseSenderIsMadeToWaitIsCounted() throws Exception {
        // not started: nothing takes from the queue
        build("start-endpoint", 1);
        subject.consume(exchangeFactory.createExchange("queued"));
        final Thread sender = new Thread(() -> subject.consume(exchangeFactory.createExchange("held")));
        sender.start();

        try {
            Awaitility.await().atMost(10, TimeUnit.SECONDS)
                .until(() -> subject.isBackPressured() && subject.receivedExchanges() == 2);
            Assert.assertEquals(1, subject.queuedExchanges());
        } finally {
            sender.interrupt();
            sender.join(10_000);
        }
        // and stays counted when the sender gives up
        Assert.assertEquals(2, subject.receivedExchanges());
    }
}
