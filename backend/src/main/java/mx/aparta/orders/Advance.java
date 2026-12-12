package mx.aparta.orders;

import java.math.BigDecimal;
import java.math.RoundingMode;
import mx.aparta.shared.ApiProblem;

public final class Advance {
    public static final long LIMIT = 100_000_000;

    private Advance() {}

    public static long calculate(long total, Long fixed, BigDecimal percentage) {
        if (total <= 0 || total > LIMIT || (fixed == null) == (percentage == null)) {
            throw ApiProblem.invalid("Revisa el total y selecciona una forma de calcular el anticipo.");
        }
        long advance;
        if (percentage != null) {
            if (percentage.signum() <= 0 || percentage.compareTo(BigDecimal.valueOf(100)) > 0
                    || percentage.stripTrailingZeros().scale() > 2) {
                throw ApiProblem.invalid("El porcentaje debe estar entre 0.01 y 100.");
            }
            advance = BigDecimal.valueOf(total).multiply(percentage).movePointLeft(2)
                    .setScale(0, RoundingMode.HALF_UP).longValueExact();
        } else {
            advance = fixed;
        }
        if (advance <= 0 || advance > total) {
            throw ApiProblem.invalid("El anticipo debe ser mayor a cero y no superar el total.");
        }
        return advance;
    }
}
