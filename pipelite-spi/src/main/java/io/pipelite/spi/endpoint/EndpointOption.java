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
package io.pipelite.spi.endpoint;

import java.util.Objects;

/**
 * A setting of a source or of a sink, as it is in effect, for a tool that shows how an application is configured
 * (issue #198).
 *
 * @param name      the name of the setting, the one it is configured with where there is one
 * @param value     its value, or {@code null} if it has none or is sensitive
 * @param sensitive whether it is a password, a token or anything else not to be shown: its value is not kept
 */
public record EndpointOption(String name, String value, boolean sensitive) {

    public EndpointOption {
        Objects.requireNonNull(name, "name is required and cannot be null");
        if (sensitive) {
            value = null;
        }
    }

    /** A setting that can be shown; {@code value} is kept as text. */
    public static EndpointOption of(String name, Object value) {
        return new EndpointOption(name, value == null ? null : String.valueOf(value), false);
    }

    /** A setting that is set and is not to be shown: say that it is there, without handing over its value. */
    public static EndpointOption secret(String name) {
        return new EndpointOption(name, null, true);
    }

}
