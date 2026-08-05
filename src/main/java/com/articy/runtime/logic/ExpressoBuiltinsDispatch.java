package com.articy.runtime.logic;

/**
 * Explicit call dispatch for the Expresso built-in library.
 *
 * <p>JEXL resolved namespace functor calls reflectively. Reflection is unavailable (or heavily
 * restricted) on the ahead-of-time compiled console and Xbox/UWP targets, and reflective dispatch
 * would also require every built-in to be pinned against the transpiler's dead-code elimination.
 * A hand-written table avoids both problems and makes the supported surface obvious.
 *
 * <p>Overloads are selected by argument count, which is unambiguous for every built-in.
 */
final class ExpressoBuiltinsDispatch {

    private ExpressoBuiltinsDispatch() {
    }

    /**
     * Invokes {@code name} on {@code fn}.
     *
     * <p>Names that are not built-ins are routed to {@code invokeCustomMethod}, which is where the
     * host's own script methods live. The preprocessor normally rewrites those calls itself, but a
     * script that reaches here unrewritten still resolves correctly.
     */
    static Object invoke(ExpressoBuiltins fn, String name, Object[] args) {
        int n = args.length;
        if ("getObj".equals(name)) {
            if (n == 1) return fn.getObj(args[0]);
            if (n == 2) return fn.getObj(args[0], args[1]);
            throw arity(name, n, "1 or 2");
        }
        if ("getProp".equals(name)) {
            if (n == 2) return fn.getProp(args[0], args[1]);
            throw arity(name, n, "2");
        }
        if ("setProp".equals(name)) {
            if (n == 3) return fn.setProp(args[0], args[1], args[2]);
            throw arity(name, n, "3");
        }
        if ("incrementProp".equals(name)) {
            if (n == 2) return fn.incrementProp(args[0], args[1]);
            if (n == 3) return fn.incrementProp(args[0], args[1], args[2]);
            throw arity(name, n, "2 or 3");
        }
        if ("decrementProp".equals(name)) {
            if (n == 2) return fn.decrementProp(args[0], args[1]);
            if (n == 3) return fn.decrementProp(args[0], args[1], args[2]);
            throw arity(name, n, "2 or 3");
        }
        if ("isInRange".equals(name)) {
            if (n == 3) return Boolean.valueOf(fn.isInRange(args[0], args[1], args[2]));
            throw arity(name, n, "3");
        }
        if ("isPropInRange".equals(name)) {
            if (n == 4) return Boolean.valueOf(fn.isPropInRange(args[0], args[1], args[2], args[3]));
            throw arity(name, n, "4");
        }
        if ("getSeenCounter".equals(name)) {
            if (n == 0) return Integer.valueOf(fn.getSeenCounter());
            if (n == 1) return Integer.valueOf(fn.getSeenCounter(args[0]));
            throw arity(name, n, "0 or 1");
        }
        if ("setSeenCounter".equals(name)) {
            if (n == 1) return Integer.valueOf(fn.setSeenCounter(args[0]));
            if (n == 2) return Integer.valueOf(fn.setSeenCounter(args[0], args[1]));
            throw arity(name, n, "1 or 2");
        }
        if ("resetAllSeenCounters".equals(name)) {
            if (n == 0) {
                fn.resetAllSeenCounters();
                return null;
            }
            throw arity(name, n, "0");
        }
        if ("once".equals(name)) {
            if (n == 0) return Boolean.valueOf(fn.once());
            throw arity(name, n, "0");
        }
        if ("limit".equals(name)) {
            if (n == 1) return Boolean.valueOf(fn.limit(args[0]));
            throw arity(name, n, "1");
        }
        if ("random".equals(name)) {
            if (n == 1) return Integer.valueOf(fn.random(args[0]));
            if (n == 2) return Integer.valueOf(fn.random(args[0], args[1]));
            throw arity(name, n, "1 or 2");
        }
        if ("print".equals(name)) {
            fn.print(args);
            return null;
        }
        if ("fallback".equals(name)) {
            if (n == 0) return Boolean.valueOf(fn.fallback());
            if (n == 1) return Boolean.valueOf(fn.fallback(args[0]));
            throw arity(name, n, "0 or 1");
        }
        if ("invokeCustomMethod".equals(name)) {
            if (n == 0) {
                throw arity(name, n, "at least 1");
            }
            Object[] rest = new Object[n - 1];
            System.arraycopy(args, 1, rest, 0, n - 1);
            return fn.invokeCustomMethod(ExpressoOps.str(args[0]), rest);
        }
        // Not a built-in: treat it as one of the host's registered script methods.
        return fn.invokeCustomMethod(name, args);
    }

    private static ExpressoException arity(String name, int actual, String expected) {
        return new ExpressoException("Built-in '" + name + "' takes " + expected
                + " argument(s) but got " + actual);
    }
}
