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

import io.pipelite.spi.channel.ChannelAdapter;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointURL;
import io.pipelite.spi.source.EventSource;
import io.pipelite.spi.source.Source;
import io.pipelite.spi.source.SourceContext;

/** A test channel adapter, registered as {@code bell://}: an event source that a test rings by hand. */
public class BellChannelAdapter implements ChannelAdapter {

    static final class Bell implements EventSource {

        private volatile SourceContext context;
        volatile int starts;
        volatile int stops;

        @Override
        public void start(SourceContext context) {
            this.context = context;
            starts++;
        }

        @Override
        public void stop() {
            stops++;
        }

        void ring(String payload) {
            context.accept(context.newExchange(payload));
        }
    }

    /** The source of the flow created last. */
    static volatile Bell bell;

    @Override
    public Endpoint createEndpoint(String url) {
        final EndpointURL endpointURL = EndpointURL.parse(url);
        return new Endpoint() {
            @Override
            public EndpointURL getEndpointURL() {
                return endpointURL;
            }

            @Override
            public Source createSource() {
                bell = new Bell();
                return bell;
            }
        };
    }
}
