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
 * A capability of a {@code SourceConfigurer}: the endpoint it configures has headers (an HTTP request, a Kafka record), so
 * the flow can ask to go on with the execution of whoever sent the message, read from {@link ExecutionHeaders}: {@code
 * (KafkaSourceConfigurer c) -> c.continueExecution()}. Off unless declared, since an id that comes from outside is only to
 * be trusted if the flow says so.
 * <p>
 * The ids are not headers of the exchange: the flow does not name them in {@code propagateHeaders(...)}, and {@code
 * h.all()} leaves them out.
 * <p>
 * Like {@link PropagatesHeaders}, the implementing class keeps the value in a field of its own and exposes it through the
 * two accessors, which are not meant to be called from user code. What the user calls is {@link #continueExecution}.
 */
public interface ContinuesExecution {

    /** Whether {@link #continueExecution} was called. For the framework. */
    boolean executionContinuation();

    /** Keeps what {@link #continueExecution} declared. For {@link #continueExecution} only: not meant to be called from user code. */
    void setExecutionContinuation(boolean continuation);

    /** A message that says which execution it is part of goes on with it, as a child of the exchange that sent it. */
    default void continueExecution() {
        setExecutionContinuation(true);
    }
}
