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
package io.pipelite.core.flow.process;

import io.pipelite.dsl.process.ProcessContribution;
import io.pipelite.dsl.process.Processor;
import io.pipelite.core.flow.internal.AbstractFlowNode;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import io.pipelite.core.exchange.internal.ExchangeFactoryAware;
import io.pipelite.core.flow.internal.FlowNode;
import io.pipelite.core.flow.internal.ExchangePostProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Objects;
import io.pipelite.core.execution.internal.ExecutionRun;
import io.pipelite.core.execution.internal.RunOutcome;

public abstract class AbstractProcessorNode extends AbstractFlowNode implements FlowNode, ExchangeFactoryAware {

    private final Logger sysLogger = LoggerFactory.getLogger(getClass());

    private final Processor delegate;

    private ExchangeFactory exchangeFactory;

    public AbstractProcessorNode(Processor delegate) {
        Objects.requireNonNull(delegate, "delegate is required and cannot be null");
        this.delegate = delegate;
    }

    @Override
    public void process(ExchangeImpl exchange) {

        final ProcessContribution contribution = new ProcessContributionImpl();

        try {
            preProcessExchange(exchange);
            delegate.process(exchange, contribution);
            postProcessExchange(exchange);
            if (contribution.isExecutionStopped()) {
                ExecutionRun.outcome(RunOutcome.FILTERED);
            }
            if(tag != null && sysLogger.isTraceEnabled()){
                sysLogger.trace("{} - Exchange successfully processed", tag);
            }
        }catch(RuntimeException exception) {
            if(sysLogger.isErrorEnabled()){
                sysLogger.error("An underlying error occurred processing message", exception);
            }
            handleFailure(exception, exchange);
            return;
        }

        if(next != null && !contribution.isExecutionStopped()){
            final ExchangeImpl nextExchange = exchangeFactory.nextExchange(exchange);
            next.process(nextExchange);
        }
    }

    @Override
    public void setExchangeFactory(ExchangeFactory exchangeFactory) {
        this.exchangeFactory = exchangeFactory;
    }

}
