package mx.aparta.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import mx.aparta.shared.ApiProblem;
import org.junit.jupiter.api.Test;

class AdvanceTest {
    @Test
    void usesIntegerCentsAndHalfUp() {
        assertThat(Advance.calculate(120_000, 60_000L, null)).isEqualTo(60_000);
        assertThat(Advance.calculate(101, null, new BigDecimal("50.00"))).isEqualTo(51);
        assertThat(Advance.calculate(5, null, new BigDecimal("99.99"))).isEqualTo(5);
    }

    @Test
    void enforcesAmountsAndSingleMethod() {
        assertThatThrownBy(() -> Advance.calculate(100, 101L, null)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> Advance.calculate(100, 0L, null)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> Advance.calculate(0, 1L, null)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> Advance.calculate(100, 50L, BigDecimal.TEN)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> Advance.calculate(1, null, new BigDecimal("49.99"))).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> Advance.calculate(100_000_001, 1L, null)).isInstanceOf(ApiProblem.class);
    }
}
