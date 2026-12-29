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
package io.pipelite.core.context;

import io.pipelite.dsl.definition.EndpointDefinition;
import io.pipelite.spi.endpoint.Endpoint;

public interface EndpointFactory {

    Endpoint createEndpoint(EndpointDefinition endpointDefinition);

    /**
     * The key the source declared to identify the requests it receives (issue #40), if it did: not a simple value, so
     * it does not travel in the URL of the endpoint.
     */
    default java.util.Optional<io.pipelite.dsl.correlation.Correlation> idempotencyKeyOf(Endpoint endpoint) {
        return java.util.Optional.empty();
    }

    /**
     * Which headers cross the border at this endpoint (issue #171): those of what a source receives that go on the exchange,
     * those of the exchange that a sink hands to the other system. What the flow declared with {@code propagateHeaders(...)}
     * on the configurer of the endpoint, none by default. Not a simple value, so it does not travel in the URL of the endpoint.
     */
    default io.pipelite.dsl.headers.HeaderPropagation headerPropagationOf(Endpoint endpoint) {
        return io.pipelite.dsl.headers.HeaderPropagation.none();
    }

    /**
     * {@link #headerPropagationOf}, empty for an endpoint that has no headers to propagate.
     */
    default java.util.Optional<io.pipelite.dsl.headers.HeaderPropagation> supportedHeaderPropagationOf(Endpoint endpoint) {
        return java.util.Optional.empty();
    }

    /**
     * Whether the flow declared {@code continueExecution()} on the source of the endpoint (issue #245), empty for an
     * endpoint whose source cannot.
     */
    default java.util.Optional<Boolean> executionContinuationOf(Endpoint endpoint) {
        return java.util.Optional.empty();
    }

    /**
     * Whether the flow declared {@code propagateExecution()} on the sink of the endpoint (issue #245), empty for an
     * endpoint whose sink cannot.
     */
    default java.util.Optional<Boolean> executionPropagationOf(Endpoint endpoint) {
        return java.util.Optional.empty();
    }

}
