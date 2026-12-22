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
package io.pipelite.core.flow.execution.deadletter;

/**
 * The framework's built-in, ready-to-use dead letter queue (issue #93) - pluggable, like {@code
 * FlowExecutionDumpRepository}/{@code DurableInboxDeadLetterWriter}, via {@code
 * ConfigurablePipeliteContext#setDeadLetterQueueRepository(...)}, with {@link
 * FileDeadLetterQueueRepository} as the only implementation shipped so far. A repository that can also be read implements
 * {@link BrowsableDeadLetterQueueRepository}; this is the one method every repository must have.
 */
public interface DeadLetterQueueRepository {

    void save(DeadLetteredExchange entry);

}
