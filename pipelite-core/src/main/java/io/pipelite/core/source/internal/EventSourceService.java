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

import io.pipelite.dsl.Exchange;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.core.consumer.internal.EventDrivenConsumer;
import io.pipelite.core.consumer.internal.EventDrivenConsumerService;
import io.pipelite.core.consumer.internal.HeaderPropagationAware;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.HeaderSelection;
import io.pipelite.spi.source.EventSource;
import io.pipelite.spi.source.SourceContext;

import java.util.Map;
import java.util.concurrent.ThreadFactory;

/** The consumer of a flow fed by an {@link EventSource}: it starts the source once the machinery is running. */
final class EventSourceService extends EventDrivenConsumerService implements HeaderPropagationAware {

    private final EventSource source;
    private String flowName;
    private volatile HeaderSelection headerSelection = HeaderSelection.none();
    private volatile Context current;
    private volatile boolean suspended;

    EventSourceService(EventSource source, Endpoint endpoint, String role) {
        super(new EventDrivenConsumer(endpoint), role);
        this.source = source;
    }

    @Override
    public void setFlowName(String flowName) {
        this.flowName = flowName;
        super.setFlowName(flowName);
    }

    @Override
    public void setHeaderSelection(HeaderSelection headerSelection) {
        this.headerSelection = headerSelection;
    }

    @Override
    public void doStart() {
        super.doStart();
        startSource();
    }

    @Override
    public void doStop() {
        if (!suspended) {
            stopSource();
        }
        super.doStop();
    }

    @Override
    public void suspendSource() {
        suspended = true;
        stopSource();
    }

    @Override
    public void resumeSource() {
        startSource();
        suspended = false;
    }

    private void startSource() {
        final Context context = new Context();
        current = context;
        source.start(context);
    }

    private void stopSource() {
        final Context context = current;
        if (context != null) {
            context.stopping = true;
        }
        try {
            source.stop();
        } finally {
            // what the source was handing over while it stopped has been taken: from now on nothing is
            if (context != null) {
                context.stopped = true;
            }
        }
    }

    /** One for each time the source is started: what is left of an earlier start cannot hand anything over. */
    private final class Context implements SourceContext {

        private volatile boolean stopping;
        private volatile boolean stopped;

        @Override
        public String flowName() {
            return flowName;
        }

        @Override
        public Exchange newExchange(Object payload, Map<String, String> transportHeaders) {
            final ExchangeImpl exchange = exchangeFactory.createExchange(payload);
            headerSelection.receive(transportHeaders, exchange);
            return exchange;
        }

        @Override
        public void accept(Exchange exchange) {
            if (stopped) {
                throw new IllegalStateException("Flow '" + flowName + "' is stopped");
            }
            process(SourceExchanges.asExchangeImpl(exchange));
        }

        @Override
        public ThreadFactory threadFactory() {
            return threadFactory;
        }

        @Override
        public boolean isRunning() {
            return !stopping && isRunAllowed();
        }
    }
}
