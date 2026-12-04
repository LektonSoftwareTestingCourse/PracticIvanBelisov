package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CardRepositoryPersistenceAdapter.class, CardPersistenceMapperImpl.class, CardExpiryDateMapper.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class CardRepositoryIT {

    @Container
    @ServiceConnection
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository cards;

    @Autowired
    private TransactionTemplate transactions;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void truncateCards() {
        transactions.executeWithoutResult(status -> jdbc.execute("TRUNCATE cards RESTART IDENTITY CASCADE"));
    }

    @Test
    void persistsAllCardFieldsAcrossTransactions() {
        Card card = newCard(uniquePan());

        transactions.executeWithoutResult(status -> cards.create(card));

        transactions.executeWithoutResult(status -> assertThat(cards.findByPan(card.pan()))
                .hasValueSatisfying(found -> assertThat(found)
                        .usingRecursiveComparison()
                        .withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                        .isEqualTo(card)));
    }

    @Test
    void rejectsAnotherActiveCardWithSamePan() {
        Card original = newCard(uniquePan());
        Card duplicate = newCard(original.pan());
        transactions.executeWithoutResult(status -> cards.create(original));

        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> cards.create(duplicate)))
                .isInstanceOf(PanCollisionException.class);

        transactions.executeWithoutResult(status -> assertThat(cards.findByPan(original.pan()))
                .hasValueSatisfying(found -> assertThat(found.id()).isEqualTo(original.id())));
    }

    @Test
    void allowsPanReuseAfterSoftDeletion() {
        Card original = newCard(uniquePan());
        Card replacement = newCard(original.pan());
        transactions.executeWithoutResult(status -> {
            cards.create(original);
            cards.update(original.deleted());
        });
        transactions.executeWithoutResult(status -> assertThat(cards.findByPan(original.pan())).isEmpty());

        transactions.executeWithoutResult(status -> cards.create(replacement));

        transactions.executeWithoutResult(status -> {
            assertThat(cards.findByPan(replacement.pan())).hasValueSatisfying(found -> {
                assertThat(found.id()).isEqualTo(replacement.id());
                assertThat(found.status()).isEqualTo(CardStatus.ACTIVE);
            });
            assertThat(jdbc.queryForObject("SELECT status FROM cards WHERE id = ?", String.class, original.id()))
                    .isEqualTo("DELETED");
        });
    }

    private Card newCard(String pan) {
        return new Card(UUID.randomUUID(), pan, "400000", "TEST CARD", YearMonth.of(2035, 6),
                CardStatus.ACTIVE, "643", BigDecimal.valueOf(50_000), BigDecimal.valueOf(500_000),
                BigDecimal.valueOf(100_000), "ISS001", Instant.parse("2026-01-15T10:20:30Z"));
    }

    private String uniquePan() {
        return String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }
}
