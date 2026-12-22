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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Assert;
import org.junit.Test;

import io.pipelite.expression.ExpressionParser;
import io.pipelite.expression.internal.el.Token;
import io.pipelite.expression.internal.el.TokenType;
import io.pipelite.expression.internal.el.Tokenizer;

/**
 * A bean path ends at the closing bracket of the group or function call that encloses it, while the brackets it opens
 * itself stay part of it.
 */
public class BeanPathInBracketsTest extends ExpressionTestSupport {

    private final ExpressionParser parser = new ExpressionParser();

    @Test
    public void givenAPathAsTheLastParameterOfAFunction_thenTheBracketClosesTheCall() {
        parser.putVariable("Headers", Map.of("amount", new BigDecimal("7")));
        Assert.assertEquals(new BigDecimal("7"), parser.evaluateAs("ROUND(Headers['amount'])", BigDecimal.class));

        parser.putVariable("Headers", Map.of("urgent", Boolean.FALSE));
        Assert.assertTrue(parser.evaluateAs("NOT(Headers['urgent'])", Boolean.class));
    }

    @Test
    public void givenAPathInAGroup_thenTheBracketClosesTheGroup() {
        parser.putVariable("Headers", Map.of("type", "ORDER"));
        Assert.assertTrue(parser.evaluateAs("(Headers['type']) == 'ORDER'", Boolean.class));

        parser.putVariable("Headers", Map.of("type", "ORDER"));
        Assert.assertTrue(parser.evaluateAs("'ORDER' == ((Headers['type']))", Boolean.class));
    }

    @Test
    public void givenConditionsEndingWithAPath_thenEachIsEvaluated() {
        parser.putVariable("Headers", Map.of("type", "ORDER", "region", "EU", "home", "EU"));
        Assert.assertTrue(parser.evaluateAs(
                "('ORDER' == Headers['type']) && (Headers['region'] == Headers['home'])", Boolean.class));
    }

    @Test
    public void givenAPathWithItsOwnBrackets_thenTheyStayPartOfIt() {
        parser.putVariable("foos", List.of(new Foo(new Bar("bar00")), new Foo(new Bar("bar01"))));
        Assert.assertTrue(parser.evaluateAs("(foos(1).bar.value) == 'bar01'", Boolean.class));

        parser.putVariable("prices", List.of(new BigDecimal("3"), new BigDecimal("5")));
        Assert.assertEquals(new BigDecimal("5"), parser.evaluateAs("ROUND(prices(1))", BigDecimal.class));

        parser.putVariable("codes", new String[]{"A", "B"});
        Assert.assertTrue(parser.evaluateAs("(codes[1]) == 'B'", Boolean.class));
    }

    @Test
    public void givenAPathInBrackets_thenTheClosingBracketIsItsOwnToken() {
        for (String path : new String[]{"Headers['x']", "foos(1).bar", "foos['a'].bars(0)", "codes[0]", "order.total"}) {
            final List<Token> tokens = new ArrayList<>();
            final Tokenizer tokenizer = newTokenizer("(" + path + ")");
            tokenizer.forEachRemaining(tokens::add);

            Assert.assertEquals(path, 3, tokens.size());
            Assert.assertTrue(path, tokens.get(1).sameTypeOf(TokenType.BEAN_PATH_EXPRESSION));
            Assert.assertEquals(path, tokens.get(1).getSurface());
            Assert.assertTrue(path, tokens.get(2).sameTypeOf(TokenType.CLOSED_BRAKET));
        }
    }

    @Test
    public void givenAClosingBracketThatNothingOpens_thenItIsRefused() {
        parser.putVariable("Headers", Map.of("type", "ORDER"));
        final ExpressionException refused = Assert.assertThrows(ExpressionException.class,
            () -> parser.evaluateAsText("Headers['type'])"));
        Assert.assertEquals("Mismatched parentheses", refused.getMessage());
    }

}
