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
 * The headers with which an execution goes on across an external system (issue #245): a sink whose flow declared {@code
 * propagateExecution()} writes them in the message, and a source whose flow declared {@code continueExecution()} begins
 * with them an exchange of that execution, child of the sender, in place of a new execution. A client that is not
 * Pipelite can send them too.
 * <p>
 * Each value is an id: from 1 to 64 characters among the ASCII letters and digits, {@code -} and {@code _}, so a UUID is
 * one. A source continues an execution only when a message has both headers with an id; any other message begins an
 * execution as usual. The names are read ignoring the case.
 */
public final class ExecutionHeaders {

    /** The execution, the same for every exchange that is part of one piece of work. */
    public static final String EXECUTION_ID = "Pipelite-Execution-Id";

    /**
     * The id of the exchange that sends the message, which becomes the parent of the one the receiving flow begins. A
     * client that is not Pipelite gives here an id of its own for what it sends.
     */
    public static final String PARENT_EXCHANGE_ID = "Pipelite-Parent-Exchange-Id";

    private ExecutionHeaders() {
    }
}
