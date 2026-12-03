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
package io.pipelite.core.flow.split;

import io.pipelite.core.exchange.internal.ExchangeImpl;

/**
 * What closes a split: the step that puts its elements back together (issue #163), which a split tells when it had no
 * element, since then there is no exchange to arrive at it and it would otherwise never know.
 */
public interface SplitClosure {

    /** The split of {@code splitExchange} had an empty collection: nothing was sent on. */
    void splitWasEmpty(ExchangeImpl splitExchange);
}
