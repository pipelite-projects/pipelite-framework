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
package io.pipelite.core.context.internal;

import java.util.Map;

/**
 * Implemented by what sits in a flow and has settings of its own, so that {@code pipelite-management} can show them
 * without knowing the concrete classes, most of which are package-private (issue #198).
 */
public interface DescribesConfiguration {

    /**
     * The settings in effect, by name, in the order they are best read. An address is given without what can hold
     * credentials, see {@link Addresses}.
     */
    Map<String, String> describeConfiguration();

}
