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
 * {@code IF(cond, a, b)} is {@code a} when the condition is true, otherwise {@code b}. It used to answer {@code a} for
 * {@code false} and for a numeric zero.
 * <p>
 * An evaluation clears the variables, so each one sets them again.
 */
public class IfFunctionTest {

    private final ExpressionParser parser = new ExpressionParser();

    @Test
    public void givenAFalseComparison_thenTheSecondBranch() {
        Assert.assertEquals("b", evaluate("IF(1 > 2, 'a', 'b')"));
    }

    @Test
    public void givenATrueComparison_thenTheFirstBranch() {
        Assert.assertEquals("a", evaluate("IF(2 > 1, 'a', 'b')"));
    }

    @Test
    public void givenANegatedFalseComparison_thenTheFirstBranch() {
        Assert.assertEquals("a", evaluate("IF(NOT(1 > 2), 'a', 'b')"));
    }

    @Test
    public void givenANegatedTrueComparison_thenTheSecondBranch() {
        Assert.assertEquals("b", evaluate("IF(NOT(2 > 1), 'a', 'b')"));
    }

    @Test
    public void givenALiteralZero_thenTheSecondBranch() {
        Assert.assertEquals("b", evaluate("IF(0, 'a', 'b')"));
        Assert.assertEquals("b", evaluate("IF(0.00, 'a', 'b')"));
    }

    @Test
    public void givenAZeroResult_thenTheSecondBranch() {
        Assert.assertEquals("b", evaluate("IF(1 - 1, 'a', 'b')"));
    }

    @Test
    public void givenANonZeroNumber_thenTheFirstBranch() {
        Assert.assertEquals("a", evaluate("IF(1, 'a', 'b')"));
        Assert.assertEquals("a", evaluate("IF(0.5, 'a', 'b')"));
        Assert.assertEquals("a", evaluate("IF(0 - 1, 'a', 'b')"));
    }

    @Test
    public void givenAZeroOfAnyNumberType_thenTheSecondBranch() {
        Assert.assertEquals("b", evaluateWithPayload(0));
        Assert.assertEquals("b", evaluateWithPayload(0L));
        Assert.assertEquals("b", evaluateWithPayload(0.0d));
        Assert.assertEquals("b", evaluateWithPayload(new BigDecimal("0.000")));
    }

    @Test
    public void givenANonZeroOfAnyNumberType_thenTheFirstBranch() {
        Assert.assertEquals("a", evaluateWithPayload(7));
        Assert.assertEquals("a", evaluateWithPayload(-7L));
        Assert.assertEquals("a", evaluateWithPayload(0.1d));
        Assert.assertEquals("a", evaluateWithPayload(new BigDecimal("1E-400")));
    }

    @Test
    public void givenABooleanVariable_thenItDecidesTheBranch() {
        Assert.assertEquals("a", evaluateWithPayload(Boolean.TRUE));
        Assert.assertEquals("b", evaluateWithPayload(Boolean.FALSE));
    }

    @Test
    public void givenATextCondition_thenItIsReadAsABoolean() {
        Assert.assertEquals("a", evaluateWithPayload("true"));
        Assert.assertEquals("b", evaluateWithPayload("false"));
        Assert.assertEquals("b", evaluate("IF('false', 'a', 'b')"));
    }

    @Test
    public void givenATextThatIsNotABoolean_thenItIsRefused() {
        Assert.assertThrows(CannotConvertValueException.class, () -> evaluateWithPayload("maybe"));
    }

    @Test
    public void givenAConditionOfAnotherType_thenItIsRefused() {
        Assert.assertThrows(CannotConvertValueException.class, () -> evaluateWithPayload(new Object()));
    }

    @Test
    public void givenANullCondition_thenItIsRefused() {
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluate("IF(null, 'a', 'b')"));
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluateWithPayload(null));
    }

    @Test
    public void givenABlankTextCondition_thenItIsRefusedAsNull() {
        Assert.assertThrows(IllegalArgumentException.class, () -> evaluateWithPayload(" "));
    }

    private String evaluate(String expression) {
        return parser.evaluateAsText(expression);
    }

    private String evaluateWithPayload(Object payload) {
        parser.putVariable("Payload", payload);
        return evaluate("IF(Payload, 'a', 'b')");
    }
}
