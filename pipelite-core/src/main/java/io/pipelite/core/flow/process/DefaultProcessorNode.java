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
package io.pipelite.core.flow.process;

import io.pipelite.core.context.internal.DescribesConfiguration;
import io.pipelite.dsl.process.Processor;

import java.util.Map;

/**
 * Package-private since #82: construct via {@link ProcessorNodeFactory#wrap(Processor)}.
 */
class DefaultProcessorNode extends AbstractProcessorNode implements DescribesConfiguration {

    private final Processor processor;

    DefaultProcessorNode(Processor delegate) {
        super(delegate);
        this.processor = delegate;
    }

    /** The settings of the step are the ones of what it runs: a filter has its expression. */
    @Override
    public Map<String, String> describeConfiguration() {
        return processor instanceof DescribesConfiguration describing ? describing.describeConfiguration() : Map.of();
    }

}
