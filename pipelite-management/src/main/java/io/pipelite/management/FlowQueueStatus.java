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

/**
 * How full the queue of a flow is, and how much it has been given.
 *
 * @param flowName      the flow
 * @param queued        the exchanges waiting to be processed
 * @param capacity      how many can wait before whoever sends to the flow is made to wait; {@code queued} can be
 *                      more, when a polled source handed over several records at once
 * @param backPressured whether senders are being made to wait now
 * @param received      the exchanges the queue has been given since the application started, waiting or already taken:
 *                      the difference between two reads is what came in between them, and a smaller value than before
 *                      means a restart. It counts an exchange as soon as it is handed over, also while its sender is
 *                      made to wait and also when it then fails to be queued; what recovery takes back after a restart;
 *                      a resubmission from the dead letter queue; and an exchange each time it is given again. It does
 *                      not count the rest of a run (a retry at the step that failed, what goes on after a barrier, the
 *                      result of an aggregate), the signal that stops the flow at shutdown, nor what a polling source
 *                      returns from {@code poll()} without going into the queue (the {@code time://} source)
 */
public record FlowQueueStatus(String flowName, int queued, int capacity, boolean backPressured, long received) {

    /** A status with nothing received. */
    public FlowQueueStatus(String flowName, int queued, int capacity, boolean backPressured) {
        this(flowName, queued, capacity, backPressured, 0);
    }
}
