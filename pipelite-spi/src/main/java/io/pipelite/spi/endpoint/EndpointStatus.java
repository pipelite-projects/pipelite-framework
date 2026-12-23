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
package io.pipelite.spi.endpoint;

import java.time.Instant;
import java.util.Objects;

/**
 * Whether an endpoint is working, as its adapter sees it.
 *
 * @param state     {@code UNKNOWN} until the adapter has had a way to tell
 * @param since     when it entered this state
 * @param lastError the last thing that went wrong, kept also once the endpoint works again; {@code null} when nothing did
 */
public record EndpointStatus(State state, Instant since, String lastError) {

    public enum State {
        UNKNOWN, UP, DOWN
    }

    public EndpointStatus {
        Objects.requireNonNull(state, "state is required and cannot be null");
        Objects.requireNonNull(since, "since is required and cannot be null");
    }

    /** The status of an endpoint nothing is known about yet. */
    public static EndpointStatus unknown() {
        return new EndpointStatus(State.UNKNOWN, Instant.now(), null);
    }

    /** This status once the endpoint has worked. {@code since} is kept if it was already up. */
    public EndpointStatus asUp() {
        return state == State.UP ? this : new EndpointStatus(State.UP, Instant.now(), lastError);
    }

    /** This status once the endpoint has not worked. {@code since} is kept if it was already down. */
    public EndpointStatus asDown(String error) {
        return new EndpointStatus(State.DOWN, state == State.DOWN ? since : Instant.now(), error);
    }

}
