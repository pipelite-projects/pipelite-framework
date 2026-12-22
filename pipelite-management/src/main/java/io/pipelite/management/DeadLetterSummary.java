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

import java.time.Instant;

/**
 * What a list says of an entry of the dead letter queue.
 *
 * @param id               what the entry is read and removed by
 * @param creationTime     when the exchange went to the queue
 * @param flowName         the flow it failed in
 * @param source           the resource that flow reads from, if it was recorded
 * @param failedProcessor  the step it failed in, or {@code null} if it failed before any
 * @param exceptionType    the class name of the exception
 * @param exceptionMessage its message
 */
public record DeadLetterSummary(String id, Instant creationTime, String flowName, String source,
                                String failedProcessor, String exceptionType, String exceptionMessage) {
}
