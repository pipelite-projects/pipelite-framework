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
package io.pipelite.management;

/** Why the capture of the executions that start at a flow takes no more executions. */
public enum StepCaptureEnd {

    /** It was turned off, or the journal was closed. */
    STOPPED,

    /** Its duration is over: nothing more is copied. */
    DURATION_ELAPSED,

    /**
     * It took as many executions as it was allowed to. The ones it took are still followed, in the steps that start
     * before the duration is over, so that each has all its steps.
     */
    EXECUTIONS_REACHED

}
