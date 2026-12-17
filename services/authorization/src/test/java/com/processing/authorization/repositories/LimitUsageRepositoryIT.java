package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LimitUsageRepositoryIT {

    private static final LocalDate USAGE_DATE = LocalDate.of(2026, 6, 15);
    private static final BigDecimal DAILY_LIMIT = BigDecimal.valueOf(1_000);
    private static final BigDecimal MONTHLY_LIMIT = BigDecimal.valueOf(10_000);

    @Container
    @ServiceConnection
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository limits;

    @Autowired
    private TransactionTemplate transactions;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void truncateLimitUsage() {
        transactions.executeWithoutResult(status -> jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE"));
    }

    @Test
    void insertsFirstUsage() {
        String pan = uniquePan();

        int updated = upsert(pan, USAGE_DATE, 250, DAILY_LIMIT, MONTHLY_LIMIT);

        assertThat(updated).isEqualTo(1);
        assertSingleUsage(pan, USAGE_DATE, 250, 250);
    }

    @Test
    void addsToExistingUsageOnConflict() {
        String pan = uniquePan();
        assertThat(upsert(pan, USAGE_DATE, 400, DAILY_LIMIT, MONTHLY_LIMIT)).isEqualTo(1);

        int updated = upsert(pan, USAGE_DATE, 600, DAILY_LIMIT, MONTHLY_LIMIT);

        assertThat(updated).isEqualTo(1);
        assertSingleUsage(pan, USAGE_DATE, 1_000, 1_000);
    }

    @Test
    void keepsExistingUsageWhenDailyLimitWouldBeExceeded() {
        String pan = uniquePan();
        assertThat(upsert(pan, USAGE_DATE, 1_000, DAILY_LIMIT, MONTHLY_LIMIT)).isEqualTo(1);

        int updated = upsert(pan, USAGE_DATE, 1, DAILY_LIMIT, MONTHLY_LIMIT);

        assertThat(updated).isZero();
        assertSingleUsage(pan, USAGE_DATE, 1_000, 1_000);
    }

    @Test
    void rejectsFirstInsertWhenAmountExceedsDailyLimit() {
        String pan = uniquePan();

        int updated = upsert(pan, USAGE_DATE, 1_001, DAILY_LIMIT, MONTHLY_LIMIT);

        assertThat(updated).isZero();
        transactions.executeWithoutResult(status -> assertThat(limits.findAll()).isEmpty());
    }

    @Test
    void tracksMonthlyUsageAcrossDaysAndEnforcesMonthlyLimit() {
        String pan = uniquePan();
        BigDecimal monthlyLimit = BigDecimal.valueOf(1_500);
        LocalDate nextDay = USAGE_DATE.plusDays(1);
        LocalDate nextMonth = LocalDate.of(2026, 7, 1);

        assertThat(upsert(pan, USAGE_DATE, 1_000, DAILY_LIMIT, monthlyLimit)).isEqualTo(1);
        assertThat(upsert(pan, nextDay, 500, DAILY_LIMIT, monthlyLimit)).isEqualTo(1);
        assertThat(upsert(pan, nextDay, 1, DAILY_LIMIT, monthlyLimit)).isZero();
        assertThat(upsert(pan, nextMonth, 400, DAILY_LIMIT, monthlyLimit)).isEqualTo(1);

        transactions.executeWithoutResult(status -> {
            var byDate = limits.findAll().stream()
                    .collect(Collectors.toMap(LimitUsage::getUsageDate, Function.identity()));
            assertThat(byDate).containsOnlyKeys(USAGE_DATE, nextDay, nextMonth);
            assertThat(byDate.get(nextDay).getDailyAmount()).isEqualByComparingTo(BigDecimal.valueOf(500));
            assertThat(byDate.get(nextDay).getMonthlyAmount()).isEqualByComparingTo(BigDecimal.valueOf(1_500));
            assertThat(byDate.get(nextMonth).getDailyAmount()).isEqualByComparingTo(BigDecimal.valueOf(400));
            assertThat(byDate.get(nextMonth).getMonthlyAmount()).isEqualByComparingTo(BigDecimal.valueOf(400));
        });
    }

    private int upsert(String pan, LocalDate date, long amount, BigDecimal dailyLimit, BigDecimal monthlyLimit) {
        return transactions.execute(status -> limits.upsertLimitUsage(
                pan, date, BigDecimal.valueOf(amount), dailyLimit, monthlyLimit));
    }

    private void assertSingleUsage(String pan, LocalDate date, long expectedDaily, long expectedMonthly) {
        transactions.executeWithoutResult(status -> assertThat(limits.findAll()).singleElement().satisfies(usage -> {
            assertThat(usage.getPan()).isEqualTo(pan);
            assertThat(usage.getUsageDate()).isEqualTo(date);
            assertThat(usage.getDailyAmount()).isEqualByComparingTo(BigDecimal.valueOf(expectedDaily));
            assertThat(usage.getMonthlyAmount()).isEqualByComparingTo(BigDecimal.valueOf(expectedMonthly));
        }));
    }

    private String uniquePan() {
        return String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }
}
