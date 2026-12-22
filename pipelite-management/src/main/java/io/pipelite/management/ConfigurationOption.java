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

/**
 * A setting in effect.
 *
 * @param name      the name of the setting
 * @param value     its value, or {@code null} if it has none or is sensitive
 * @param sensitive whether it is set and is not to be shown: a password, a token. Its value is not read
 */
public record ConfigurationOption(String name, String value, boolean sensitive) {
}
