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

import java.util.List;

/**
 * The shape of a flow: where it reads from, what it does, and where it sends exchanges. The addresses are
 * {@code protocol://resource}, without the parameters and the user info of the URL, which can hold credentials: two
 * flows are linked when a destination of one is the source of the other.
 *
 * @param flowName          the name of the flow
 * @param source            the address the flow reads from, placeholders resolved
 * @param steps             the steps, in the order an exchange goes through them
 * @param sink              the address of the sink, placeholders resolved, or {@code null} if the flow has none
 * @param errorDestinations where the failures can be sent to: the target of the error channel, also when it is used
 *                          after the retries are over. The built-in dead letter queue is not an address
 */
public record FlowTopology(String flowName, String source, List<StepDescription> steps, String sink,
                           List<Destination> errorDestinations) {

    public FlowTopology {
        steps = List.copyOf(steps);
        errorDestinations = List.copyOf(errorDestinations);
    }

}
