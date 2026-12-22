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

import io.pipelite.core.Pipelite;
import io.pipelite.core.context.ConfigurablePipeliteContext;
import io.pipelite.core.context.PipeliteContext;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.dsl.definition.FlowDefinition;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public class PipeliteManagementTest {

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void givenNoRegisteredFlow_thenTheListIsEmpty() {
        Assert.assertTrue(subject.getFlowDefinitions().isEmpty());
    }

    @Test
    public void givenRegisteredFlows_thenTheyAreListedInRegistrationOrder() {
        final FlowDefinition second = flow("b-flow", "queue://b");
        final FlowDefinition first = flow("a-flow", "queue://a");
        final FlowDefinition third = flow("c-flow", "queue://c");

        context.registerFlowDefinition(second);
        context.registerFlowDefinition(first);
        context.registerFlowDefinition(third);

        Assert.assertEquals(List.of(second, first, third), new ArrayList<>(subject.getFlowDefinitions()));
    }

    @Test
    public void theListCannotBeChanged() {
        final FlowDefinition registered = flow("a-flow", "queue://a");
        context.registerFlowDefinition(registered);
        final Collection<FlowDefinition> definitions = subject.getFlowDefinitions();

        Assert.assertThrows(UnsupportedOperationException.class, () -> definitions.add(flow("b-flow", "queue://b")));
        Assert.assertThrows(UnsupportedOperationException.class, () -> definitions.remove(registered));
        Assert.assertThrows(UnsupportedOperationException.class, definitions::clear);
        Assert.assertTrue(context.isRegistered("a-flow"));
    }

    @Test
    public void aListAlreadyTaken_doesNotChangeWhenAnotherFlowIsRegistered() {
        final FlowDefinition first = flow("a-flow", "queue://a");
        context.registerFlowDefinition(first);
        final Collection<FlowDefinition> definitions = subject.getFlowDefinitions();

        context.registerFlowDefinition(flow("b-flow", "queue://b"));

        Assert.assertEquals(List.of(first), new ArrayList<>(definitions));
        Assert.assertEquals(2, subject.getFlowDefinitions().size());
    }

    @Test
    public void givenARetryableFlow_whenStarted_thenTheRetryChannelIsNotListed() {
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        final FlowDefinition retryable = Pipelite.defineFlow("retryable-flow")
            .fromSource("queue://orders")
            .withRetry(retry -> retry.maxAttempts(3).onErrorChannel(err -> err.toDLQ()))
            .build();
        final FlowDefinition plain = flow("plain-flow", "queue://plain");
        context.registerFlowDefinition(retryable);
        context.registerFlowDefinition(plain);

        context.start();

        Assert.assertEquals(List.of(retryable, plain), new ArrayList<>(subject.getFlowDefinitions()));
    }

    @Test
    public void givenNoContext_thenItIsRefused() {
        Assert.assertThrows(IllegalArgumentException.class, () -> PipeliteManagement.of(null));
    }

    @Test
    public void givenAContextThatIsNotOfTheFramework_thenItIsRefused() {
        final PipeliteContext foreign = Mockito.mock(PipeliteContext.class);

        Assert.assertThrows(IllegalArgumentException.class, () -> PipeliteManagement.of(foreign));
    }

    private static FlowDefinition flow(String name, String sourceUrl) {
        return Pipelite.defineFlow(name)
            .fromSource(sourceUrl)
            .toSink("slf4j://main-logger")
            .build();
    }

}
