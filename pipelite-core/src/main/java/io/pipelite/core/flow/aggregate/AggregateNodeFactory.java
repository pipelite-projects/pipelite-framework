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
package io.pipelite.core.flow.aggregate;

import io.pipelite.core.definition.builder.aggregate.AggregateSpec;
import io.pipelite.core.flow.internal.FlowNode;
import io.pipelite.core.flow.split.SplitClosure;

import java.util.Optional;

/**
 * The only public entry point for building a node backed by this package's {@code FlowNode} implementation,
 * like {@code SplitNodeFactory} (issue #82): {@code AggregateNode} is package-private.
 */
public final class AggregateNodeFactory {

    private AggregateNodeFactory() {
    }

    public static FlowNode aggregate(AggregateSpec spec) {
        return new AggregateNode(spec);
    }

    /** What {@code node} declares, when it is an aggregate. */
    public static Optional<AggregateSpec> specOf(FlowNode node) {
        return node instanceof AggregateNode aggregate ? Optional.of(aggregate.spec()) : Optional.empty();
    }

    /** The aggregate as the thing that is told when the split it closes had no element; {@code node} must be one. */
    public static SplitClosure closureOf(FlowNode node) {
        if (node instanceof AggregateNode aggregate) {
            return aggregate;
        }
        throw new IllegalArgumentException("not an aggregate: " + node);
    }
}
