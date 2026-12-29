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
package io.pipelite.core.context.impl;

import io.pipelite.channels.kafka.KafkaChannelAdapter;
import io.pipelite.channels.kafka.KafkaSinkConfigurer;
import io.pipelite.channels.kafka.KafkaSourceConfigurer;
import io.pipelite.components.http.HttpChannelAdapter;
import io.pipelite.components.http.HttpSourceConfigurer;
import io.pipelite.core.Pipelite;
import io.pipelite.core.config.NoOpEndpointURLPropertyResolver;
import io.pipelite.core.context.ChannelAdapterManager;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.spi.endpoint.Endpoint;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.Optional;

/**
 * Issue #245: what the settings of the endpoints with headers declare about the execution reaches the framework. Like
 * {@code DefaultEndpointFactorySourceConfigurerTest}, it uses the real adapters and does no I/O.
 */
public class DefaultEndpointFactoryExecutionContinuationTest {

    private DefaultEndpointFactory endpointFactory;

    @Before
    public void setup() {
        final ChannelAdapterManager channelAdapterManager = new DefaultChannelAdapterManager(
            new DefaultExchangeFactory(new DefaultMessageFactory(new DistributedIdentityGeneratorImpl())));
        channelAdapterManager.registerChannelAdapter("kafka", new KafkaChannelAdapter());
        channelAdapterManager.registerChannelAdapter("http", new HttpChannelAdapter());
        endpointFactory = new DefaultEndpointFactory(channelAdapterManager, new NoOpEndpointURLPropertyResolver());
    }

    @Test
    public void aKafkaSourceAndSinkDeclareIt() {
        final FlowDefinition flow = Pipelite.defineFlow("orders")
            .fromSource("kafka://orders", (KafkaSourceConfigurer c) -> {
                c.groupId("billing");
                c.continueExecution();
            })
            .toSink("kafka://invoices", (KafkaSinkConfigurer c) -> c.propagateExecution())
            .build();

        final Endpoint source = endpointFactory.createEndpoint(flow.sourceDefinition());
        final Endpoint sink = endpointFactory.createEndpoint(flow.endpointDefinition());

        Assert.assertEquals(Optional.of(true), endpointFactory.executionContinuationOf(source));
        Assert.assertEquals(Optional.empty(), endpointFactory.executionPropagationOf(source));
        Assert.assertEquals(Optional.of(true), endpointFactory.executionPropagationOf(sink));
        Assert.assertEquals(Optional.empty(), endpointFactory.executionContinuationOf(sink));
    }

    @Test
    public void itIsOffUnlessDeclared() {
        final FlowDefinition flow = Pipelite.defineFlow("orders")
            .fromSource("http://orders", (HttpSourceConfigurer c) -> c.method("POST"))
            .toSink("kafka://invoices")
            .build();

        final Endpoint source = endpointFactory.createEndpoint(flow.sourceDefinition());
        final Endpoint sink = endpointFactory.createEndpoint(flow.endpointDefinition());

        Assert.assertEquals(Optional.of(false), endpointFactory.executionContinuationOf(source));
        Assert.assertEquals(Optional.of(false), endpointFactory.executionPropagationOf(sink));
    }
}
