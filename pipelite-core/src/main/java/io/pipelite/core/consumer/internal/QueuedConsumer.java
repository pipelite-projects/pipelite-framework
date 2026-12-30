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
package io.pipelite.core.consumer.internal;

/** A consumer with a queue of its own, for what reads how full it is. */
public interface QueuedConsumer {

    /** The exchanges waiting to be processed. */
    int queuedExchanges();

    /** How many can wait before whoever sends to the consumer is made to wait. */
    int queueCapacity();

    /** Whether whoever sends to the consumer is being made to wait. */
    boolean isBackPressured();

    /**
     * The exchanges the queue has been given since the application started, whether they still wait or not: the
     * difference between two reads is what came in between them. It only grows, and starts from zero again with the
     * application, so a smaller value than before means a restart.
     * <p>
     * An exchange is counted when it is handed to the consumer, before it is in the queue. So it counts also while back
     * pressure holds its sender, and also when it then fails to be queued (its write to the durable inbox fails, or
     * the sender is interrupted while it waits).
     * <p>
     * What is counted:
     * <ul>
     * <li>what a source or a {@code queue://} sender hands over;</li>
     * <li>what recovery takes back from the durable inbox after a restart;</li>
     * <li>a resubmission from the dead letter queue, which is a new run;</li>
     * <li>an exchange that is given again, each time: by the retry channel when it cannot resume it at the step that
     * failed, or by a source that delivers it twice.</li>
     * </ul>
     * <p>
     * What is not counted:
     * <ul>
     * <li>the rest of a run of an exchange already counted: a retry at the step that failed, what goes on after a
     * barrier, the result of an aggregate;</li>
     * <li>the signal that stops the threads of the flow at shutdown;</li>
     * <li>what a polling source returns from {@code poll()}, which runs without going into the queue (the
     * {@code time://} source); what it hands over with {@code accept} is counted.</li>
     * </ul>
     */
    long receivedExchanges();

}
