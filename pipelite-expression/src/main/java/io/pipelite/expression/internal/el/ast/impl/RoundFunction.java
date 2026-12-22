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

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;

import io.pipelite.expression.internal.el.ast.MathFunction;
import io.pipelite.common.support.Preconditions;

/**
 * {@code ROUND(x)} rounds to the precision of the {@link MathContext}; {@code ROUND(x, precision)} keeps
 * {@code precision} decimal places. Both use the rounding mode of the {@link MathContext}.
 */
public class RoundFunction extends MathFunction {

    public RoundFunction(String name, MathContext mathContext) {
        super(name, -1, mathContext);
    }

    @Override
    public Object doEvaluation(List<Object> parameters) {
        Preconditions.notNull(parameters.get(0), "First argument may not be null");
        BigDecimal toRound = (BigDecimal) parameters.get(0);
        if (parameters.size() == 1) {
            return toRound.round(mathContext);
        }
        Preconditions.notNull(parameters.get(1), "Precision of ROUND may not be null");
        int precision = ((BigDecimal) parameters.get(1)).intValue();
        // Not rounded to the MathContext too, which would take back decimal places from a large number
        BigDecimal rounded = toRound.setScale(precision, mathContext.getRoundingMode());
        // A negative precision rounds to tens, hundreds and so on: 1200, not 1.2E+3
        return rounded.scale() < 0 ? rounded.setScale(0) : rounded;
    }

}
