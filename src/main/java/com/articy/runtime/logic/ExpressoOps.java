package com.articy.runtime.logic;

/**
 * Arithmetic, comparison and truthiness rules for Expresso values.
 *
 * <p>Mirrors the behaviour of the JEXL arithmetic this replaced, because articy variable sets are
 * typed and the runtime round-trips those types through saves: integer variables must stay
 * integers. Integral operands are therefore computed in {@code long} and narrowed back to
 * {@code Integer} when the result fits, and only a genuinely fractional operand promotes to
 * {@code Double}.
 */
final class ExpressoOps {

    private ExpressoOps() {
    }

    // --- coercion helpers ---

    static boolean isIntegral(Object o) {
        return o instanceof Integer || o instanceof Long || o instanceof Short || o instanceof Byte;
    }

    static boolean isNumber(Object o) {
        return o instanceof Number;
    }

    /** Narrows an integral result to {@code Integer} when it fits, matching JEXL. */
    private static Object narrow(long value) {
        if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
            return Integer.valueOf((int) value);
        }
        return Long.valueOf(value);
    }

    private static Number requireNumber(Object o, String operator) {
        if (o instanceof Number) {
            return (Number) o;
        }
        if (o instanceof Boolean) {
            return Integer.valueOf(((Boolean) o).booleanValue() ? 1 : 0);
        }
        if (o instanceof String) {
            String text = ((String) o).trim();
            try {
                if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
                    return Long.valueOf(Long.parseLong(text));
                }
                return Double.valueOf(Double.parseDouble(text));
            } catch (NumberFormatException ignored) {
                throw new ExpressoException(
                        "Operator '" + operator + "' needs a number but got the string \"" + o + "\"");
            }
        }
        throw new ExpressoException("Operator '" + operator + "' needs a number but got "
                + describe(o));
    }

    private static String describe(Object o) {
        return o == null ? "null" : (o.getClass().getSimpleName() + "(" + o + ")");
    }

    /** True when both operands can be handled with exact integer arithmetic. */
    private static boolean bothIntegral(Object l, Object r) {
        return (isIntegral(l) || l instanceof Boolean) && (isIntegral(r) || r instanceof Boolean);
    }

    // --- arithmetic ---

    static Object add(Object l, Object r) {
        // JEXL concatenates when either side is a string, which articy scripts rely on for
        // building display text out of variables.
        if (l instanceof String || r instanceof String) {
            return str(l) + str(r);
        }
        if (bothIntegral(l, r)) {
            return narrow(requireNumber(l, "+").longValue() + requireNumber(r, "+").longValue());
        }
        return Double.valueOf(requireNumber(l, "+").doubleValue() + requireNumber(r, "+").doubleValue());
    }

    static Object subtract(Object l, Object r) {
        if (bothIntegral(l, r)) {
            return narrow(requireNumber(l, "-").longValue() - requireNumber(r, "-").longValue());
        }
        return Double.valueOf(requireNumber(l, "-").doubleValue() - requireNumber(r, "-").doubleValue());
    }

    static Object multiply(Object l, Object r) {
        if (bothIntegral(l, r)) {
            return narrow(requireNumber(l, "*").longValue() * requireNumber(r, "*").longValue());
        }
        return Double.valueOf(requireNumber(l, "*").doubleValue() * requireNumber(r, "*").doubleValue());
    }

    static Object divide(Object l, Object r) {
        if (bothIntegral(l, r)) {
            long divisor = requireNumber(r, "/").longValue();
            if (divisor == 0) {
                throw new ExpressoException("Division by zero");
            }
            return narrow(requireNumber(l, "/").longValue() / divisor);
        }
        double divisor = requireNumber(r, "/").doubleValue();
        if (divisor == 0) {
            throw new ExpressoException("Division by zero");
        }
        return Double.valueOf(requireNumber(l, "/").doubleValue() / divisor);
    }

    static Object modulo(Object l, Object r) {
        if (bothIntegral(l, r)) {
            long divisor = requireNumber(r, "%").longValue();
            if (divisor == 0) {
                throw new ExpressoException("Division by zero");
            }
            return narrow(requireNumber(l, "%").longValue() % divisor);
        }
        double divisor = requireNumber(r, "%").doubleValue();
        if (divisor == 0) {
            throw new ExpressoException("Division by zero");
        }
        return Double.valueOf(requireNumber(l, "%").doubleValue() % divisor);
    }

    static Object negate(Object o) {
        if (isIntegral(o) || o instanceof Boolean) {
            return narrow(-requireNumber(o, "-").longValue());
        }
        return Double.valueOf(-requireNumber(o, "-").doubleValue());
    }

    // --- comparison ---

    static boolean equal(Object l, Object r) {
        if (l == null || r == null) {
            return l == r;
        }
        if (isNumber(l) && isNumber(r)) {
            return compareNumbers((Number) l, (Number) r) == 0;
        }
        if (l instanceof Boolean || r instanceof Boolean) {
            return truthy(l) == truthy(r) && sameBooleanShape(l, r);
        }
        return l.equals(r);
    }

    /**
     * Guards against {@code "" == false} style accidents: two values only compare equal through the
     * boolean path when at least one really is a Boolean and the other is a Boolean or a number.
     */
    private static boolean sameBooleanShape(Object l, Object r) {
        return (l instanceof Boolean || isNumber(l)) && (r instanceof Boolean || isNumber(r));
    }

    static int compare(Object l, Object r, String operator) {
        if (isNumber(l) && isNumber(r)) {
            return compareNumbers((Number) l, (Number) r);
        }
        if (l instanceof String && r instanceof String) {
            return ((String) l).compareTo((String) r);
        }
        if (l == null || r == null) {
            throw new ExpressoException("Operator '" + operator + "' cannot compare against null");
        }
        return compareNumbers(requireNumber(l, operator), requireNumber(r, operator));
    }

    private static int compareNumbers(Number l, Number r) {
        if (isIntegral(l) && isIntegral(r)) {
            long a = l.longValue();
            long b = r.longValue();
            return a < b ? -1 : (a > b ? 1 : 0);
        }
        return Double.compare(l.doubleValue(), r.doubleValue());
    }

    // --- truthiness ---

    static boolean truthy(Object o) {
        if (o == null) {
            return false;
        }
        if (o instanceof Boolean) {
            return ((Boolean) o).booleanValue();
        }
        if (o instanceof Number) {
            return ((Number) o).doubleValue() != 0;
        }
        if (o instanceof String) {
            String text = ((String) o).trim();
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text) || text.isEmpty()) {
                return false;
            }
            return true;
        }
        return true;
    }

    static String str(Object o) {
        return o == null ? "" : o.toString();
    }
}
