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
package io.pipelite.expression.internal;

import io.pipelite.expression.ExpressionParser;
import org.junit.Assert;
import org.junit.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;

/**
 * {@code !=} is true exactly when {@code ==} is false. It used to compare the scale of two numbers too, so that an
 * integer was both equal to and different from the same literal.
 * <p>
 * An evaluation clears the variables, so each one sets them again.
 */
public class EqualityOperatorsTest {

    private final ExpressionParser parser = new ExpressionParser();

    @Test
    public void givenEqualNumbers_thenTheyAreNotDifferent() {
        assertEqualOperands("Payload", 5, "5");
        assertEqualOperands("Payload", 5L, "5.00");
        assertEqualOperands("Payload", 1.5d, "1.50");
        assertEqualOperands("Payload", new BigDecimal("2.000"), "2");
    }

    @Test
    public void givenDifferentNumbers_thenTheyAreDifferent() {
        assertDifferentOperands("Payload", 5, "6");
        assertDifferentOperands("Payload", new BigDecimal("2.001"), "2");
    }

    @Test
    public void givenEqualValues_thenTheyAreNotDifferent() {
        assertEqualOperands("Payload", "abc", "'abc'");
        assertEqualOperands("Payload", null, "null");
        assertEqualOperands("Payload", Boolean.TRUE, "1 == 1");
        assertEqualOperands("Payload", LocalDate.of(2026, 1, 1), "Payload");
    }

    @Test
    public void givenValuesOfTypesThatCannotBeCompared_thenTheyAreDifferent() {
        assertDifferentOperands("Payload", 5, "'5'");
        assertDifferentOperands("Payload", "5", "5");
        assertDifferentOperands("Payload", Boolean.TRUE, "'true'");
        assertDifferentOperands("Payload", LocalDate.of(2026, 1, 1), "'2026-01-01'");
        assertDifferentOperands("Payload", Arrays.asList(1), "1");
    }

    @Test
    public void givenAValueAndNull_thenTheyAreDifferent() {
        assertDifferentOperands("Payload", null, "5");
        assertDifferentOperands("Payload", 5, "null");
    }

    private void assertEqualOperands(String left, Object payload, String right) {
        Assert.assertTrue(evaluate(left + " == " + right, payload));
        Assert.assertFalse(evaluate(left + " != " + right, payload));
    }

    private void assertDifferentOperands(String left, Object payload, String right) {
        Assert.assertFalse(evaluate(left + " == " + right, payload));
        Assert.assertTrue(evaluate(left + " != " + right, payload));
    }

    private boolean evaluate(String expression, Object payload) {
        parser.putVariable("Payload", payload);
        return parser.evaluateAs(expression, Boolean.class);
    }
}
