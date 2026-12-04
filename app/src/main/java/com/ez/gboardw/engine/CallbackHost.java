package com.ez.gboardw.engine;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

public final class CallbackHost {
    private final Object callback;
    private final Method begin;

    public CallbackHost(Object callback, Method begin) {
        if (!begin.getDeclaringClass().isInstance(callback)
                || Modifier.isStatic(begin.getModifiers())
                || begin.getReturnType() != void.class
                || begin.getParameterCount() != 0) {
            throw new IllegalArgumentException("Rejected callback shape");
        }
        begin.setAccessible(true);
        this.callback = callback;
        this.begin = begin;
    }

    public void begin() {
        try { begin.invoke(callback); }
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
