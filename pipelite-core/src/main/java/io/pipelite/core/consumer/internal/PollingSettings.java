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

import io.pipelite.spi.endpoint.EndpointProperties;
import io.pipelite.spi.endpoint.PollingProperties;

import java.util.concurrent.TimeUnit;

/** The schedule a polling source is run with: what its URL says, and the defaults for the rest. */
public record PollingSettings(long initialDelay, long period, TimeUnit timeUnit, int batchSize) {

    public static PollingSettings of(EndpointProperties properties) {
        return new PollingSettings(
            properties.getAsLongOrDefault(PollingProperties.INITIAL_DELAY, 0L),
            properties.getAsLongOrDefault(PollingProperties.PERIOD, 1000L),
            TimeUnit.valueOf(properties.getOrDefault(PollingProperties.TIME_UNIT, TimeUnit.MILLISECONDS.name())),
            properties.getAsIntegerOrDefault(PollingProperties.BATCH_SIZE, 1));
    }

}
