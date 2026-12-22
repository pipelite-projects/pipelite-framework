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

import io.pipelite.core.flow.ExpressionVariables;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reduces a URL to what says which resource it is, leaving out what can hold credentials. */
public final class Addresses {

    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://");

    private Addresses() {
    }

    /**
     * {@code url} without its query and its user info. What is inside an expression is left as it is: a {@code ?}
     * there is not the start of a query.
     */
    public static String of(String url) {
        final Matcher scheme = SCHEME.matcher(url);
        final int start = scheme.find() ? scheme.end() : 0;
        int hostStart = start;
        int end = url.length();
        boolean inAuthority = true;
        int depth = 0;
        for (int i = start; i < url.length(); i++) {
            final char character = url.charAt(i);
            if (depth > 0) {
                if (character == '{') {
                    depth++;
                } else if (character == '}') {
                    depth--;
                }
            } else if (url.startsWith(ExpressionVariables.EXPRESSION_START_DELIMITER, i)) {
                depth = 1;
                i += ExpressionVariables.EXPRESSION_START_DELIMITER.length() - 1;
            } else if (character == '?') {
                end = i;
                break;
            } else if (character == '/') {
                inAuthority = false;
            } else if (character == '@' && inAuthority) {
                hostStart = i + 1;
            }
        }
        return url.substring(0, start) + url.substring(hostStart, end);
    }

}
