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
 * A step of a flow.
 *
 * @param name         the name of the step in its flow
 * @param kind         what it does
 * @param destinations where it can send exchanges, other than the next step; empty for most steps
 * @param awaitedFlows the addresses of the flows a {@link StepKind#BARRIER} waits for; empty for any other step
 * @param continues    whether an exchange can go on to the next step: it cannot after a router or a recipient list.
 *                     A step that continues may still hold or stop an exchange, as a filter or a barrier does
 */
public record StepDescription(String name, StepKind kind, List<Destination> destinations,
                              List<String> awaitedFlows, boolean continues) {

    public StepDescription {
        destinations = List.copyOf(destinations);
        awaitedFlows = List.copyOf(awaitedFlows);
    }

}
