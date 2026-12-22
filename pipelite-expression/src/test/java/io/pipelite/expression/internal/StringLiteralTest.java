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

import java.util.Map;

/**
 * A string literal can be anywhere in an expression, and be the whole of it. One at the start used to throw a
 * {@code NullPointerException}, and one followed by an operator was applied to the wrong operands.
 * <p>
 * An evaluation clears the variables, so each one sets them again.
 */
public class StringLiteralTest {

    private final ExpressionParser parser = new ExpressionParser();

    @Test
    public void givenOnlyAStringLiteral_thenItIsItsText() {
        Assert.assertEquals("order", parser.evaluateAsText("'order'"));
        Assert.assertEquals("order", parser.evaluateAsText("  'order'  "));
        Assert.assertEquals("", parser.evaluateAsText("''"));
    }

    @Test
    public void givenOnlyANumber_thenItIsItsValue() {
        Assert.assertEquals(Integer.valueOf(42), parser.evaluateAs("42", Integer.class));
    }

    @Test
    public void givenAStringLiteralOnTheLeft_thenItIsCompared() {
        parser.putVariable("Headers", Map.of("type", "ORDER"));
        Assert.assertTrue(parser.evaluateAs("'ORDER' == Headers['type']", Boolean.class));

        parser.putVariable("Headers", Map.of("type", "ORDER"));
        Assert.assertTrue(parser.evaluateAs("'PAYMENT' != Headers['type']", Boolean.class));
    }

    @Test
    public void givenTwoComparisonsWithStringLiterals_thenEachKeepsItsOwn() {
        parser.putVariable("Headers", Map.of("type", "ORDER", "region", "EU"));
        Assert.assertTrue(parser.evaluateAs("Headers['type'] == 'ORDER' && Headers['region'] == 'EU'", Boolean.class));

        parser.putVariable("Headers", Map.of("type", "ORDER", "region", "EU"));
        Assert.assertFalse(parser.evaluateAs("Headers['type'] == 'ORDER' && Headers['region'] == 'US'", Boolean.class));

        parser.putVariable("Headers", Map.of("type", "ORDER", "region", "EU"));
        Assert.assertTrue(parser.evaluateAs("Headers['type'] == 'PAYMENT' || Headers['region'] == 'EU'", Boolean.class));
    }

    @Test
    public void givenStringLiteralsAsParametersOfAFunction_thenEachIsItsOwn() {
        parser.putVariable("Payload", "abc");
        Assert.assertEquals("yes", parser.evaluateAsText("IF(Payload == 'abc', 'yes', 'no')"));
    }

    @Test
    public void givenAStringLiteralInBrackets_thenItIsCompared() {
        parser.putVariable("Payload", "abc");
        Assert.assertTrue(parser.evaluateAs("(Payload == 'abc') && ('x' == 'x')", Boolean.class));
    }

    @Test
    public void givenAStringLiteralThatIsNotClosed_thenItIsRefusedSayingSo() {
        for (String expression : new String[]{"'order", "'", "Payload == 'order"}) {
            parser.putVariable("Payload", "abc");
            final ExpressionException refused = Assert.assertThrows(expression, ExpressionException.class,
                () -> parser.evaluateAsText(expression));
            Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("not closed"));
        }
    }

}
