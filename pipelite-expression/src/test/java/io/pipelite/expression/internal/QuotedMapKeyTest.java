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

import java.util.HashMap;
import java.util.Map;

import org.junit.Assert;
import org.junit.Test;

import io.pipelite.expression.ExpressionParser;
import io.pipelite.expression.internal.el.Token;
import io.pipelite.expression.internal.el.TokenType;
import io.pipelite.expression.internal.el.Tokenizer;

/**
 * A quoted map key is taken as it is written, up to the quote that closes it.
 */
public class QuotedMapKeyTest extends ExpressionTestSupport {

    private final ExpressionParser parser = new ExpressionParser();

    @Test
    public void givenAKeyWithADotOrASpace_thenItsValueIsRead() {
        for (String key : new String[]{"content.type", "order id", " padded ", "a,b", "a+b", "a:b/c", "say \"hi\""}) {
            assertReads(key, "Headers['" + key + "'] == 'value'");
        }
    }

    @Test
    public void givenAKeyWithBrackets_thenTheyArePartOfTheKey() {
        for (String key : new String[]{"a(b)", "a[0]", "a)", "a]", "(a"}) {
            assertReads(key, "Headers['" + key + "'] == 'value'");
            assertReads(key, "(Headers['" + key + "']) == 'value'");
        }
    }

    @Test
    public void givenADoubleQuotedKey_thenItCanHoldASingleQuote() {
        assertReads("content.type", "Headers[\"content.type\"] == 'value'");
        assertReads("it's", "Headers[\"it's\"] == 'value'");
    }

    @Test
    public void givenNestedQuotedKeys_thenEachIsRead() {
        parser.putVariable("Headers", Map.of("a.b", Map.of("c d", "value")));
        Assert.assertTrue(parser.evaluateAs("Headers['a.b']['c d'] == 'value'", Boolean.class));
    }

    @Test
    public void givenAKeyTheMapDoesNotHold_thenItIsNull() {
        parser.putVariable("Headers", new HashMap<>());
        Assert.assertTrue(parser.evaluateAs("Headers['content.type'] == null", Boolean.class));
    }

    @Test
    public void givenAKeyWithASpace_thenItIsOneToken() {
        final Tokenizer tokenizer = newTokenizer("Headers['order id'] == 1");
        final Token token = tokenizer.next();

        Assert.assertTrue(token.sameTypeOf(TokenType.BEAN_PATH_EXPRESSION));
        Assert.assertEquals("Headers['order id']", token.getSurface());
        Assert.assertTrue(tokenizer.next().sameTypeOf(TokenType.OPERATOR));
    }

    @Test
    public void givenAKeyThatIsNotClosed_thenItIsRefusedSayingSo() {
        parser.putVariable("Headers", new HashMap<>());
        final ExpressionException refused = Assert.assertThrows(ExpressionException.class,
            () -> parser.evaluateAsText("Headers['order"));
        Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("not closed"));
    }

    private void assertReads(String key, String expression) {
        parser.putVariable("Headers", Map.of(key, "value"));
        Assert.assertTrue(expression, parser.evaluateAs(expression, Boolean.class));
    }

}
