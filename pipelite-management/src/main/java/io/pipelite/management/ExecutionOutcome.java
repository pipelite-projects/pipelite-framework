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

/** How the run of a flow on an exchange ended. */
public enum ExecutionOutcome {

    COMPLETED,
    /** A step stopped it: a filter, or a processor that says so. */
    FILTERED,
    /**
     * A step failed and the exchange was handed to the retry channel. The next attempt is another run with the same
     * ids; when there is none left, an end says {@link #DEAD_LETTERED} or {@link #FAILED}.
     */
    RETRYING,
    /** It went to a dead letter queue or channel. */
    DEAD_LETTERED,
    /** A step failed and nothing took the exchange further. */
    FAILED,
    /** It waits at a barrier; it goes on with another run, with the same ids. */
    WAITING,
    /** An aggregate took it into a group; what the group releases is another exchange, with runs of its own. */
    AGGREGATED

}
