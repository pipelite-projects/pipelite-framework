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

import io.pipelite.core.context.internal.IOKeys;
import io.pipelite.core.exchange.internal.ExchangeImpl;

import java.io.Serializable;

/**
 * Travels with the run of a resubmitted dead letter, on every exchange made from the one resubmitted, and says whether
 * the flow threw one of them away: a flow without error handling does, and the entry must then stay (issue #233).
 */
public final class ResubmissionMarker implements Serializable {

    private static final long serialVersionUID = 1L;

    private transient volatile boolean discarded;

    /** The flow gave up on {@code exchange} and nothing took it further. */
    public static void discarded(ExchangeImpl exchange) {
        final ResubmissionMarker marker =
            exchange.getProperty(IOKeys.RESUBMISSION_PROPERTY_NAME, ResubmissionMarker.class);
        if (marker != null) {
            marker.discarded = true;
        }
    }

    boolean isDiscarded() {
        return discarded;
    }

}
