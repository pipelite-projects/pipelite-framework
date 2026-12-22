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
import io.pipelite.expression.support.conversion.exception.CannotConvertValueException;
import org.junit.Assert;
import org.junit.Test;

import java.math.BigDecimal;

/**
 * {@code NOT}, {@code &&} and {@code ||} read an operand as {@code IF} reads its condition.
 * <p>
 * An evaluation clears the variables, so each one sets them again.
 */
public class BooleanOperandsTest {

    private final ExpressionParser parser = new ExpressionParser();

    @Test
    public void givenATextOperandOfNot_thenItIsReadAsABoolean() {
        Assert.assertTrue(evaluate("NOT('false')"));
        Assert.assertFalse(evaluate("NOT('true')"));
        Assert.assertTrue(evaluateWithPayload("NOT(Payload)", "off"));
    }

    @Test
    public void givenANumberOperandOfNot_thenOnlyZeroIsFalse() {
        Assert.assertTrue(evaluate("NOT(0)"));
        Assert.assertFalse(evaluate("NOT(1)"));
        Assert.assertTrue(evaluate("NOT(1 - 1)"));
        Assert.assertTrue(evaluateWithPayload("NOT(Payload)", 0L));
        Assert.assertTrue(evaluateWithPayload("NOT(Payload)", new BigDecimal("0.000")));
        Assert.assertFalse(evaluateWithPayload("NOT(Payload)", 0.1d));
    }

    @Test
    public void givenANumberOperandOfAnd_thenOnlyZeroIsFalse() {
        Assert.assertTrue(evaluate("1 && 2 > 1"));
        Assert.assertFalse(evaluate("0 && 2 > 1"));
        Assert.assertTrue(evaluateWithPayload("2 > 1 && Payload", 7));
        Assert.assertFalse(evaluateWithPayload("2 > 1 && Payload", 0.0d));
    }

    @Test
    public void givenANumberOperandOfOr_thenOnlyZeroIsFalse() {
        Assert.assertTrue(evaluate("5 || 1 > 2"));
        Assert.assertFalse(evaluate("0 || 1 > 2"));
        Assert.assertTrue(evaluateWithPayload("1 > 2 || Payload", -1L));
        Assert.assertFalse(evaluateWithPayload("1 > 2 || Payload", 0));
    }

    @Test
    public void givenABlankTextOperand_thenItIsRefusedAsNull() {
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluate("NOT('')"));
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluate("'' && 2 > 1"));
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluateWithPayload("2 > 1 || Payload", " "));
    }

    @Test
    public void givenANullOperand_thenItIsRefused() {
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluate("NOT(null)"));
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluate("null && 2 > 1"));
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluate("2 > 1 || null"));
    }

    @Test
    public void givenAnOperandThatIsNotABoolean_thenItIsRefused() {
        Assert.assertThrows(CannotConvertValueException.class, () -> evaluate("NOT('maybe')"));
        Assert.assertThrows(CannotConvertValueException.class,
                () -> evaluateWithPayload("NOT(Payload)", new Object()));
        Assert.assertThrows(CannotConvertValueException.class,
                () -> evaluateWithPayload("2 > 1 && Payload", new Object()));
    }

    @Test
    public void givenABlankText_whenConvertedToAnotherType_thenThereIsNoValue() {
        Assert.assertNull(parser.evaluateAs("' '", Boolean.class));
    }

    @Test
    public void givenAParameterOfAnotherType_thenAMathFunctionGetsItConverted() {
        Assert.assertEquals(0, new BigDecimal("3").compareTo(number("SQRT('9')", null)));
        Assert.assertEquals(0, new BigDecimal("3").compareTo(number("SQRT(Payload)", 9)));
        Assert.assertEquals(0, new BigDecimal("1.5").compareTo(number("ROUND(Payload)", 1.5d)));
    }

    private boolean evaluate(String expression) {
        return parser.evaluateAs(expression, Boolean.class);
    }

    private boolean evaluateWithPayload(String expression, Object payload) {
        parser.putVariable("Payload", payload);
        return evaluate(expression);
    }

    private BigDecimal number(String expression, Object payload) {
        parser.putVariable("Payload", payload);
        return parser.evaluateAs(expression, BigDecimal.class);
    }
}
