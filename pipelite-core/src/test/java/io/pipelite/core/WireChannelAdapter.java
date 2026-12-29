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
 * A test channel adapter, registered as {@code wire://<topic>} in {@code META-INF/pipelite.factories}: an external system
 * with headers, in memory. Every source of a topic receives every message of it, as consumer groups do, and a test can
 * send a message as a client that is not Pipelite would, or deliver one again.
 */
public class WireChannelAdapter implements ChannelAdapter {

    public static final class WireSourceConfigurer extends SourceConfigurer implements PropagatesHeaders, ContinuesExecution {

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

    public static final class WireSinkConfigurer implements SinkConfigurer, PropagatesHeaders, PropagatesExecution {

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

    record Message(String topic, Object payload, Map<String, String> headers) {
    }

    static final List<Message> SENT = new CopyOnWriteArrayList<>();
    private static final Map<String, List<SourceContext>> SUBSCRIBERS = new ConcurrentHashMap<>();

    static void reset() {
        SENT.clear();
        SUBSCRIBERS.clear();
    }

    /** Delivers a message to every source of its topic; also how one is delivered again. */
    static void deliver(Message message) {
        SUBSCRIBERS.getOrDefault(message.topic(), List.of())
            .forEach(source -> source.accept(source.newExchange(message.payload(), message.headers())));
    }

    static void send(String topic, Object payload, Map<String, String> headers) {
        final Message message = new Message(topic, payload, Map.copyOf(headers));
        SENT.add(message);
        deliver(message);
    }

    @Override
    public SourceConfigurer newSourceConfigurer() {
        return new WireSourceConfigurer();
    }

    @Override
    public SinkConfigurer newSinkConfigurer() {
        return new WireSinkConfigurer();
    }

    @Override
    public Endpoint createEndpoint(String url) {
        final EndpointURL endpointURL = EndpointURL.parse(url);
        final String topic = endpointURL.getResource();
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
                        SUBSCRIBERS.computeIfAbsent(topic, ignored -> new CopyOnWriteArrayList<>()).add(context);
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
                        send(topic, exchange.getInputPayload(), headers);
                    }
                };
            }
        };
    }
}
