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
package io.pipelite.core.flow.process.filter;

import io.pipelite.core.context.impl.DefaultExchangeFactory;
import io.pipelite.core.context.impl.DefaultMessageFactory;
import io.pipelite.dsl.process.ProcessContribution;
import io.pipelite.expression.ExpressionParser;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

public class ExpressionFilterNodeTest {

    private ExpressionParser expressionParser;
    private ExchangeFactory exchangeFactory;

    @Before
    public void setup(){
        expressionParser = new ExpressionParser();
        exchangeFactory = new DefaultExchangeFactory(new DefaultMessageFactory(new DistributedIdentityGeneratorImpl()));
    }

    @Test
    public void givenPayload_whenFilter_thenStopExecution(){

        ExpressionFilterNode onlyDogsFilter = new ExpressionFilterNode("Headers['Animal-Kind'] eq 'Dog'", expressionParser);

        final ExchangeImpl exchange = exchangeFactory.createExchange();
        exchange.putHeader("Animal-Kind", "Cat");

        final ProcessContribution processContribution = Mockito.mock(ProcessContribution.class);
        onlyDogsFilter.process(exchange, processContribution);

        Mockito.verify(processContribution).stopExecution();

    }

    @Test
    public void givenPayload_whenFilter_thenForwardExecution(){

        ExpressionFilterNode onlyDogsFilter = new ExpressionFilterNode("Headers['Animal-Kind'] eq 'Dog'", expressionParser);

        final ExchangeImpl exchange = exchangeFactory.createExchange();
        exchange.putHeader("Animal-Kind", "Dog");

        final ProcessContribution processContribution = Mockito.mock(ProcessContribution.class);
        onlyDogsFilter.process(exchange, processContribution);

        Mockito.verifyNoInteractions(processContribution);

    }

    @Test
    public void givenAPayload_whenFilteredByNotNull_thenForwardExecution(){

        ExpressionFilterNode onlyWithPayload = new ExpressionFilterNode("Payload != null", expressionParser);

        final ProcessContribution processContribution = Mockito.mock(ProcessContribution.class);
        onlyWithPayload.process(exchangeFactory.createExchange("a payload"), processContribution);

        Mockito.verifyNoInteractions(processContribution);

    }

    @Test
    public void givenNoPayload_whenFilteredByNotNull_thenStopExecution(){

        ExpressionFilterNode onlyWithPayload = new ExpressionFilterNode("Payload != null", expressionParser);

        final ProcessContribution processContribution = Mockito.mock(ProcessContribution.class);
        onlyWithPayload.process(exchangeFactory.createExchange(), processContribution);

        Mockito.verify(processContribution).stopExecution();

    }

    @Test
    public void givenAMissingHeader_whenItIsTheWholeExpression_thenTheErrorNamesTheExpression(){

        assertNoBooleanValue("Headers['flag']", exchangeFactory.createExchange());

    }

    @Test
    public void givenABlankHeader_whenItIsTheWholeExpression_thenTheErrorNamesTheExpression(){

        final ExchangeImpl exchange = exchangeFactory.createExchange();
        exchange.putHeader("flag", " ");

        assertNoBooleanValue("Headers['flag']", exchange);

    }

    @Test
    public void givenNoPayload_whenItIsTheWholeExpression_thenTheErrorNamesTheExpression(){

        assertNoBooleanValue("Payload", exchangeFactory.createExchange());

    }

    @Test
    public void givenATextHeader_whenComparedWithText_thenAMissingOneIsFiltered(){

        final ExpressionFilterNode onlyFlagged = new ExpressionFilterNode("Headers['flag'] == 'true'", expressionParser);
        final ProcessContribution processContribution = Mockito.mock(ProcessContribution.class);

        onlyFlagged.process(exchangeFactory.createExchange(), processContribution);

        Mockito.verify(processContribution).stopExecution();

    }

    private void assertNoBooleanValue(String expression, ExchangeImpl exchange){
        final ExpressionFilterNode filter = new ExpressionFilterNode(expression, expressionParser);
        final ProcessContribution processContribution = Mockito.mock(ProcessContribution.class);

        final IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
            () -> filter.process(exchange, processContribution));

        Assert.assertTrue(error.getMessage(), error.getMessage().contains(expression));
        Mockito.verifyNoInteractions(processContribution);
    }
}
