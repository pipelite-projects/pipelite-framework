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
package io.pipelite.expression.internal.el.ast.impl;

import io.pipelite.expression.internal.el.ast.AbstractLazyFunction;
import io.pipelite.expression.internal.el.ast.BooleanOperand;
import io.pipelite.expression.internal.el.ast.LazyObject;
import io.pipelite.expression.internal.el.ast.LazyParams;
import io.pipelite.expression.internal.el.ast.Type;
import io.pipelite.common.support.Preconditions;

/**
 * {@code IF(cond, a, b)}. The condition is read as {@link BooleanOperand} does; a {@code null} or blank condition is
 * refused.
 */
public class IfFunction extends AbstractLazyFunction {

    public IfFunction(String name) {
        super(name, Type.ANY, Type.ANY, 3);
    }

    @Override
    public LazyObject lazyEval(LazyParams lazyParams) {
        LazyObject parameter = lazyParams.get(0);
        Preconditions.notNull(parameter, "At least one parameter is required");
        Boolean condition = BooleanOperand.of(parameter.eval(), conversionService);
        Preconditions.notNull(condition, "Condition of IF is required");
        return condition ? lazyParams.get(1) : lazyParams.get(2);
    }

}
