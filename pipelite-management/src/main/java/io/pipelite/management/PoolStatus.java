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
 * How busy a thread pool is.
 *
 * @param name          what the pool is for
 * @param maxSize       the threads it can have
 * @param activeThreads the ones that are running something now
 * @param queued        the work waiting for a thread
 * @param rejected      the work the pool has refused since the context was created
 */
public record PoolStatus(String name, int maxSize, int activeThreads, int queued, long rejected) {
}
