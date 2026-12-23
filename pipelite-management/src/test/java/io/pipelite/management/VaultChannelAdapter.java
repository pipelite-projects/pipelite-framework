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
import io.pipelite.dsl.headers.HeaderPropagation;
import io.pipelite.dsl.headers.PropagatesHeaders;
import io.pipelite.spi.channel.ChannelAdapter;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointOption;
import io.pipelite.spi.endpoint.EndpointURL;
import io.pipelite.spi.endpoint.Producer;

import java.util.List;
import io.pipelite.spi.endpoint.EndpointStatus;
import io.pipelite.spi.endpoint.StatusReporting;

/**
 * A test channel adapter, registered as {@code vault://}: its sink has headers to propagate, a setting that can be
 * shown and one that cannot.
 */
public class VaultChannelAdapter implements ChannelAdapter {

    public static final class VaultSinkConfigurer implements SinkConfigurer, PropagatesHeaders {

        private HeaderPropagation propagation = HeaderPropagation.none();

        @Override
        public HeaderPropagation headerPropagation() {
            return propagation;
        }

        @Override
        public void setHeaderPropagation(HeaderPropagation propagation) {
            this.propagation = propagation;
        }
    }

    /** A producer that says whether it works: up once it has sent something. */
    private static final class VaultProducer implements Producer, StatusReporting {

        private volatile EndpointStatus status = EndpointStatus.unknown();

        @Override
        public void produce(Exchange exchange) {
            status = status.asUp();
        }

        @Override
        public EndpointStatus getStatus() {
            return status;
        }
    }

    @Override
    public SinkConfigurer newSinkConfigurer() {
        return new VaultSinkConfigurer();
    }

    @Override
    public Endpoint createEndpoint(String url) {
        final EndpointURL endpointURL = EndpointURL.parse(url);
        return new Endpoint() {
            @Override
            public EndpointURL getEndpointURL() {
                return endpointURL;
            }

            @Override
            public Producer createProducer() {
                return new VaultProducer();
            }

            @Override
            public List<EndpointOption> describeSinkOptions() {
                return List.of(EndpointOption.of("region", "north"), EndpointOption.secret("password"));
            }
        };
    }
}
