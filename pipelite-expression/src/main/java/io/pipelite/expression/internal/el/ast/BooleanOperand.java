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
package io.pipelite.expression.internal.el.ast;

import java.math.BigDecimal;

import io.pipelite.expression.support.conversion.ConversionService;
import io.pipelite.expression.support.conversion.exception.CannotConvertValueException;

/**
 * How {@code IF}, {@code NOT}, {@code &&} and {@code ||} read a value as a boolean. A number is true when it is not
 * zero; any other value is converted by the {@link ConversionService}, which reads a text such as {@code 'false'}.
 */
public final class BooleanOperand {

    private BooleanOperand() {
    }

    /**
     * @return the value as a boolean, or {@code null} when there is no value: {@code null} or a blank text
     * @throws CannotConvertValueException if the value cannot be read as a boolean
     */
    public static Boolean of(Object value, ConversionService conversionService) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        // Not equals(ZERO), which takes the scale into account: the literal 0 is 0.0
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).signum() != 0;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0;
        }
        if (conversionService.canConvert(value.getClass(), Boolean.class)) {
            return conversionService.convert(value, Boolean.class);
        }
        throw new CannotConvertValueException(
                String.format("Cannot convert from %s to %s", value.getClass(), Boolean.class));
    }

}
