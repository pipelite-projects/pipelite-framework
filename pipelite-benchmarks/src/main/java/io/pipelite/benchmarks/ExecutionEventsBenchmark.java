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
package io.pipelite.benchmarks;

import io.pipelite.core.Pipelite;
import io.pipelite.core.context.ConfigurablePipeliteContext;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.dsl.definition.SourceConcurrencyConfigurer;
import io.pipelite.dsl.process.Processor;
import io.pipelite.management.ExecutionJournal;
import io.pipelite.management.PipeliteManagement;
import io.pipelite.management.RecordingOptions;
import io.pipelite.management.StepCapture;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * What recording the executions costs (issue #194), per exchange that goes through three steps that do nothing, so
 * that almost all the time is the framework's. The durable inbox is off: its writes would hide the difference.
 * <p>
 * With {@code recording=off} nothing of {@code pipelite-management} is used, so the same run against the jars of a
 * version without it gives the baseline. With {@code recording=snapshots} the exchanges can be read too, and the last
 * hundred runs are kept. With {@code recording=captureElsewhere} the steps are recorded and the executions that start
 * at a flow that does nothing are captured: it is what a capture costs the other executions.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(3)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
public class ExecutionEventsBenchmark {

    private static final int BATCH = 1000;

    @Param({"off", "on", "snapshots", "steps", "captureElsewhere", "stepExchanges"})
    public String recording;

    private ConfigurablePipeliteContext context;
    private volatile CountDownLatch done;
    private final List<Integer> elements = new ArrayList<>();

    @Setup(Level.Trial)
    public void start() throws IOException {
        System.setProperty("pipelite.home", Files.createTempDirectory("pipelite-benchmark").toString());
        for (int i = 0; i < BATCH; i++) {
            elements.add(i);
        }
        context = (ConfigurablePipeliteContext) Pipelite.createContext();
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        context.setDeadLetterQueueRepository(entry -> { });

        final Processor nothing = (exchange, contribution) -> { };
        final Processor count = (exchange, contribution) -> done.countDown();
        context.registerFlowDefinition(Pipelite.defineFlow("messages")
            .fromSource("queue://messages", (SourceConcurrencyConfigurer c) -> c.durableInbox(false))
            .process("first", nothing)
            .process("second", nothing)
            .process("third", count)
            .build());
        context.registerFlowDefinition(Pipelite.defineFlow("split")
            .fromSource("queue://split", (SourceConcurrencyConfigurer c) -> c.durableInbox(false))
            .split("each")
            .process("first", nothing)
            .process("second", nothing)
            .process("third", count)
            .build());
        if (!"off".equals(recording)) {
            Recording.start(context, recording);
        }
        context.start();
    }

    @TearDown(Level.Trial)
    public void stop() {
        context.stop();
    }

    /** One exchange per message: supplied, queued, run by the thread of the flow. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    public void oneExchangePerMessage() throws InterruptedException {
        done = new CountDownLatch(BATCH);
        for (int i = 0; i < BATCH; i++) {
            context.supplyExchange("queue://messages", context.createExchange(i));
        }
        done.await();
    }

    /** The elements of one split, run one after the other on the same thread: a run each, without the hand-over. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    public void elementsOfASplit() throws InterruptedException {
        done = new CountDownLatch(BATCH);
        context.supplyExchange("queue://split", context.createExchange(elements));
        done.await();
    }

    /** Apart, so that the classes of the management module are loaded only when it is used. */
    private static final class Recording {

        private static void start(ConfigurablePipeliteContext context, String recording) {
            final RecordingOptions defaults = RecordingOptions.defaults();
            final ExecutionJournal journal = PipeliteManagement.of(context).recordExecutions(switch (recording) {
                case "snapshots" -> defaults.withExchangeSnapshots(true).keepingFinished(100);
                case "steps", "captureElsewhere" -> defaults.withStepEvents(true);
                case "stepExchanges" -> defaults.withStepEvents(true).withStepExchanges(true);
                default -> defaults;
            });
            if ("captureElsewhere".equals(recording)) {
                context.registerFlowDefinition(Pipelite.defineFlow("idle")
                    .fromSource("queue://idle", (SourceConcurrencyConfigurer c) -> c.durableInbox(false))
                    .process("nothing", (exchange, contribution) -> { })
                    .build());
                journal.captureStepExchanges("idle", new StepCapture(StepCapture.MAX_DURATION, 1, 1, 1));
            }
        }

    }

}
