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
package io.pipelite.core.definition.builder.aggregate;

import io.pipelite.dsl.aggregate.Release;
import io.pipelite.dsl.aggregate.TimeoutAction;
import io.pipelite.dsl.correlation.Correlation;
import io.pipelite.dsl.split.SplitHeaders;
import org.junit.Assert;
import org.junit.Test;

import java.time.Duration;

/** An aggregate that could never work is refused when the flow is defined (issue #163). */
public class AggregateSpecBuilderTest {

    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    private static IllegalArgumentException refused(java.util.function.Consumer<AggregateSpecBuilder> declare) {
        final AggregateSpecBuilder builder = new AggregateSpecBuilder();
        declare.accept(builder);
        return Assert.assertThrows(IllegalArgumentException.class, builder::build);
    }

    @Test
    public void givenANumberATimeoutAndWhatToDoWithIt_thenTheSpecIsBuiltWithTheDefaults() {
        final AggregateSpec spec = new AggregateSpecBuilder().expect(3).timeout(TIMEOUT).onTimeout(TimeoutAction.DEAD_LETTER) instanceof AggregateSpecBuilder builder
            ? builder.build() : null;

        Assert.assertEquals(3, spec.getExpectedCount().orElseThrow().intValue());
        Assert.assertTrue(spec.getCorrelation().isEmpty());
        Assert.assertEquals(Release.Kind.ALL, spec.getRelease().getKind());
        Assert.assertEquals(TIMEOUT, spec.getTimeout().orElseThrow());
        Assert.assertEquals(TimeoutAction.DEAD_LETTER, spec.getOnTimeout());
    }

    @Test
    public void givenACorrelationAndAHeaderForTheNumber_thenTheyAreKept() {
        final AggregateSpecBuilder builder = new AggregateSpecBuilder();
        builder.correlateBy(c -> c.headerName("order-id")).expectFromHeader("size").timeout(TIMEOUT).onTimeout(TimeoutAction.RELEASE);

        final AggregateSpec spec = builder.build();

        Assert.assertEquals(Correlation.ofHeader("order-id"), spec.getCorrelation().orElseThrow());
        Assert.assertEquals("size", spec.getExpectedHeader().orElseThrow());
    }

    @Test
    public void givenNoTimeout_thenItIsRefused() {
        final IllegalArgumentException exception = refused(b -> b.expect(2).onTimeout(TimeoutAction.DEAD_LETTER));

        Assert.assertTrue(exception.getMessage(), exception.getMessage().contains("needs a timeout"));
    }

    @Test
    public void givenNoOnTimeout_thenItIsRefusedAndNamesTheChoices() {
        final IllegalArgumentException exception = refused(b -> b.expect(2).timeout(TIMEOUT));

        Assert.assertTrue(exception.getMessage(), exception.getMessage().contains("onTimeout"));
        Assert.assertTrue(exception.getMessage(), exception.getMessage().contains("RELEASE"));
        Assert.assertTrue(exception.getMessage(), exception.getMessage().contains("DEAD_LETTER"));
    }

    @Test
    public void givenANumberAndAHeaderForIt_thenItIsRefused() {
        refused(b -> b.expect(2).expectFromHeader("size").timeout(TIMEOUT).onTimeout(TimeoutAction.RELEASE));
    }

    @Test
    public void givenNoNumberAndTheTimeoutDeadLetters_thenItIsRefusedBecauseNothingWouldEverGoOn() {
        final IllegalArgumentException exception = refused(b -> b.timeout(TIMEOUT).onTimeout(TimeoutAction.DEAD_LETTER));

        Assert.assertTrue(exception.getMessage(), exception.getMessage().contains("closed by its timeout alone"));
    }

    @Test
    public void givenNoNumberAndTheTimeoutReleases_thenItIsAGroupClosedByTimeAlone() {
        final AggregateSpecBuilder builder = new AggregateSpecBuilder();
        builder.timeout(Duration.ofSeconds(5)).onTimeout(TimeoutAction.RELEASE);

        final AggregateSpec spec = builder.build();

        Assert.assertTrue(spec.getExpectedCount().isEmpty());
        Assert.assertTrue(spec.getExpectedHeader().isEmpty());
    }

    @Test
    public void givenANumberOrATimeoutThatIsNotPositive_thenItIsRefused() {
        Assert.assertThrows(IllegalArgumentException.class, () -> new AggregateSpecBuilder().expect(0));
        Assert.assertThrows(IllegalArgumentException.class, () -> new AggregateSpecBuilder().timeout(Duration.ZERO));
        Assert.assertThrows(IllegalArgumentException.class, () -> new AggregateSpecBuilder().timeout(Duration.ofSeconds(-1)));
        Assert.assertThrows(IllegalArgumentException.class, () -> new AggregateSpecBuilder().expectFromHeader(" "));
    }

    @Test
    public void givenTheAggregateThatClosesASplit_thenItGroupsByTheSplitAndExpectsItsSize() {
        final AggregateSpec spec = AggregateSpecBuilder.closingASplit();

        Assert.assertEquals(Correlation.ofHeader(SplitHeaders.ID), spec.getCorrelation().orElseThrow());
        Assert.assertEquals(SplitHeaders.SIZE, spec.getExpectedHeader().orElseThrow());
        Assert.assertTrue("the timeout is the default of the context", spec.getTimeout().isEmpty());
        Assert.assertEquals(TimeoutAction.DEAD_LETTER, spec.getOnTimeout());
        Assert.assertEquals(Release.Kind.ALL, spec.getRelease().getKind());
    }
}
