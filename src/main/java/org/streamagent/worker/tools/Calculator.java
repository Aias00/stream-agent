package org.streamagent.worker.tools;

import java.math.*;

/** Arithmetic grammar only: no eval, variables, functions, reflection or process execution. */
public final class Calculator {
    private final String input;
    private int at, operations, depth;

    private Calculator(String input) {
        this.input = input;
    }

    public static String calculate(String expression) {
        if (expression == null || expression.length() > 512)
            throw new IllegalArgumentException("arithmetic input limit");
        var parser = new Calculator(expression);
        var value = parser.expression();
        parser.space();
        if (parser.at != expression.length())
            throw new IllegalArgumentException("invalid arithmetic");
        return value.stripTrailingZeros().toPlainString();
    }

    private BigDecimal expression() {
        var result = term();
        while (true) {
            space();
            if (take('+')) result = bounded(result.add(term(), MathContext.DECIMAL128));
            else if (take('-')) result = bounded(result.subtract(term(), MathContext.DECIMAL128));
            else return result;
        }
    }

    private BigDecimal term() {
        var result = factor();
        while (true) {
            space();
            if (take('*')) result = bounded(result.multiply(factor(), MathContext.DECIMAL128));
            else if (take('/')) result = bounded(result.divide(factor(), MathContext.DECIMAL128));
            else return result;
        }
    }

    private BigDecimal factor() {
        space();
        if (++depth > 24) throw new IllegalArgumentException("arithmetic depth limit");
        try {
            if (take('+')) return factor();
            if (take('-')) return factor().negate();
            if (take('(')) {
                var result = expression();
                space();
                if (!take(')')) throw new IllegalArgumentException("unclosed arithmetic");
                return result;
            }
            int start = at;
            while (at < input.length()
                    && (Character.isDigit(input.charAt(at)) || input.charAt(at) == '.')) at++;
            if (start == at || at - start > 64)
                throw new IllegalArgumentException("invalid arithmetic literal");
            return bounded(new BigDecimal(input.substring(start, at), MathContext.DECIMAL128));
        } finally {
            depth--;
        }
    }

    private BigDecimal bounded(BigDecimal result) {
        if (++operations > 256 || Math.abs(result.scale()) > 256)
            throw new IllegalArgumentException("arithmetic budget exceeded");
        return result;
    }

    private void space() {
        while (at < input.length() && Character.isWhitespace(input.charAt(at))) at++;
    }

    private boolean take(char value) {
        if (at < input.length() && input.charAt(at) == value) {
            at++;
            return true;
        }
        return false;
    }
}
