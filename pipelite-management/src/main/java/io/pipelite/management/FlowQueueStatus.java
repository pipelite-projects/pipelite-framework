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
 * How full the queue of a flow is.
 *
 * @param flowName      the flow
 * @param queued        the exchanges waiting to be processed
 * @param capacity      how many can wait before whoever sends to the flow is made to wait; {@code queued} can be
 *                      more, when a polled source handed over several records at once
 * @param backPressured whether senders are being made to wait now
 */
public record FlowQueueStatus(String flowName, int queued, int capacity, boolean backPressured) {
}
