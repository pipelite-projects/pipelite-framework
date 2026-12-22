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

/**
 * {@code ROUND(x, precision)} keeps {@code precision} decimal places. It used to drop the rounded value and answer
 * {@code x}.
 * <p>
 * An evaluation clears the variables, so each one sets them again.
 */
public class RoundFunctionTest {

    private final ExpressionParser parser = new ExpressionParser();

    @Test
    public void givenAPrecision_thenThatManyDecimalPlaces() {
        assertRounded("1.23", "ROUND(1.23456, 2)");
        assertRounded("1.2346", "ROUND(1.23456, 4)");
        assertRounded("1", "ROUND(1.23456, 0)");
        assertRounded("-1.24", "ROUND(-1.2351, 2)");
    }

    @Test
    public void givenAHalf_thenItIsRoundedToTheEvenNeighbour() {
        assertRounded("2", "ROUND(2.5, 0)");
        assertRounded("4", "ROUND(3.5, 0)");
        assertRounded("0.12", "ROUND(0.125, 2)");
    }

    @Test
    public void givenMoreDigitsThanTheMathContext_thenTheDecimalPlacesAreKept() {
        parser.putVariable("Payload", new BigDecimal("123456.789"));

        assertRounded("123456.79", "ROUND(Payload, 2)");
    }

    @Test
    public void givenANegativePrecision_thenItRoundsToTensWithoutExponent() {
        Assert.assertEquals("1200", parser.evaluateAsText("ROUND(1234, -2)"));
    }

    @Test
    public void givenAPrecisionFromAVariable_thenItIsConverted() {
        parser.putVariable("Payload", "2");

        assertRounded("1.23", "ROUND(1.23456, Payload)");
    }

    @Test
    public void givenANullPrecision_thenItIsRefused() {
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluate("ROUND(1.23456, null)"));
    }

    @Test
    public void givenNoPrecision_thenTheValueIsRoundedToTheMathContext() {
        assertRounded("1.23456", "ROUND(1.23456)");
        assertRounded("1.234568", "ROUND(1.23456789)");
    }

    private void assertRounded(String expected, String expression) {
        final BigDecimal result = evaluate(expression);
        Assert.assertEquals(expression + " is " + result, 0, new BigDecimal(expected).compareTo(result));
    }

    private BigDecimal evaluate(String expression) {
        return parser.evaluateAs(expression, BigDecimal.class);
    }
}
