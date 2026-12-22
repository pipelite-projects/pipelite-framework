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
package io.pipelite.expression.internal.el.ast.impl;

import io.pipelite.expression.internal.el.ast.Operator;
import io.pipelite.expression.internal.el.ast.Type;

public class EqualsOperator extends Operator {

    public EqualsOperator(String name) {
        super(name, Type.ANY, Type.BOOLEAN, 7, false);
    }

    @Override
    public Object eval(Object arg1, Object arg2) {
        return areEqual(arg1, arg2);
    }

    /**
     * Numbers and other comparable values of the same type are compared by value, so that {@code 5} and {@code 5.0}
     * are equal. Values of types that cannot be compared are different. {@code !=} is the negation of this.
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    static boolean areEqual(Object arg1, Object arg2) {
        if (arg1 == arg2) {
            return true;
        }
        if (arg1 == null || arg2 == null) {
            return false;
        }

        if (areComparable(arg1, arg2)) {
            return ((Comparable) arg1).compareTo((Comparable) arg2) == 0;
        }
        return arg1.equals(arg2);

    }

    private static boolean areComparable(Object arg1, Object arg2) {
        return arg1 instanceof Comparable && arg1.getClass().isInstance(arg2);
    }

}
