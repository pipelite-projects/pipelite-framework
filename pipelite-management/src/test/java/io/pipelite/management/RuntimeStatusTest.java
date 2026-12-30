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
package io.pipelite.management;

import io.pipelite.common.support.serialization.ObjectToByteArrayConverter;
import io.pipelite.core.Pipelite;
import io.pipelite.core.context.ConfigurablePipeliteContext;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.dsl.definition.SourceConcurrencyConfigurer;
import io.pipelite.spi.endpoint.EndpointStatus;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class RuntimeStatusTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    private final CountDownLatch release = new CountDownLatch(1);

    private SegmentedLogDurableInboxProvider inboxProvider;

    @Before
    public void setup() throws Exception {
        inboxProvider = new SegmentedLogDurableInboxProvider(folder.newFolder("inbox").toPath(),
            new DistributedIdentityGeneratorImpl());
        context.setDurableInboxProvider(inboxProvider);
        context.setMaxSourceWorkerPoolSize(3);
    }

    @After
    public void tearDown() {
        release.countDown();
        context.stop();
    }

    @Test
    public void theWorkersAndTheQueuesShowThatAFlowDoesNotKeepUp() throws Exception {
        context.registerFlowDefinition(Pipelite.defineFlow("fast")
            .fromSource("queue://fast", (SourceConcurrencyConfigurer c) -> c.concurrency(2))
            .process("wait", (exchange, contribution) -> await())
            .build());
        context.registerFlowDefinition(Pipelite.defineFlow("slow")
            .fromSource("queue://slow")
            .process("wait", (exchange, contribution) -> await())
            .build());
        Assert.assertEquals(List.of(), subject.getFlowQueueStatuses());
        context.start();
        Assert.assertEquals(List.of(
            new FlowQueueStatus("fast", 0, 20, false),
            new FlowQueueStatus("slow", 0, 20, false)), subject.getFlowQueueStatuses());

        context.supplyExchange("queue://fast", context.createExchange("a"));
        context.supplyExchange("queue://fast", context.createExchange("b"));
        final Thread sender = new Thread(() -> {
            for (int i = 0; i < 30; i++) {
                context.supplyExchange("queue://slow", context.createExchange("order-" + i));
            }
        });
        sender.start();

        // one is being processed, 20 wait and the sender of one more is held: it has arrived too
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> subject.getPoolStatuses().get(0).activeThreads() == 2
                && subject.getFlowQueueStatuses().get(1).backPressured()
                && subject.getFlowQueueStatuses().get(1).received() == 22);
        Assert.assertEquals(new PoolStatus("source-workers", 3, 2, 0, 0), subject.getPoolStatuses().get(0));
        Assert.assertEquals(new FlowQueueStatus("slow", 20, 20, true, 22), subject.getFlowQueueStatuses().get(1));
        // taken at once by the workers: nothing waits, and yet they are there
        Assert.assertEquals(new FlowQueueStatus("fast", 0, 20, false, 2), subject.getFlowQueueStatuses().get(0));

        release.countDown();
        sender.join(10_000);
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> subject.getFlowQueueStatuses().get(1)
                .equals(new FlowQueueStatus("slow", 0, 20, false, 30)));
    }

    @Test
    public void whatIsTakenBackFromTheInboxAfterARestartIsCounted() {
        inboxProvider.forFlow("orders").enqueue(
            new ObjectToByteArrayConverter().convert(context.createExchange("pending")), Map.of());
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("nothing", (exchange, contribution) -> { })
            .build());

        context.start();

        Assert.assertEquals(1, subject.getFlowQueueStatuses().get(0).received());
    }

    @Test
    public void theRecordStillBuildsWithoutTheCount() {
        Assert.assertEquals(new FlowQueueStatus("orders", 1, 20, false, 0), new FlowQueueStatus("orders", 1, 20, false));
    }

    @Test
    public void theEndpointsWhoseAdapterSaysItHaveAStatus() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .toSink("vault://records?password=secret")
            .build());
        context.registerFlowDefinition(Pipelite.defineFlow("ticks")
            .fromSource("time://ticks?period=1&timeUnit=HOURS")
            .process("nothing", (exchange, contribution) -> { })
            .build());
        context.start();

        // the queue and the time source say nothing
        final List<FlowEndpointStatus> statuses = subject.getEndpointStatuses();
        Assert.assertEquals(1, statuses.size());
        final FlowEndpointStatus records = statuses.get(0);
        Assert.assertEquals("orders", records.flowName());
        Assert.assertEquals(EndpointRole.SINK, records.role());
        Assert.assertEquals("vault://records", records.url());
        Assert.assertEquals(EndpointStatus.State.UNKNOWN, records.status().state());

        context.supplyExchange("queue://orders", context.createExchange("order-1"));

        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> subject.getEndpointStatuses().get(0).status().state() == EndpointStatus.State.UP);
    }

    private void await() {
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

}
