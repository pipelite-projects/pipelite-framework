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
package io.pipelite.dsl.headers;

/**
 * A capability of a {@code SinkConfigurer}: the endpoint it configures has headers (the headers of a Kafka record), so the
 * flow can ask to write in the message which execution it is part of, in {@link ExecutionHeaders}: {@code
 * (KafkaSinkConfigurer c) -> c.propagateExecution()}. Off unless declared.
 * <p>
 * The two headers are written whatever {@code propagateHeaders(...)} chooses, in place of headers of the exchange with the
 * same names.
 * <p>
 * Like {@link PropagatesHeaders}, the implementing class keeps the value in a field of its own and exposes it through the
 * two accessors, which are not meant to be called from user code. What the user calls is {@link #propagateExecution}.
 */
public interface PropagatesExecution {

    /** Whether {@link #propagateExecution} was called. For the framework. */
    boolean executionPropagation();

    /** Keeps what {@link #propagateExecution} declared. For {@link #propagateExecution} only: not meant to be called from user code. */
    void setExecutionPropagation(boolean propagation);

    /** The message says which execution it is part of and which exchange sent it. */
    default void propagateExecution() {
        setExecutionPropagation(true);
    }
}
