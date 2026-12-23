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
package io.pipelite.spi.source;

/**
 * A source that pushes: it receives on its own and hands every incoming exchange to {@link
 * SourceContext#accept}. Kafka and HTTP are event sources.
 */
public non-sealed interface EventSource extends Source {

    /**
     * Starts receiving. It must return promptly: a source that needs a thread of its own creates it with
     * {@link SourceContext#threadFactory()} and stops it when {@link SourceContext#isRunning()} turns
     * false.
     */
    void start(SourceContext context);

    /**
     * Stops receiving. Called before the framework stops its own machinery, and when the flow alone is stopped: in that
     * case {@link #start} is called again when the flow is started, with a new context.
     */
    void stop();
}
