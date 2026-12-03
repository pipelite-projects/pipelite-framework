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
package io.pipelite.core;

import io.pipelite.core.context.ConfigurablePipeliteContext;
import io.pipelite.core.flow.aggregate.AggregateFileRepository;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.dsl.aggregate.TimeoutAction;
import org.awaitility.Awaitility;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Issue #163: a group that is waiting survives a restart, because its state is on Pipelite Home. */
public class PipeliteAggregateRestartIntegrationTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final List<Object> released = Collections.synchronizedList(new ArrayList<>());

    private ConfigurablePipeliteContext newContext() {
        final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        context.setAggregateRepository(new AggregateFileRepository(temporaryFolder.getRoot().toPath().resolve("aggregate")));
        context.registerFlowDefinition(Pipelite.defineFlow("restartable")
            .fromSource("queue://restartable-in")
            .aggregate("batch", a -> a.expect(3).timeout(Duration.ofHours(1)).onTimeout(TimeoutAction.DEAD_LETTER))
            .process("done", (exchange, contribution) -> released.add(exchange.getInputPayload()))
            .build());
        return context;
    }

    @Test
    public void givenTwoOfThreeArrivedBeforeARestart_thenTheThirdAfterItReleasesTheWholeGroup() {
        final ConfigurablePipeliteContext before = newContext();
        before.start();
        before.supplyExchange("queue://restartable-in", before.createExchange("one"));
        before.supplyExchange("queue://restartable-in", before.createExchange("two"));
        // both are parked: give the flow the time to take them
        Awaitility.await().atMost(10, TimeUnit.SECONDS).pollDelay(Duration.ofMillis(500)).until(() -> true);
        before.stop();
        Assert.assertTrue("nothing is released while the group is incomplete", released.isEmpty());

        final ConfigurablePipeliteContext after = newContext();
        after.start();
        try {
            after.supplyExchange("queue://restartable-in", after.createExchange("three"));

            Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !released.isEmpty());
            Assert.assertEquals(3, ((List<?>) released.get(0)).size());
            Assert.assertTrue(((List<?>) released.get(0)).containsAll(List.of("one", "two", "three")));
            Assert.assertEquals(1, released.size());
        } finally {
            after.stop();
        }
    }
}
