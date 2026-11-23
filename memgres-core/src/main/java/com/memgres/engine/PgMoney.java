package com.memgres.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

/**
 * Wrapper for PostgreSQL money type values.
 *
 * PostgreSQL stores money as an int64 count of the smallest currency unit
 * (cents when lc_monetary is C, which is what the regression suite assumes).
 * Keeping the same representation is what makes the arithmetic agree with
 * cash.c: integer division truncates toward zero, float division rounds with
 * rint (round-half-to-even), and overflow is an int64 range failure. Carrying
 * a BigDecimal of dollars instead lost the low cent on wide integers and made
 * 878.08/11 answer 79.83 where PostgreSQL answers 79.82.
 */
public class PgMoney implements Comparable<PgMoney> {

    // FLOAT8_FITS_IN_INT64 from PG's cash.c: the upper bound is 2^63, which is
    // exactly representable as a double, while the lower bound is -2^63.
    private static final double INT64_HI = 9223372036854775808.0;
    private static final double INT64_LO = -9223372036854775808.0;

    /** lc_monetary=C has two decimal places; the stored cents are dollars scaled by this. */
    private static final int CENTS_SCALE = 2;
    private static final BigDecimal CENTS_PER_DOLLAR = BigDecimal.valueOf(100);

    private final long cents;

    /** Construct directly from an int64 cent count (the result of money arithmetic). */
    public PgMoney(long cents) {
        this.cents = cents;
    }

    /**
     * Construct from a dollar amount, rounding to whole cents the way cash_in
     * does: a discarded third decimal digit of 5 or more rounds away from zero.
     */
    public PgMoney(BigDecimal value) {
        this.cents = dollarsToCents(value);
    }

    private static long dollarsToCents(BigDecimal dollars) {
        BigDecimal scaled;
        try {
            scaled = dollars.multiply(CENTS_PER_DOLLAR).setScale(0, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw inputOutOfRange(dollars);
        }
        try {
            return scaled.longValueExact();
        } catch (ArithmeticException e) {
            throw inputOutOfRange(dollars);
        }
    }

    private static MemgresException inputOutOfRange(BigDecimal value) {
        return new MemgresException(
                "value \"" + value.toPlainString() + "\" is out of range for type money", "22003");
    }

    private static MemgresException moneyOutOfRange() {
        return new MemgresException("money out of range", "22003");
    }

    /** The dollar value, kept for callers that consume a BigDecimal (cash_words, casts). */
    public BigDecimal getValue() {
        return BigDecimal.valueOf(cents, CENTS_SCALE);
    }

    /** The underlying int64 cent count. */
    public long getCents() {
        return cents;
    }

    /** Parse money from string with PG-compatible formats. */
    public static PgMoney parse(String input) {
        String s = input.trim();
        boolean negative = false;
        // Handle parenthetical negation: ($123.45) or (123.45)
        if (s.startsWith("(") && s.endsWith(")")) {
            s = s.substring(1, s.length() - 1).trim();
            negative = true;
        }
        // Handle leading/trailing minus or negative sign
        if (s.startsWith("-")) {
            negative = !negative;
            s = s.substring(1).trim();
        } else if (s.endsWith("-")) {
            negative = !negative;
            s = s.substring(0, s.length() - 1).trim();
        }
        // Strip currency symbol
        if (s.startsWith("$")) s = s.substring(1).trim();
        // Strip thousands separators
        s = s.replace(",", "");
        // PG's cash_in reads digits and separators only — no exponent, no hex, no leading '+'
        if (!s.matches("[0-9]+(\\.[0-9]*)?|\\.[0-9]+")) {
            throw new MemgresException("invalid input syntax for type money: \"" + input + "\"", "22P02");
        }
        try {
            BigDecimal bd = new BigDecimal(s);
            if (negative) bd = bd.negate();
            return new PgMoney(bd);
        } catch (NumberFormatException e) {
            throw new MemgresException("invalid input syntax for type money: \"" + input + "\"", "22P02");
        }
    }

    // ---- Arithmetic with the exact semantics of PostgreSQL's cash.c ----

    /** money + money, overflowing the int64 cent count with PG's error. */
    public PgMoney add(PgMoney other) {
        try {
            return new PgMoney(Math.addExact(cents, other.cents));
        } catch (ArithmeticException e) {
            throw moneyOutOfRange();
        }
    }

    /** money - money, overflowing the int64 cent count with PG's error. */
    public PgMoney subtract(PgMoney other) {
        try {
            return new PgMoney(Math.subtractExact(cents, other.cents));
        } catch (ArithmeticException e) {
            throw moneyOutOfRange();
        }
    }

    /** Unary minus; the most negative money value has no positive counterpart. */
    public PgMoney negate() {
        try {
            return new PgMoney(Math.negateExact(cents));
        } catch (ArithmeticException e) {
            throw moneyOutOfRange();
        }
    }

    /**
     * money * integer: PG's cash_mul_int64 is a checked int64 multiply of the
     * cent counts. No rounding is involved.
     */
    public PgMoney multiplyByInteger(long factor) {
        try {
            return new PgMoney(Math.multiplyExact(cents, factor));
        } catch (ArithmeticException e) {
            throw moneyOutOfRange();
        }
    }

    /**
     * money * float: PG's cash_mul_float8 does rint(cents * f) and rejects NaN
     * and anything outside the int64 range with "money out of range".
     */
    public PgMoney multiplyByFloat(double factor) {
        double res = Math.rint((double) cents * factor);
        if (!(res >= INT64_LO && res < INT64_HI)) throw moneyOutOfRange();
        return new PgMoney((long) res);
    }

    /**
     * money / integer: PG's cash_div_int64 is plain integer division of the
     * cent counts, which truncates toward zero. This is the difference between
     * 878.08/11 = 79.82 (integer) and 79.83 (float).
     */
    public PgMoney divideByInteger(long divisor) {
        if (divisor == 0) throw new MemgresException("division by zero", "22012");
        return new PgMoney(cents / divisor);
    }

    /**
     * money / float: PG's cash_div_float8 does rint(cents / f) with the same
     * range and NaN checks as multiplication. A zero float divisor yields an
     * infinity (or NaN for 0/0) and therefore "money out of range", not the
     * division-by-zero SQLSTATE that an integer divisor gets.
     */
    public PgMoney divideByFloat(double divisor) {
        double res = Math.rint((double) cents / divisor);
        if (!(res >= INT64_LO && res < INT64_HI)) throw moneyOutOfRange();
        return new PgMoney((long) res);
    }

    /** money / money → float8 (PG behavior). */
    public double divideByMoney(PgMoney other) {
        if (other.cents == 0) {
            throw new MemgresException("division by zero", "22012");
        }
        return (double) cents / (double) other.cents;
    }

    /** Kept for older callers; dispatches by the factor's runtime type. */
    public PgMoney multiply(Number factor) {
        if (NumericLimits.isIntegral(factor)) return multiplyByInteger(factor.longValue());
        return multiplyByFloat(factor.doubleValue());
    }

    /** Kept for older callers; dispatches by the divisor's runtime type. */
    public PgMoney divideByNumber(Number divisor) {
        if (NumericLimits.isIntegral(divisor)) return divideByInteger(divisor.longValue());
        return divideByFloat(divisor.doubleValue());
    }

    /** Returns the money-formatted string with '$' prefix and thousands separators. */
    @Override
    public String toString() {
        DecimalFormat df = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US));
        String formatted = df.format(getValue().abs());
        if (cents < 0) {
            return "-$" + formatted;
        }
        return "$" + formatted;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PgMoney)) return false;
        return cents == ((PgMoney) o).cents;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(cents);
    }

    @Override
    public int compareTo(PgMoney other) {
        return Long.compare(cents, other.cents);
    }
}
