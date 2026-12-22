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

import java.util.List;
import java.util.Optional;

/**
 * A dead letter queue that can also be read and emptied (issue #199), for the management tools of
 * {@code pipelite-management}. Optional: a repository that only keeps the entries implements
 * {@link DeadLetterQueueRepository}. All of these are called while flows are writing new entries.
 */
public interface BrowsableDeadLetterQueueRepository extends DeadLetterQueueRepository {

    /**
     * The entries the filter admits, newest first, skipping {@code offset} of them and giving at most {@code limit}.
     * The exchange data of an entry is not needed here and can be left out.
     */
    List<DeadLetteredExchange> find(DeadLetterFilter filter, int offset, int limit);

    /** How many entries the filter admits. */
    long count(DeadLetterFilter filter);

    /** The entry with that id, exchange data included. The id comes from outside: it may be anything. */
    Optional<DeadLetteredExchange> findById(String id);

    /** Removes the entry with that id; {@code false} if there is none. The id comes from outside: it may be anything. */
    boolean remove(String id);

}
