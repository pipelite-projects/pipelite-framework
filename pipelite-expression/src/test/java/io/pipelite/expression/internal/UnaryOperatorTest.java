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
import java.util.HashMap;
import java.util.Map;

/**
 * {@code +} and {@code -} can be used as unary operators, as the Expressions page says. They used to be refused with
 * {@code Unknown unary operator}.
 */
public class UnaryOperatorTest {

    private final ExpressionParser parser = new ExpressionParser();

    @Test
    public void givenANegativeNumber_thenItIsEvaluated() {
        assertNumber("-1", "-1");
    }

    @Test
    public void givenAPositiveNumber_thenItIsEvaluated() {
        assertNumber("1", "+1");
    }

    @Test
    public void givenANegativeRightOperand_thenItIsNegated() {
        assertNumber("-6", "3 * -2");
        assertNumber("-6", "3*-2");
        assertNumber("4", "3 - -1");
        assertNumber("2", "3 + -1");
    }

    @Test
    public void givenRepeatedUnaryOperators_thenEachOneApplies() {
        assertNumber("1", "- -1");
        assertNumber("1", "--1");
        assertNumber("-1", "+-1");
        assertNumber("4", "3 - - -(-1)");
    }

    @Test
    public void givenAUnaryOperatorBeforeAGroupOrAFunction_thenItAppliesToTheResult() {
        assertNumber("-3", "-(1 + 2)");
        assertNumber("-2", "-SQRT(4)");
        assertNumber("-12", "-(5*3+(+10-13))");
        assertNumber("-2.75", "-2+3/4*-1");
    }

    @Test
    public void givenAPower_thenTheUnaryOperatorBindsFirst() {
        assertNumber("9", "-3^2");
        assertNumber("0.5", "4^-0.5");
    }

    @Test
    public void givenANumericHeader_thenItCanBeNegated() {
        parser.putVariable("Headers", headers(5));

        assertNumber("-5", "-Headers['x']");
    }

    @Test
    public void givenATextHeaderHoldingANumber_thenItCanBeNegated() {
        parser.putVariable("Headers", headers("5"));

        assertNumber("-5", "-Headers['x']");
    }

    @Test
    public void givenANegativeNumberInAComparison_thenItIsCompared() {
        parser.putVariable("Payload", 0);
        Assert.assertTrue(parser.evaluateAs("Payload > -1", Boolean.class));

        parser.putVariable("Payload", -2);
        Assert.assertFalse(parser.evaluateAs("Payload > -1", Boolean.class));
    }

    @Test
    public void givenANegativeNumberInACondition_thenTheConditionCanBeUsedByIf() {
        parser.putVariable("Payload", 0);

        Assert.assertEquals("a", parser.evaluateAsText("IF(Payload > -1, 'a', 'b')"));
    }

    @Test
    public void givenANegativeVariable_whenNegated_thenPositive() {
        parser.putVariable("Payload", -2);

        assertNumber("2", "-Payload");
    }

    @Test
    public void givenAnOperatorThatIsNotUnary_whenUsedAsUnary_thenItIsNamedInTheError() {
        final ExpressionException exception = Assert.assertThrows(ExpressionException.class,
                () -> parser.evaluateAsText("12 + * 18"));

        Assert.assertEquals("Unknown unary operator '*' at position 6", exception.getMessage());
    }

    @Test
    public void givenAUnaryOperatorWithoutOperand_thenItDoesNotApplyToTheParameterBefore() {
        for (String expression : new String[] { "IF(1 > 0, -, 2)", "ROUND(1.5, -)", "2 * -" }) {
            final ExpressionException exception = Assert.assertThrows(expression, ExpressionException.class,
                    () -> parser.evaluateAsText(expression));

            Assert.assertTrue(exception.getMessage(), exception.getMessage().startsWith("Missing parameter(s)"));
        }
    }

    private void assertNumber(String expected, String expression) {
        final BigDecimal actual = parser.evaluateAs(expression, BigDecimal.class);

        Assert.assertEquals(expression + " is " + actual, 0, new BigDecimal(expected).compareTo(actual));
    }

    private static Map<String, Object> headers(Object value) {
        final Map<String, Object> headers = new HashMap<>();
        headers.put("x", value);
        return headers;
    }
}
