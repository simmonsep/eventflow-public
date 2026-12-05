package com.eventflow.security;

/**
 * The caller of the request currently being served.
 *
 * <p>Set and cleared by {@link AuthFilter}. A ThreadLocal is safe here because every controller in
 * this application is synchronous; if a handler ever moves to another thread, this must be replaced
 * by an explicit parameter rather than silently reading the wrong identity.</p>
 */
public final class CallerContext {

    private static final ThreadLocal<Caller> CURRENT = new ThreadLocal<>();

    private CallerContext() {
    }

    public static void set(Caller caller) {
        CURRENT.set(caller);
    }

    public static Caller get() {
        return CURRENT.get();
    }

    public static Caller require() {
        Caller caller = CURRENT.get();
        if (caller == null) {
            throw new UnauthorizedException("no caller in context");
        }
        return caller;
    }

    public static void clear() {
        CURRENT.remove();
    }
}
