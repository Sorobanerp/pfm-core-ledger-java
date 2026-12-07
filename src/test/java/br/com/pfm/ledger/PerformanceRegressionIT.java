package br.com.pfm.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import br.com.pfm.ledger.adapter.out.PostgresRlsLedgerRepositoryAdapter;
import br.com.pfm.ledger.adapter.out.postgres.PostgresRlsTenantSubscriptionAdapter;
import br.com.pfm.ledger.application.port.out.LedgerEntryRepositoryPort.ConsolidatedBalanceProjection;
import br.com.pfm.ledger.domain.CreditCard;
import br.com.pfm.ledger.domain.InstallmentSchedule;
import br.com.pfm.ledger.domain.LedgerEntry;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.ReceiptReconciliationEngine;
import br.com.pfm.ledger.infrastructure.RlsTenantJdbcInterceptor;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Staff Performance Regression Suite (Camada 5) backed by real PostgreSQL 16 (Testcontainers).
 * Enforces deterministic SQL statement budgets, zero N+1 queries, single {@code set_config} per
 * transaction, keyset pagination Index Scans, and Virtual Threads concurrency safety.
 */
@SpringBootTest
@Testcontainers
class PerformanceRegressionIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("pfm_core_ledger")
            .withUsername("postgres")
            .withPassword("postgres");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "pfm_app_user");
        String ephemeralPw = "perf_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.password", () -> ephemeralPw);
        registry.add("spring.flyway.placeholders.db_app_password", () -> ephemeralPw);

        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
    }

    private static final UUID TENANT_PERF = UUID.fromString("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee");
    private static final UUID ACCOUNT_PERF = UUID.fromString("11111111-eeee-4eee-8eee-111111111111");
    private static final UUID CARD_PERF = UUID.fromString("22222222-eeee-4eee-8eee-222222222222");

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private PostgresRlsLedgerRepositoryAdapter ledgerAdapter;

    private CountingHarness harness;

    @BeforeEach
    void setUp() throws Exception {
        DataSource rawTarget = (dataSource instanceof DelegatingDataSource dds && dds.getTargetDataSource() != null)
                ? dds.getTargetDataSource()
                : dataSource;
        this.harness = new CountingHarness(rawTarget);

        TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status -> {
                    jdbcTemplate.update(
                            "INSERT INTO tenants (id, tenant_id, name, monthly_net_income) VALUES (?, ?, ?, 15000.0000) ON CONFLICT (tenant_id) DO NOTHING",
                            TENANT_PERF, TENANT_PERF, "Perf Benchmark Tenant"
                    );
                    jdbcTemplate.update(
                            "INSERT INTO financial_accounts (id, tenant_id, account_name, institution_code, account_type) VALUES (?, ?, 'Perf Checking', 'PFM', 'CHECKING') ON CONFLICT (id) DO NOTHING",
                            ACCOUNT_PERF, TENANT_PERF
                    );
                    jdbcTemplate.update(
                            "INSERT INTO credit_cards (id, tenant_id, financial_account_id, card_name, card_last_four, credit_limit, available_limit, closing_day, due_day) "
                                    + "VALUES (?, ?, ?, 'Perf Card', '9999', 20000.0000, 20000.0000, 10, 20) ON CONFLICT (id) DO NOTHING",
                            CARD_PERF, TENANT_PERF, ACCOUNT_PERF
                    );
                    return null;
                })
        );
    }

    @Test
    @DisplayName("RLS Zero-Overhead: 3 repository reads inside 1 TX execute set_config EXACTLY ONCE")
    void rlsSetConfigExecutesOncePerTransaction() throws Exception {
        harness.reset();

        TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                harness.txTemplate.execute(status -> {
                    harness.ledgerAdapter.findAllCreditCards();
                    harness.ledgerAdapter.findTenantMonthlyNetIncome(TENANT_PERF);
                    harness.ledgerAdapter.findConsolidatedBalance(TENANT_PERF);
                    return null;
                })
        );

        assertThat(harness.setConfigCount.get())
                .as("set_config must execute exactly once per transaction")
                .isEqualTo(1);
        assertThat(harness.queryCount.get())
                .as("Total SQL statements = 1 set_config + 3 reads")
                .isEqualTo(4);
    }

    @Test
    @DisplayName("RN01 12x Installment Batch: 12 schedules insert in 1 JDBC batch (zero N+1)")
    void installmentSchedulesUseSingleJdbcBatch() throws Exception {
        UUID parentId = UUID.randomUUID();
        TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status -> {
                    ledgerAdapter.save(newEntry(parentId, "idem-inst-" + parentId, LedgerEntry.EntryDirection.DEBIT, "1200.00", Instant.now()));
                    return null;
                })
        );

        List<Money> splits = Money.brl("1200.00").splitIntoInstallments(12);
        List<InstallmentSchedule> schedules = new ArrayList<>(12);
        LocalDate baseDate = LocalDate.of(2026, 5, 20);
        for (int i = 0; i < 12; i++) {
            LocalDate due = baseDate.plusMonths(i);
            schedules.add(new InstallmentSchedule(
                    UUID.randomUUID(),
                    TENANT_PERF,
                    CARD_PERF,
                    parentId,
                    i + 1,
                    12,
                    String.format("%04d-%02d", due.getYear(), due.getMonthValue()),
                    due,
                    splits.get(i),
                    InstallmentSchedule.InstallmentStatus.SCHEDULED
            ));
        }

        harness.reset();
        TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                harness.txTemplate.execute(status -> {
                    harness.ledgerAdapter.saveInstallmentSchedules(schedules);
                    return null;
                })
        );

        assertThat(harness.setConfigCount.get()).isEqualTo(1);
        assertThat(harness.batchExecuteCount.get())
                .as("12 installments must be sent as a single JDBC batch")
                .isEqualTo(1);
        assertThat(harness.queryCount.get())
                .as("Total round-trips <= 2 (1 set_config + 1 batch INSERT)")
                .isLessThanOrEqualTo(2);

        List<InstallmentSchedule> persisted = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status -> ledgerAdapter.findInstallmentSchedulesByParent(parentId))
        );
        assertThat(persisted).hasSize(12);
    }

    @Test
    @DisplayName("RN04 Receipt Items Batch + DISTINCT ON EAN lookup eliminate N+1 completely")
    void receiptItemsBatchAndSingleQueryEanLookup() throws Exception {
        String accessKey = "35260512345678000199650010000001231000000123";
        List<ReceiptReconciliationEngine.ReceiptItem> items = new ArrayList<>();
        List<String> eans = new ArrayList<>();
        Instant issued = Instant.parse("2026-05-01T12:00:00Z");
        for (int i = 1; i <= 10; i++) {
            String ean = "78910001000" + String.format("%02d", i);
            eans.add(ean);
            items.add(new ReceiptReconciliationEngine.ReceiptItem(
                    UUID.randomUUID(), TENANT_PERF, null, accessKey, i,
                    ean, "Item " + i, new BigDecimal("1.0000"), "UN",
                    Money.brl("10.00"), Money.brl("10.00"), issued
            ));
        }

        harness.reset();
        TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                harness.txTemplate.execute(status -> {
                    harness.ledgerAdapter.saveReceiptItems(items);
                    return null;
                })
        );
        assertThat(harness.batchExecuteCount.get()).isEqualTo(1);
        assertThat(harness.queryCount.get()).isLessThanOrEqualTo(2);

        harness.reset();
        Map<String, ReceiptReconciliationEngine.HistoricalEanPrice> prices =
                TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                        harness.txTemplate.execute(status -> harness.ledgerAdapter.findLatestPricesByEan(eans))
                );

        assertThat(prices).hasSize(10);
        assertThat(harness.setConfigCount.get()).isEqualTo(1);
        assertThat(harness.queryCount.get())
                .as("10 EANs must resolve in 1 DISTINCT ON query + 1 set_config (never 10 queries)")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("CQRS Keyset Pagination + Consolidated Balance + EXPLAIN ANALYZE use V5 indexes")
    void keysetPaginationAndExplainAnalyzeIndexes() throws Exception {
        Instant baseTime = Instant.parse("2026-01-01T00:00:00Z");
        TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status -> {
                    for (int i = 0; i < 45; i++) {
                        UUID id = UUID.randomUUID();
                        LedgerEntry.EntryDirection dir = (i % 3 == 0)
                                ? LedgerEntry.EntryDirection.CREDIT
                                : LedgerEntry.EntryDirection.DEBIT;
                        ledgerAdapter.save(newEntry(id, "keyset-" + id, dir, "10.00", baseTime.plusSeconds(i * 10L)));
                    }
                    return null;
                })
        );

        // Page 1 & Page 2 via Keyset Pagination (no duplicates, deterministic order, <= 2 SQL each)
        harness.reset();
        List<LedgerEntry> page1 = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                harness.txTemplate.execute(status -> harness.ledgerAdapter.findPageByKeyset(TENANT_PERF, null, null, 20))
        );
        assertThat(page1).hasSize(20);
        assertThat(harness.queryCount.get()).isLessThanOrEqualTo(2);

        LedgerEntry lastOfPage1 = page1.getLast();
        harness.reset();
        List<LedgerEntry> page2 = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                harness.txTemplate.execute(status -> harness.ledgerAdapter.findPageByKeyset(
                        TENANT_PERF, lastOfPage1.createdAt(), lastOfPage1.id(), 20))
        );
        assertThat(page2).hasSize(20);
        assertThat(harness.queryCount.get()).isLessThanOrEqualTo(2);

        Set<UUID> seen = new HashSet<>();
        page1.forEach(e -> seen.add(e.id()));
        page2.forEach(e -> assertThat(seen.add(e.id())).isTrue());

        // EXPLAIN (ANALYZE, BUFFERS) verifies V5 keyset index is used when seqscan disabled
        String explainPlan = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status -> {
                    jdbcTemplate.execute("SET LOCAL enable_seqscan = off");
                    List<String> lines = jdbcTemplate.queryForList(
                            "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM ledger_entries "
                                    + "WHERE tenant_id = ? AND (created_at, id) < (?, ?) "
                                    + "ORDER BY created_at DESC, id DESC LIMIT 20",
                            String.class,
                            TENANT_PERF,
                            java.sql.Timestamp.from(lastOfPage1.createdAt()),
                            lastOfPage1.id()
                    );
                    return String.join("\n", lines);
                })
        );
        assertThat(explainPlan).contains("idx_ledger_entries_tenant_created_id");

        // Consolidated balance single-query check
        harness.reset();
        ConsolidatedBalanceProjection balance = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_PERF, TENANT_PERF, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                harness.txTemplate.execute(status -> harness.ledgerAdapter.findConsolidatedBalance(TENANT_PERF))
        );
        assertThat(balance.entryCount()).isGreaterThanOrEqualTo(45L);
        assertThat(harness.queryCount.get()).isLessThanOrEqualTo(2);
    }

    @Test
    @DisplayName("Platform Metrics executes in 1 SQL round-trip instead of 6 COUNT queries")
    void platformMetricsSingleQuery() throws Exception {
        harness.reset();
        var metrics = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.platformAdmin(java.util.UUID.randomUUID()), () ->
                harness.txTemplate.execute(status -> harness.subscriptionAdapter.calculatePlatformMetrics())
        );
        assertThat(metrics).isNotNull();
        assertThat(harness.setConfigCount.get()).isEqualTo(1);
        assertThat(harness.queryCount.get())
                .as("Platform metrics must run in 1 SQL query + 1 set_config")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("Java 25 Virtual Threads concurrency: 16 concurrent postings with 0 lost updates")
    void virtualThreadsConcurrentPostingsZeroLostUpdates() throws Exception {
        UUID concurrentTenant = UUID.randomUUID();
        UUID concurrentAccount = UUID.randomUUID();
        TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(concurrentTenant, concurrentTenant, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status -> {
                    jdbcTemplate.update(
                            "INSERT INTO tenants (id, tenant_id, name) VALUES (?, ?, 'VT Tenant') ON CONFLICT (tenant_id) DO NOTHING",
                            concurrentTenant, concurrentTenant
                    );
                    jdbcTemplate.update(
                            "INSERT INTO financial_accounts (id, tenant_id, account_name, institution_code, account_type) VALUES (?, ?, 'VT Account', 'PFM', 'CHECKING')",
                            concurrentAccount, concurrentTenant
                    );
                    return null;
                })
        );

        int threadCount = 16;
        try (ExecutorService vtExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<UUID>> futures = new ArrayList<>(threadCount);
            for (int i = 0; i < threadCount; i++) {
                final int idx = i;
                futures.add(vtExecutor.submit(() -> {
                    assertThat(Thread.currentThread().isVirtual()).isTrue();
                    UUID entryId = UUID.randomUUID();
                    return TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(concurrentTenant, concurrentTenant, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                            transactionTemplate.execute(status -> {
                                ledgerAdapter.save(new LedgerEntry(
                                        entryId, concurrentTenant, concurrentAccount, null,
                                        "MORADIA", "ALUGUEL_CONDOMINIO",
                                        LedgerEntry.EntryDirection.CREDIT, LedgerEntry.EntryType.STANDARD_INCOME,
                                        Money.brl("100.00"), LocalDate.now(), LocalDate.now(),
                                        "VT posting #" + idx, "vt-idem-" + idx, null,
                                        LedgerEntry.ReconciliationStatus.CONCILED, Instant.now()
                                ));
                                return entryId;
                            })
                    );
                }));
            }
            for (Future<UUID> f : futures) {
                assertThat(f.get()).isNotNull();
            }
        }

        ConsolidatedBalanceProjection balance = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(concurrentTenant, concurrentTenant, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status -> ledgerAdapter.findConsolidatedBalance(concurrentTenant))
        );
        assertThat(balance.entryCount()).isEqualTo(threadCount);
        assertThat(balance.totalCredits()).isEqualByComparingTo("1600.0000");
        assertThat(balance.netBalance()).isEqualByComparingTo("1600.0000");
    }

    private LedgerEntry newEntry(
            UUID id,
            String idempotencyKey,
            LedgerEntry.EntryDirection direction,
            String amount,
            Instant createdAt
    ) {
        return new LedgerEntry(
                id,
                TENANT_PERF,
                ACCOUNT_PERF,
                null,
                "MORADIA",
                "ALUGUEL_CONDOMINIO",
                direction,
                direction == LedgerEntry.EntryDirection.CREDIT
                        ? LedgerEntry.EntryType.STANDARD_INCOME
                        : LedgerEntry.EntryType.STANDARD_EXPENSE,
                Money.brl(amount),
                LocalDate.of(2026, 5, 1),
                LocalDate.of(2026, 5, 1),
                "Perf Entry",
                idempotencyKey,
                null,
                LedgerEntry.ReconciliationStatus.CONCILED,
                createdAt
        );
    }

    /**
     * Deterministic JDBC proxy counting every executed SQL statement, {@code set_config} call,
     * and JDBC batch execution against the real PostgreSQL 16 Testcontainer.
     */
    private static final class CountingHarness {
        final AtomicInteger queryCount = new AtomicInteger();
        final AtomicInteger setConfigCount = new AtomicInteger();
        final AtomicInteger batchExecuteCount = new AtomicInteger();
        final TransactionTemplate txTemplate;
        final PostgresRlsLedgerRepositoryAdapter ledgerAdapter;
        final PostgresRlsTenantSubscriptionAdapter subscriptionAdapter;

        CountingHarness(DataSource rawDataSource) {
            DataSource countingDataSource = new DelegatingDataSource(rawDataSource) {
                @Override
                public Connection getConnection() throws java.sql.SQLException {
                    return wrapConnection(obtainTargetDataSource().getConnection());
                }

                @Override
                public Connection getConnection(String username, String password) throws java.sql.SQLException {
                    return wrapConnection(obtainTargetDataSource().getConnection(username, password));
                }
            };
            DataSource rlsWrapped = RlsTenantJdbcInterceptor.wrapDataSource(countingDataSource);
            PlatformTransactionManager txManager = RlsTenantJdbcInterceptor.createRlsTransactionManager(rlsWrapped);
            JdbcTemplate countingJdbcTemplate = new JdbcTemplate(rlsWrapped);
            this.txTemplate = new TransactionTemplate(txManager);
            this.ledgerAdapter = new PostgresRlsLedgerRepositoryAdapter(countingJdbcTemplate);
            this.subscriptionAdapter = new PostgresRlsTenantSubscriptionAdapter(countingJdbcTemplate);
        }

        void reset() {
            queryCount.set(0);
            setConfigCount.set(0);
            batchExecuteCount.set(0);
        }

        private Connection wrapConnection(Connection delegate) {
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[] { Connection.class },
                    (proxy, method, args) -> {
                        Object result = method.invoke(delegate, args);
                        if ("prepareStatement".equals(method.getName()) && result instanceof PreparedStatement ps) {
                            String sql = args != null && args.length > 0 && args[0] instanceof String s ? s : "";
                            return wrapPreparedStatement(ps, sql);
                        }
                        if ("createStatement".equals(method.getName()) && result instanceof Statement st) {
                            return wrapStatement(st);
                        }
                        return result;
                    }
            );
        }

        private PreparedStatement wrapPreparedStatement(PreparedStatement delegate, String sql) {
            return (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(),
                    new Class<?>[] { PreparedStatement.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("execute".equals(name) || "executeQuery".equals(name) || "executeUpdate".equals(name)) {
                            queryCount.incrementAndGet();
                            if (sql.toLowerCase().contains("set_config")) {
                                setConfigCount.incrementAndGet();
                            }
                        } else if ("executeBatch".equals(name)) {
                            queryCount.incrementAndGet();
                            batchExecuteCount.incrementAndGet();
                        }
                        return method.invoke(delegate, args);
                    }
            );
        }

        private Statement wrapStatement(Statement delegate) {
            return (Statement) Proxy.newProxyInstance(
                    Statement.class.getClassLoader(),
                    new Class<?>[] { Statement.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("execute".equals(name) || "executeQuery".equals(name) || "executeUpdate".equals(name)) {
                            queryCount.incrementAndGet();
                            if (args != null && args.length > 0 && args[0] instanceof String s
                                    && s.toLowerCase().contains("set_config")) {
                                setConfigCount.incrementAndGet();
                            }
                        } else if ("executeBatch".equals(name)) {
                            queryCount.incrementAndGet();
                            batchExecuteCount.incrementAndGet();
                        }
                        return method.invoke(delegate, args);
                    }
            );
        }
    }
}
