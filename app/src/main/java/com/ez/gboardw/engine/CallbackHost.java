package com.ez.gboardw.engine;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Accepts methods already qualified by the artifact-bound resolver. Does no discovery. */
public final class CallbackHost {
    private final Object callback;
    private final Method begin, compose, commit;

    public CallbackHost(Object callback, Method begin, Method compose, Method commit) {
        check(callback, begin);
        check(callback, compose, String.class);
        check(callback, commit, String.class);
        if (compose.equals(commit)) throw new IllegalArgumentException("Distinct callbacks required");
        this.callback = callback;
        this.begin = begin;
        this.compose = compose;
        this.commit = commit;
    }

    private static void check(Object receiver, Method method, Class<?>... parameters) {
        if (!method.getDeclaringClass().isInstance(receiver)
                || Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class
                || !java.util.Arrays.equals(method.getParameterTypes(), parameters)) {
            throw new IllegalArgumentException("Rejected callback shape");
        }
        method.setAccessible(true);
    }

    public void begin() { invoke(begin); }
    public void compose(String text) { invoke(compose, text); }
    public void commit(String text) { invoke(commit, text); }

    private void invoke(Method method, Object... arguments) {
        try { method.invoke(callback, arguments); }
        catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error fatal) throw fatal;
            throw new IllegalStateException("Host callback failed", cause);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Host callback unavailable", error);
        }
    }
}
