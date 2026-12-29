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

import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.definition.SinkConfigurer;
import io.pipelite.dsl.definition.SourceConfigurer;
import io.pipelite.dsl.headers.ContinuesExecution;
import io.pipelite.dsl.headers.HeaderPropagation;
import io.pipelite.dsl.headers.PropagatesExecution;
import io.pipelite.dsl.headers.PropagatesHeaders;
import io.pipelite.spi.channel.ChannelAdapter;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointURL;
import io.pipelite.spi.endpoint.Producer;
import io.pipelite.spi.source.EventSource;
import io.pipelite.spi.source.Source;
import io.pipelite.spi.source.SourceContext;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A test channel adapter, registered as {@code pipe://<name>}: an external system with headers, in memory, which a test
 * can also write to as a client that is not Pipelite would.
 */
public class PipeChannelAdapter implements ChannelAdapter {

    public static final class PipeSourceConfigurer extends SourceConfigurer implements PropagatesHeaders, ContinuesExecution {

        private HeaderPropagation propagation = HeaderPropagation.none();
        private boolean continuation;

        @Override
        public HeaderPropagation headerPropagation() {
            return propagation;
        }

        @Override
        public void setHeaderPropagation(HeaderPropagation propagation) {
            this.propagation = propagation;
        }

        @Override
        public boolean executionContinuation() {
            return continuation;
        }

        @Override
        public void setExecutionContinuation(boolean continuation) {
            this.continuation = continuation;
        }

        @Override
        protected void contributeQueryParameters(Map<String, String> parameters) {
        }
    }

    public static final class PipeSinkConfigurer implements SinkConfigurer, PropagatesHeaders, PropagatesExecution {

        private HeaderPropagation propagation = HeaderPropagation.none();
        private boolean executionPropagation;

        @Override
        public HeaderPropagation headerPropagation() {
            return propagation;
        }

        @Override
        public void setHeaderPropagation(HeaderPropagation propagation) {
            this.propagation = propagation;
        }

        @Override
        public boolean executionPropagation() {
            return executionPropagation;
        }

        @Override
        public void setExecutionPropagation(boolean executionPropagation) {
            this.executionPropagation = executionPropagation;
        }
    }

    private static final Map<String, List<SourceContext>> SOURCES = new ConcurrentHashMap<>();

    static void reset() {
        SOURCES.clear();
    }

    static void send(String name, Object payload, Map<String, String> headers) {
        SOURCES.getOrDefault(name, List.of())
            .forEach(source -> source.accept(source.newExchange(payload, headers)));
    }

    @Override
    public SourceConfigurer newSourceConfigurer() {
        return new PipeSourceConfigurer();
    }

    @Override
    public SinkConfigurer newSinkConfigurer() {
        return new PipeSinkConfigurer();
    }

    @Override
    public Endpoint createEndpoint(String url) {
        final EndpointURL endpointURL = EndpointURL.parse(url);
        final String name = endpointURL.getResource();
        return new Endpoint() {
            @Override
            public EndpointURL getEndpointURL() {
                return endpointURL;
            }

            @Override
            public Source createSource() {
                return new EventSource() {
                    @Override
                    public void start(SourceContext context) {
                        SOURCES.computeIfAbsent(name, ignored -> new CopyOnWriteArrayList<>()).add(context);
                    }

                    @Override
                    public void stop() {
                    }
                };
            }

            @Override
            public Producer createProducer() {
                return new Producer() {
                    @Override
                    public void produce(Exchange exchange) {
                        produce(exchange, Map.of());
                    }

                    @Override
                    public void produce(Exchange exchange, Map<String, String> headers) {
                        send(name, exchange.getInputPayload(), headers);
                    }
                };
            }
        };
    }
}
