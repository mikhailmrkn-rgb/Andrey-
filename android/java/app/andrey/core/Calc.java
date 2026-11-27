package app.andrey.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * Exact calculator for the "calculate" tool. Decimal arithmetic (no binary
 * floating point surprises): + - * / % ^, parentheses, unary minus, sqrt(),
 * abs(), round(x[, places]), floor(), ceil(), pi, e, and "x% of y" style "%".
 * Integer powers stay exact; division keeps 34 significant digits.
 */
public final class Calc {
    private static final MathContext MC = MathContext.DECIMAL128;
    private final String s;
    private int i;

    private Calc(String s) {
        this.s = s.replace('×', '*').replace('·', '*').replace('÷', '/').replace('−', '-')
                .replace(',', '.').replace("**", "^");
    }

    /** Evaluate and format the result (plain notation, trailing zeros stripped). */
    public static String evaluate(String expr) {
        Calc c = new Calc(expr);
        BigDecimal v = c.expr();
        c.ws();
        if (c.i < c.s.length()) throw new IllegalArgumentException("Unexpected '" + c.s.charAt(c.i) + "' at position " + (c.i + 1));
        return format(v);
    }

    public static String format(BigDecimal v) {
        BigDecimal r = v.round(MC).stripTrailingZeros();
        if (r.compareTo(BigDecimal.ZERO) == 0) return "0";
        if (r.scale() < 0 && r.precision() - r.scale() > 40) return r.toString();
        return r.toPlainString();
    }

    private void ws() {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
    }

    private boolean eat(char c) {
        ws();
        if (i < s.length() && s.charAt(i) == c) {
            i++;
            return true;
        }
        return false;
    }

    private BigDecimal expr() {
        BigDecimal v = term();
        while (true) {
            if (eat('+')) v = v.add(term(), MC);
            else if (eat('-')) v = v.subtract(term(), MC);
            else return v;
        }
    }

    private BigDecimal term() {
        BigDecimal v = unary();
        while (true) {
            if (eat('*')) v = v.multiply(unary(), MC);
            else if (eat('/')) {
                BigDecimal d = unary();
                if (d.signum() == 0) throw new ArithmeticException("Division by zero");
                v = v.divide(d, MC);
            } else if (peekImplicitMul()) v = v.multiply(unary(), MC);
            else return v;
        }
    }

    /** "2(3+4)" or "2pi" means multiplication. */
    private boolean peekImplicitMul() {
        ws();
        if (i >= s.length()) return false;
        char c = s.charAt(i);
        return c == '(' || Character.isLetter(c);
    }

    private BigDecimal unary() {
        if (eat('-')) return unary().negate();
        if (eat('+')) return unary();
        return power();
    }

    private BigDecimal power() {
        BigDecimal base = postfix();
        if (eat('^')) {
            BigDecimal exp = unary(); // right-associative
            return pow(base, exp);
        }
        return base;
    }

    private BigDecimal postfix() {
        BigDecimal v = atom();
        while (true) {
            ws();
            if (i < s.length() && s.charAt(i) == '%') {
                i++;
                v = v.divide(BigDecimal.valueOf(100), MC);
                // "20% of 150"
                ws();
                if (s.startsWith("of", i)) {
                    i += 2;
                    v = v.multiply(unary(), MC);
                }
            } else if (i < s.length() && s.charAt(i) == '!') {
                i++;
                v = factorial(v);
            } else return v;
        }
    }

    private BigDecimal atom() {
        ws();
        if (i >= s.length()) throw new IllegalArgumentException("Expression ends too early");
        char c = s.charAt(i);
        if (eat('(')) {
            BigDecimal v = expr();
            if (!eat(')')) throw new IllegalArgumentException("Missing ')'");
            return v;
        }
        if (Character.isDigit(c) || c == '.') {
            int st = i;
            while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.' || s.charAt(i) == '_' || s.charAt(i) == ' '
                    && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1)) && i + 3 < s.length() + 1 && thousandsGroup(i))) i++;
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E') && i + 1 < s.length()
                    && (Character.isDigit(s.charAt(i + 1)) || ((s.charAt(i + 1) == '-' || s.charAt(i + 1) == '+') && i + 2 < s.length() && Character.isDigit(s.charAt(i + 2))))) {
                i += 2;
                while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            }
            return new BigDecimal(s.substring(st, i).replace("_", "").replace(" ", ""));
        }
        if (Character.isLetter(c)) {
            int st = i;
            while (i < s.length() && Character.isLetter(s.charAt(i))) i++;
            String name = s.substring(st, i).toLowerCase();
            switch (name) {
                case "pi": case "π": return new BigDecimal("3.141592653589793238462643383279503");
                case "e": return new BigDecimal("2.718281828459045235360287471352662");
                default: break;
            }
            if (!eat('(')) throw new IllegalArgumentException("Unknown name '" + name + "'");
            BigDecimal a = expr();
            BigDecimal b = null;
            if (eat(';') || eat('|')) b = expr();
            if (!eat(')')) throw new IllegalArgumentException("Missing ')' after " + name);
            switch (name) {
                case "sqrt": case "root":
                    if (a.signum() < 0) throw new ArithmeticException("Square root of a negative number");
                    return sqrt(a);
                case "abs": return a.abs();
                case "round": return a.setScale(b == null ? 0 : b.intValueExact(), RoundingMode.HALF_UP);
                case "floor": return a.setScale(0, RoundingMode.FLOOR);
                case "ceil": return a.setScale(0, RoundingMode.CEILING);
                default: throw new IllegalArgumentException("Unknown function '" + name + "'");
            }
        }
        throw new IllegalArgumentException("Unexpected '" + c + "' at position " + (i + 1));
    }

    /** A space inside a number is a thousands separator only before exactly three digits. */
    private boolean thousandsGroup(int at) {
        int j = at + 1, n = 0;
        while (j < s.length() && Character.isDigit(s.charAt(j))) { j++; n++; }
        return n == 3;
    }

    /** Square root to 34 digits (Newton's method; BigDecimal.sqrt is too new for older phones). */
    static BigDecimal sqrt(BigDecimal a) {
        if (a.signum() < 0) throw new ArithmeticException("Square root of a negative number");
        if (a.signum() == 0) return BigDecimal.ZERO;
        MathContext mc = new MathContext(40);
        BigDecimal x = new BigDecimal(Math.sqrt(a.doubleValue()), mc);
        if (x.signum() == 0 || Double.isInfinite(a.doubleValue())) x = a.divide(BigDecimal.valueOf(2), mc);
        BigDecimal two = BigDecimal.valueOf(2);
        for (int k = 0; k < 60; k++) {
            BigDecimal nx = x.add(a.divide(x, mc), mc).divide(two, mc);
            if (nx.compareTo(x) == 0) break;
            x = nx;
        }
        BigDecimal r = x.round(MC);
        // exact squares come out exact
        BigDecimal ri = r.setScale(0, RoundingMode.HALF_UP);
        if (ri.multiply(ri).compareTo(a) == 0) return ri;
        return r;
    }

    private static BigDecimal factorial(BigDecimal v) {
        BigInteger n;
        try {
            n = v.toBigIntegerExact();
        } catch (ArithmeticException ex) {
            throw new ArithmeticException("Factorial needs a whole number");
        }
        if (n.signum() < 0 || n.compareTo(BigInteger.valueOf(5000)) > 0) throw new ArithmeticException("Factorial out of range");
        BigInteger r = BigInteger.ONE;
        for (int k = 2; k <= n.intValue(); k++) r = r.multiply(BigInteger.valueOf(k));
        return new BigDecimal(r);
    }

    private static BigDecimal pow(BigDecimal base, BigDecimal exp) {
        BigDecimal e = exp.stripTrailingZeros();
        if (e.scale() <= 0) {
            int n = e.intValueExact();
            if (Math.abs(n) > 10000) throw new ArithmeticException("Exponent too large");
            return n >= 0 ? base.pow(n, MC) : BigDecimal.ONE.divide(base.pow(-n, MC), MC);
        }
        // fractional power: square roots exactly where possible, otherwise double precision
        if (e.compareTo(new BigDecimal("0.5")) == 0) return sqrt(base);
        if (base.signum() < 0) throw new ArithmeticException("Fractional power of a negative number");
        return new BigDecimal(Math.pow(base.doubleValue(), e.doubleValue()), MathContext.DECIMAL64);
    }
}
