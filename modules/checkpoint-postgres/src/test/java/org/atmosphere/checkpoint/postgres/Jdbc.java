/*
 * Copyright 2008-2026 Async-IO.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package org.atmosphere.checkpoint.postgres;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link DataSource} over a real one whose statements run through a hook,
 * by their SQL: a test makes one fail (an {@link java.sql.SQLException} of a
 * given state, an {@link Error}) where the database would not.
 */
final class Jdbc {

    /** Runs a statement ({@code call}) of {@code sql}, or fails it instead. */
    @FunctionalInterface
    interface Hook {
        Object run(String sql, Callable<Object> call) throws Exception;
    }

    private Jdbc() {
    }

    /**
     * {@code delegate}, counting the connections it hands out in
     * {@code connections}, its statements run through {@code hook}.
     */
    static DataSource dataSource(DataSource delegate, AtomicInteger connections, Hook hook) {
        InvocationHandler handler = (proxy, method, args) -> {
            var result = invoke(delegate, method, args);
            if (result instanceof Connection connection) {
                connections.incrementAndGet();
                return connection(connection, hook);
            }
            return result;
        };
        return (DataSource) Proxy.newProxyInstance(Jdbc.class.getClassLoader(), new Class<?>[] {DataSource.class},
                handler);
    }

    private static Connection connection(Connection delegate, Hook hook) {
        InvocationHandler handler = (proxy, method, args) -> {
            var result = invoke(delegate, method, args);
            if (result instanceof PreparedStatement statement && args != null && args[0] instanceof String sql) {
                return statement(statement, PreparedStatement.class, sql, hook);
            }
            if (result instanceof Statement statement && !(result instanceof PreparedStatement)) {
                return statement(statement, Statement.class, null, hook);
            }
            return result;
        };
        return (Connection) Proxy.newProxyInstance(Jdbc.class.getClassLoader(), new Class<?>[] {Connection.class},
                handler);
    }

    private static <S extends Statement> Object statement(S delegate, Class<S> type, String prepared, Hook hook) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getName().startsWith("execute")) {
                var sql = prepared != null ? prepared : args != null && args.length > 0
                        && args[0] instanceof String text ? text : "";
                return hook.run(sql, () -> invoke(delegate, method, args));
            }
            return invoke(delegate, method, args);
        };
        return Proxy.newProxyInstance(Jdbc.class.getClassLoader(), new Class<?>[] {type}, handler);
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }
}
