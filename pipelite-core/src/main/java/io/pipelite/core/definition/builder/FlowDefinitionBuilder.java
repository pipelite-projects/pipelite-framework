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
package io.pipelite.core.definition.builder;

import io.pipelite.core.definition.internal.*;
import io.pipelite.common.support.Preconditions;
import io.pipelite.core.context.internal.DestinationURLs;
import io.pipelite.core.context.internal.SourceURLs;
import io.pipelite.core.definition.builder.error.ErrorChannelBuilder;
import io.pipelite.core.definition.builder.retry.RetryBuilder;
import io.pipelite.core.definition.builder.internal.Builder;
import io.pipelite.core.definition.builder.route.RouteDefinitionBuilder;
import io.pipelite.core.definition.builder.aggregate.AggregateSpecBuilder;
import io.pipelite.core.definition.builder.barrier.BarrierSpecBuilder;
import io.pipelite.core.flow.aggregate.AggregateNodeFactory;
import io.pipelite.dsl.aggregate.AggregateConfigurator;
import io.pipelite.core.flow.barrier.BarrierNodeFactory;
import io.pipelite.dsl.barrier.BarrierConfigurator;
import io.pipelite.core.flow.DeadLetterChannelExceptionHandler;
import io.pipelite.core.flow.GlobalDefaultExceptionHandler;
import io.pipelite.core.flow.RetryChannelExceptionHandler;
import io.pipelite.core.flow.execution.FlowExecutionDump;
import io.pipelite.core.flow.execution.deadletter.DeadLetterQueueExceptionHandler;
import io.pipelite.core.flow.expression.TextExpressionEvaluator;
import io.pipelite.core.flow.process.ProcessorNodeFactory;
import io.pipelite.core.flow.process.filter.ExpressionFilterNodeFactory;
import io.pipelite.core.flow.process.transform.PayloadTransformerNodeFactory;
import io.pipelite.core.flow.route.ExpressionConditionEvaluator;
import io.pipelite.core.flow.route.RouteNodeFactory;
import io.pipelite.core.flow.split.SplitNodeFactory;
import io.pipelite.dsl.definition.*;
import io.pipelite.dsl.definition.builder.*;
import io.pipelite.dsl.process.PayloadTransformer;
import io.pipelite.dsl.process.Processor;
import io.pipelite.dsl.route.ConditionEvaluator;
import io.pipelite.dsl.route.RecipientList;
import io.pipelite.dsl.route.RoutingTable;
import io.pipelite.expression.ExpressionParser;
import io.pipelite.dsl.process.ExceptionHandler;
import io.pipelite.core.flow.internal.FlowNode;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

public class FlowDefinitionBuilder implements FlowOperations {

    private final Builder<FlowDefinitionImpl> builder;

    // The splits that no aggregate has closed yet, the nearest last (issue #163).
    private final java.util.Deque<FlowNode> openSplits = new java.util.ArrayDeque<>();

    private final ExpressionParser expressionParser;
    private final ConditionEvaluator conditionEvaluator;
    private final TextExpressionEvaluator textExpressionEvaluator;

    // Accumulated by withRetry(...)/withErrorChannel(...)/withExceptionHandler(...) - the DSL's
    // three mutually-exclusive entry points (issue #91) - composed into a single ExceptionHandler
    // in build() — see resolveExceptionHandler(). retry's own exhaustion action (declared via
    // .onErrorChannel(...)/.onExceptionHandler(...) inside withRetry(...)) reuses the same
    // deadLetterTarget/builtInDeadLetterQueueRequested/customExceptionHandler fields a bare
    // top-level withErrorChannel(...)/withExceptionHandler(...) would set.
    private String declaredFailureHandling;
    private boolean retryChannelRequested = false;
    private int retryMaxAttempts = RetryBuilder.DEFAULT_MAX_ATTEMPTS;
    private Backoff retryBackoff;
    private boolean builtInDeadLetterQueueRequested = false;
    private String deadLetterTarget;
    private ExceptionHandler customExceptionHandler;

    public FlowDefinitionBuilder(String flowName){

        assert flowName != null : "parameter flowName is required and cannot be null.";

        builder = Builder.forType(FlowDefinitionImpl.class);
        builder.constructWith(flowName);

        expressionParser = new ExpressionParser();
        conditionEvaluator = new ExpressionConditionEvaluator(expressionParser);
        textExpressionEvaluator = new TextExpressionEvaluator(expressionParser);

    }

    @Override
    public SourceOperations fromSource(String url) {
        SourceURLs.requireStatic(url);
        final SourceDefinition sourceDefinition = new SourceDefinitionImpl(url);
        builder.with(target -> target.setSourceDefinition(sourceDefinition));
        return this;
    }

    @Override
    public <C extends SourceConfigurer> SourceOperations fromSource(String url, Consumer<C> configurer) {
        Objects.requireNonNull(configurer, "configurer is required and cannot be null");
        SourceURLs.requireStatic(url);
        // Erased here, deliberately: the concrete configurer instance this callback actually
        // expects isn't known until DefaultEndpointFactory resolves the real adapter for `url`,
        // at PipeliteContext#start() - see SourceConfigurer's own Javadoc. Safe in practice: a
        // mismatched configurer (e.g. a (FileSourceConfigurer) lambda supplied for a "kafka://"
        // url) surfaces as a ClassCastException the moment the callback is finally invoked against
        // the wrong concrete type, which DefaultEndpointFactory catches and rewraps clearly.
        @SuppressWarnings("unchecked")
        final Consumer<SourceConfigurer> erasedConfigurer = (Consumer<SourceConfigurer>) configurer;
        final SourceDefinition sourceDefinition = new SourceDefinitionImpl(url, erasedConfigurer);
        builder.with(target -> target.setSourceDefinition(sourceDefinition));
        return this;
    }

    @Override
    public ProcessOperations process(String name, Processor processor) {
        final FlowNode processorNode = ProcessorNodeFactory.wrap(processor);
        final ProcessorDefinition processorDefinition = new ProcessorDefinitionImpl(name, processorNode, StepType.PROCESS);
        builder.with(target -> target.addProcessorDefinition(processorDefinition));
        return this;
    }

    @Override
    public ProcessOperations wireTap(String name, String endpointURL) {
        DestinationURLs.requireStatic(endpointURL, "wireTap(...)");
        final FlowNode processorNode = ProcessorNodeFactory.wireTap(endpointURL);
        final ProcessorDefinition processorDefinition = new ProcessorDefinitionImpl(name, processorNode, StepType.WIRE_TAP);
        builder.with(target -> target.addProcessorDefinition(processorDefinition));
        return this;
    }

    @Override
    public ProcessOperations transformPayload(String name, PayloadTransformer payloadTransformer) {
        final Processor processor = PayloadTransformerNodeFactory.create(payloadTransformer);
        final FlowNode processorNode = ProcessorNodeFactory.wrap(processor);
        final ProcessorDefinition processorDefinition = new ProcessorDefinitionImpl(name, processorNode, StepType.TRANSFORM);
        builder.with(target -> target.addProcessorDefinition(processorDefinition));
        return this;
    }

    @Override
    public ProcessOperations filter(String name, String expression) {
        final Processor processor = ExpressionFilterNodeFactory.create(expression, expressionParser);
        final FlowNode processorNode = ProcessorNodeFactory.wrap(processor);
        final ProcessorDefinition processorDefinition = new ProcessorDefinitionImpl(name, processorNode, StepType.FILTER);
        builder.with(target -> target.addProcessorDefinition(processorDefinition));
        return this;
    }

    @Override
    public BuildOperations toRoute(Function<RouteConfigurator, RoutingTable<?>> configurator) {
        final RoutingTable<?> routingTable = configurator.apply(new RouteDefinitionBuilder(conditionEvaluator));
        final FlowNode routerNode = RouteNodeFactory.router(routingTable, textExpressionEvaluator);
        final ProcessorDefinition routerDefinition = new ProcessorDefinitionImpl("to-route", routerNode, StepType.ROUTER);
        builder.with(target -> target.addProcessorDefinition(routerDefinition));
        return this;
    }

    @Override
    public BuildOperations toRecipientList(String... recipients) {
        Preconditions.notNull(recipients, "recipients is required and cannot be null");
        if (recipients.length == 0) {
            throw new IllegalArgumentException("toRecipientList(...) needs at least one recipient");
        }
        for (String recipient : recipients) {
            DestinationURLs.requireStatic(recipient, "toRecipientList(...)");
        }
        final RecipientList recipientList = RecipientList.of(recipients);
        final FlowNode recipientListNode = RouteNodeFactory.recipientList(recipientList);
        final ProcessorDefinition recipientListNodeDefinition = new ProcessorDefinitionImpl("to-recipient-list", recipientListNode, StepType.RECIPIENT_LIST);
        builder.with(target -> target.addProcessorDefinition(recipientListNodeDefinition));
        return this;
    }

    @Override
    public ProcessOperations split(String name) {
        Preconditions.hasText(name, "name must have text");
        final FlowNode splitNode = SplitNodeFactory.splitter();
        final ProcessorDefinition splitDefinition = new ProcessorDefinitionImpl(name, splitNode, StepType.SPLIT);
        builder.with(target -> target.addProcessorDefinition(splitDefinition));
        openSplits.addLast(splitNode);
        return this;
    }

    @Override
    public ProcessOperations aggregate(String name) {
        Preconditions.hasText(name, "name must have text");
        if (openSplits.isEmpty()) {
            throw new IllegalStateException(String.format(
                "aggregate(\"%s\") puts back together the elements of a split, and there is no split before it that "
                    + "is not closed already: use aggregate(name, a -> ...) to say how the exchanges are grouped", name));
        }
        final FlowNode aggregateNode = AggregateNodeFactory.aggregate(AggregateSpecBuilder.closingASplit());
        SplitNodeFactory.closedBy(openSplits.removeLast(), AggregateNodeFactory.closureOf(aggregateNode));
        final ProcessorDefinition aggregateDefinition = new ProcessorDefinitionImpl(name, aggregateNode, StepType.AGGREGATE);
        builder.with(target -> target.addProcessorDefinition(aggregateDefinition));
        return this;
    }

    @Override
    public ProcessOperations aggregate(String name, AggregateConfigurator configurator) {
        Preconditions.hasText(name, "name must have text");
        Objects.requireNonNull(configurator, "configurator is required and cannot be null");
        final AggregateSpecBuilder specBuilder = new AggregateSpecBuilder();
        configurator.configure(specBuilder);
        final FlowNode aggregateNode = AggregateNodeFactory.aggregate(specBuilder.build());
        final ProcessorDefinition aggregateDefinition = new ProcessorDefinitionImpl(name, aggregateNode, StepType.AGGREGATE);
        builder.with(target -> target.addProcessorDefinition(aggregateDefinition));
        return this;
    }

    @Override
    public ProcessOperations barrier(String name, BarrierConfigurator configurator) {
        Objects.requireNonNull(configurator, "configurator is required and cannot be null");
        final BarrierSpecBuilder specBuilder = new BarrierSpecBuilder();
        configurator.configure(specBuilder);
        final FlowNode barrierNode = BarrierNodeFactory.barrier(specBuilder.build());
        final ProcessorDefinition barrierDefinition = new ProcessorDefinitionImpl(name, barrierNode, StepType.BARRIER);
        builder.with(target -> target.addProcessorDefinition(barrierDefinition));
        return this;
    }

    @Override
    public SinkOperations toSink(String url) {
        DestinationURLs.requireSink(url);
        final SinkDefinition sinkDefinition = new SinkDefinitionImpl(url);
        builder.with(target -> target.setEndpointDefinition(sinkDefinition));
        return this;
    }

    @Override
    public <C extends SinkConfigurer> SinkOperations toSink(String url, java.util.function.Consumer<C> configurer) {
        Objects.requireNonNull(configurer, "configurer is required and cannot be null");
        DestinationURLs.requireSink(url);
        // Erased, like the one of fromSource: the concrete configurer is known once the adapter of the URL is, when the
        // context starts, and a callback written for another one fails there with a clear message.
        @SuppressWarnings("unchecked")
        final java.util.function.Consumer<SinkConfigurer> erasedConfigurer = (java.util.function.Consumer<SinkConfigurer>) configurer;
        final SinkDefinition sinkDefinition = new SinkDefinitionImpl(url, erasedConfigurer);
        builder.with(target -> target.setEndpointDefinition(sinkDefinition));
        return this;
    }

    /**
     * The retry entry point (issue #91) - unlike before, an exhaustion action is mandatory: the
     * configurator lambda can only return a value by calling
     * {@code retry.onErrorChannel(...)}/{@code retry.onExceptionHandler(...)}, so
     * {@code retry -> retry.maxAttempts(3)} alone no longer type-checks.
     */
    @Override
    public EndOperations withRetry(RetryConfigurator configurator) {
        declareFailureHandling("withRetry(...)");
        final RetryBuilder retryBuilder = new RetryBuilder();
        configurator.configure(retryBuilder);
        retryChannelRequested = true;
        retryMaxAttempts = retryBuilder.getMaxAttempts();
        retryBackoff = retryBuilder.getBackoff();
        final ErrorChannelDefinition errorChannelDefinition = retryBuilder.getErrorChannelDefinition();
        if (errorChannelDefinition != null) {
            applyErrorChannelDefinition(errorChannelDefinition);
        } else {
            customExceptionHandler = retryBuilder.getExceptionHandler();
        }
        return this;
    }

    @Override
    public EndOperations withErrorChannel(ErrorChannelConfigurator configurator) {
        declareFailureHandling("withErrorChannel(...)");
        final ErrorChannelDefinition errorChannelDefinition = configurator.configure(new ErrorChannelBuilder());
        applyErrorChannelDefinition(errorChannelDefinition);
        return this;
    }

    @Override
    public EndOperations withExceptionHandler(ExceptionHandler exceptionHandler) {
        declareFailureHandling("withExceptionHandler(...)");
        this.customExceptionHandler = Objects.requireNonNull(exceptionHandler, "exceptionHandler is required and cannot be null");
        return this;
    }

    /**
     * The three entry points are mutually exclusive by type in a fluent chain, but this builder is
     * mutable and returns {@code this}, so holding a {@code BuildOperations} reference and calling
     * a second one would otherwise silently combine them (with {@link #resolveExceptionHandler()}'s
     * fixed priority discarding the loser). Fail fast instead.
     */
    private void declareFailureHandling(String entryPoint) {
        if (declaredFailureHandling != null) {
            throw new IllegalStateException(String.format(
                "%s cannot be combined with %s - withRetry(...), withErrorChannel(...) and " +
                    "withExceptionHandler(...) are mutually exclusive, declare exactly one per flow",
                entryPoint, declaredFailureHandling));
        }
        declaredFailureHandling = entryPoint;
    }

    private void applyErrorChannelDefinition(ErrorChannelDefinition errorChannelDefinition) {
        if (Objects.requireNonNull(errorChannelDefinition.getErrorChannelType()) == ErrorChannelDefinition.ChannelType.DEAD_LETTER_QUEUE) {
            builtInDeadLetterQueueRequested = true;
        } else {
            deadLetterTarget = errorChannelDefinition.getEndpointURL();
        }
    }

    /**
     * Composes whatever the DSL's three mutually-exclusive entry points (issue #91) resolved into
     * a single {@code ExceptionHandler}. Their mutual exclusivity at the type level means this is
     * never asked to reconcile conflicting declarations — unlike before #91, when a custom
     * handler alongside retry/error-channel could be configured but was silently ignored.
     */
    @Override
    public FlowDefinition build() {
        final ExceptionHandler exceptionHandler = resolveExceptionHandler();
        builder.with(target -> target.setExceptionHandler(exceptionHandler));
        return builder.build();
    }

    /**
     * Falls back to {@link GlobalDefaultExceptionHandler} (issue #87) rather than {@code null}
     * when nothing was declared — see that class's own Javadoc for why a real (if minimal)
     * default handler, instead of no handler at all, is what fixes the inconsistent-behavior-per-
     * layer and stuck-durable-inbox-entry problems that issue tracks.
     */
    private ExceptionHandler resolveExceptionHandler() {
        if (retryChannelRequested) {
            final RetryChannelExceptionHandler handler = new RetryChannelExceptionHandler();
            handler.setMaxAttempts(retryMaxAttempts);
            handler.setBackoff(retryBackoff);
            if (builtInDeadLetterQueueRequested) {
                handler.setExhaustionAction(FlowExecutionDump.ExhaustionAction.BUILT_IN_DLQ);
            } else if (deadLetterTarget != null) {
                handler.setExhaustionAction(FlowExecutionDump.ExhaustionAction.DEAD_LETTER_CHANNEL);
                handler.setDeadLetterTarget(deadLetterTarget);
            } else {
                handler.setExhaustionAction(FlowExecutionDump.ExhaustionAction.FLOW_EXCEPTION_HANDLER);
                handler.setExhaustionExceptionHandler(customExceptionHandler);
            }
            return handler;
        }
        if (builtInDeadLetterQueueRequested) {
            return new DeadLetterQueueExceptionHandler();
        }
        if (deadLetterTarget != null) {
            return new DeadLetterChannelExceptionHandler(deadLetterTarget);
        }
        if (customExceptionHandler != null) {
            return customExceptionHandler;
        }
        return new GlobalDefaultExceptionHandler();
    }

}
