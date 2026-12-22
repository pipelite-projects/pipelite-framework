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
package io.pipelite.core.exchange.internal;

import io.pipelite.core.context.impl.DefaultExchangeFactory;
import io.pipelite.core.context.impl.DefaultMessageFactory;
import io.pipelite.core.context.internal.IOKeys;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

public class LineageTest {

    private final ExchangeFactory factory =
        new DefaultExchangeFactory(new DefaultMessageFactory(new DistributedIdentityGeneratorImpl()));

    @Test
    public void anExchangeGivenAgainForARetryKeepsItsIds_andTheMarkIsSpent() {
        final ExchangeImpl exchange = factory.createExchange("payload");
        final Lineage had = new Lineage("execution", "exchange", "parent", List.of(), List.of());
        had.applyTo(exchange);
        exchange.setProperty(IOKeys.CONTINUED_EXCHANGE_PROPERTY_NAME, Boolean.TRUE);

        final ExchangeImpl taken = Lineage.enter(exchange, factory::nextExchangeId);

        Assert.assertSame(exchange, taken);
        Assert.assertEquals(had, Lineage.of(taken));
        Assert.assertNull(taken.getProperty(IOKeys.CONTINUED_EXCHANGE_PROPERTY_NAME, Boolean.class));
    }

    @Test
    public void anExchangeFromAnotherFlowGoesOnAsACopy_whoseIdsTheSenderDoesNotSee() {
        final ExchangeImpl exchange = factory.createExchange("payload");
        final Lineage sender = new Lineage("execution", exchange.getInput().getId(), null, List.of("other"), List.of("another"));
        sender.applyTo(exchange);

        final ExchangeImpl taken = Lineage.enter(exchange, () -> "new-id");

        Assert.assertEquals(sender, Lineage.of(exchange));
        Assert.assertEquals(new Lineage("execution", "new-id", sender.exchangeId(), List.of("other"), List.of()),
            Lineage.of(taken));
    }

}
