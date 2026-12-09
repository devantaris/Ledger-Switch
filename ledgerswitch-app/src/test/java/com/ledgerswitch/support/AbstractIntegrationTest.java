package com.ledgerswitch.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerswitch.ledger.LedgerInvariantChecker;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * Base for tests against a real Postgres. After every test the global money invariants
 * are checked: every journal balances, no payment is captured twice, payment rows agree
 * with the ledger. A test cannot pass while leaving the books inconsistent.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
public abstract class AbstractIntegrationTest {

    @Autowired
    protected LedgerInvariantChecker invariantChecker;

    @AfterEach
    void moneyInvariantsHold() {
        assertThat(invariantChecker.check()).as("ledger invariants").isEmpty();
    }
}
