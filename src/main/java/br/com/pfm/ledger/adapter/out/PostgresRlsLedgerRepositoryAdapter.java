package br.com.pfm.ledger.adapter.out;

import br.com.pfm.ledger.application.port.out.LedgerEntryRepositoryPort;
import br.com.pfm.ledger.application.port.out.TransactionalOutboxPort;
import br.com.pfm.ledger.domain.CreditCard;
import br.com.pfm.ledger.domain.InstallmentSchedule;
import br.com.pfm.ledger.domain.LedgerEntry;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.ReceiptReconciliationEngine;
import br.com.pfm.ledger.infrastructure.RlsTenantJdbcInterceptor;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Outbound Adapter implementing PostgreSQL RLS-aware persistence for {@link LedgerEntry},
 * {@link InstallmentSchedule}, {@link CreditCard}, {@code receipt_items}, and the ACID
 * Transactional Outbox table {@code outbox_events} (ADR-005 & ADR-006).
 * Explicitly enforces {@code SET LOCAL app.current_tenant_id = '<uuid>'} before every operation.
 */
@Repository
public class PostgresRlsLedgerRepositoryAdapter implements LedgerEntryRepositoryPort, TransactionalOutboxPort {

    private final JdbcTemplate jdbcTemplate;
    private final JdbcClient jdbcClient;

    public PostgresRlsLedgerRepositoryAdapter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.jdbcClient = JdbcClient.create(jdbcTemplate);
    }

    private void enforceRlsTenantSession() {
        RlsTenantJdbcInterceptor.ensureTransactionRlsContext(jdbcTemplate);
    }

    @Override
    public boolean isTenantCryptoShredded(UUID tenantId) {
        if (tenantId == null) {
            return false;
        }
        enforceRlsTenantSession();
        List<String> statuses = jdbcTemplate.queryForList(
                "SELECT status FROM public.tenants WHERE tenant_id = ?",
                String.class,
                tenantId
        );
        return !statuses.isEmpty() && ("CRYPTO_SHREDDED".equalsIgnoreCase(statuses.getFirst())
                || "SHREDDED".equalsIgnoreCase(statuses.getFirst()));
    }

    private void assertCurrentTenantNotShredded() {
        TenantContextHolder.getTenantId().ifPresent(tenantId -> {
            if (isTenantCryptoShredded(tenantId)) {
                throw new IllegalStateException("Tenant " + tenantId + " is CRYPTO_SHREDDED; ledger access denied");
            }
        });
    }

    @Override
    public LedgerEntry save(LedgerEntry entry) {
        enforceRlsTenantSession();
        final String sql = """
                INSERT INTO ledger_entries (
                    id, tenant_id, account_id, credit_card_id,
                    category_code, subcategory_code, direction, entry_type,
                    amount, currency, competence_date, cash_date,
                    description, idempotency_key, original_transaction_id,
                    reconciliation_status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        jdbcTemplate.update(
                sql,
                entry.id(),
                entry.tenantId(),
                entry.accountId(),
                entry.creditCardId(),
                entry.categoryCode(),
                entry.subcategoryCode(),
                entry.direction().name(),
                entry.entryType().name(),
                entry.amount().amount(),
                entry.amount().currency(),
                Date.valueOf(entry.competenceDate()),
                entry.cashDate() != null ? Date.valueOf(entry.cashDate()) : null,
                entry.description(),
                entry.idempotencyKey(),
                entry.originalTransactionId(),
                entry.reconciliationStatus().name(),
                Timestamp.from(entry.createdAt())
        );
        return entry;
    }

    @Override
    public Optional<LedgerEntry> findById(UUID id) {
        enforceRlsTenantSession();
        assertCurrentTenantNotShredded();
        final String sql = "SELECT * FROM ledger_entries WHERE id = ?";
        List<LedgerEntry> results = jdbcTemplate.query(sql, LEDGER_ENTRY_ROW_MAPPER, id);
        return results.stream().findFirst();
    }

    @Override
    public Optional<LedgerEntry> findByIdempotencyKey(String idempotencyKey) {
        enforceRlsTenantSession();
        final String sql = "SELECT * FROM ledger_entries WHERE idempotency_key = ?";
        List<LedgerEntry> results = jdbcTemplate.query(sql, LEDGER_ENTRY_ROW_MAPPER, idempotencyKey);
        return results.stream().findFirst();
    }

    @Override
    public LedgerEntry updateReconciliationStatus(UUID entryId, LedgerEntry.ReconciliationStatus status) {
        enforceRlsTenantSession();
        final String sql = "UPDATE ledger_entries SET reconciliation_status = ? WHERE id = ?";
        jdbcTemplate.update(sql, status.name(), entryId);
        return findById(entryId).orElseThrow(() -> new IllegalStateException("LedgerEntry not found: " + entryId));
    }

    @Override
    public void saveInstallmentSchedules(List<InstallmentSchedule> schedules) {
        if (schedules == null || schedules.isEmpty()) {
            return;
        }
        enforceRlsTenantSession();
        final String sql = """
                INSERT INTO installment_schedules (
                    id, tenant_id, credit_card_id, parent_ledger_entry_id,
                    installment_number, total_installments, competence_month,
                    due_date, amount, status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO NOTHING
                """;
        Timestamp nowTs = Timestamp.from(Instant.now());
        jdbcTemplate.batchUpdate(sql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                InstallmentSchedule s = schedules.get(i);
                ps.setObject(1, s.id());
                ps.setObject(2, s.tenantId());
                ps.setObject(3, s.creditCardId());
                ps.setObject(4, s.parentLedgerEntryId());
                ps.setInt(5, s.installmentNumber());
                ps.setInt(6, s.totalInstallments());
                ps.setString(7, s.competenceMonth());
                ps.setDate(8, Date.valueOf(s.dueDate()));
                ps.setBigDecimal(9, s.amount().amount());
                ps.setString(10, s.status().name());
                ps.setTimestamp(11, nowTs);
            }

            @Override
            public int getBatchSize() {
                return schedules.size();
            }
        });
    }

    @Override
    public List<InstallmentSchedule> findInstallmentSchedulesByMonth(String competenceMonth) {
        enforceRlsTenantSession();
        final String sql = """
                SELECT * FROM installment_schedules
                WHERE competence_month = ?
                ORDER BY installment_number ASC
                """;
        return jdbcTemplate.query(sql, INSTALLMENT_SCHEDULE_ROW_MAPPER, competenceMonth);
    }

    @Override
    public List<InstallmentSchedule> findAllInstallmentSchedules() {
        enforceRlsTenantSession();
        final String sql = "SELECT * FROM installment_schedules ORDER BY competence_month ASC, installment_number ASC";
        return jdbcTemplate.query(sql, INSTALLMENT_SCHEDULE_ROW_MAPPER);
    }

    @Override
    public void saveReceiptItems(List<ReceiptReconciliationEngine.ReceiptItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        enforceRlsTenantSession();
        final String sql = """
                INSERT INTO receipt_items (
                    id, tenant_id, ledger_entry_id, access_key, item_sequence,
                    ean, description, quantity, unit_of_measure, unit_price,
                    total_price, issued_at, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO NOTHING
                """;
        Timestamp nowTs = Timestamp.from(Instant.now());
        jdbcTemplate.batchUpdate(sql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                ReceiptReconciliationEngine.ReceiptItem item = items.get(i);
                ps.setObject(1, item.id());
                ps.setObject(2, item.tenantId());
                ps.setObject(3, item.ledgerEntryId());
                ps.setString(4, item.accessKey());
                ps.setInt(5, item.itemSequence());
                ps.setString(6, item.ean());
                ps.setString(7, item.description());
                ps.setBigDecimal(8, item.quantity());
                ps.setString(9, item.unitOfMeasure());
                ps.setBigDecimal(10, item.unitPrice().amount());
                ps.setBigDecimal(11, item.totalPrice().amount());
                ps.setTimestamp(12, Timestamp.from(item.issuedAt()));
                ps.setTimestamp(13, nowTs);
            }

            @Override
            public int getBatchSize() {
                return items.size();
            }
        });
    }

    @Override
    public Map<String, ReceiptReconciliationEngine.HistoricalEanPrice> findLatestPricesByEan(List<String> eans) {
        if (eans == null || eans.isEmpty()) {
            return Map.of();
        }
        enforceRlsTenantSession();
        String[] eanArray = eans.stream().distinct().toArray(String[]::new);
        final String sql = """
                SELECT DISTINCT ON (ean) ean, description, unit_price, issued_at
                FROM receipt_items
                WHERE ean = ANY(?)
                ORDER BY ean, issued_at DESC
                """;
        Map<String, ReceiptReconciliationEngine.HistoricalEanPrice> result = new HashMap<>(eanArray.length);
        jdbcTemplate.query(
                con -> {
                    PreparedStatement ps = con.prepareStatement(sql);
                    Array pgArray = con.createArrayOf("text", eanArray);
                    ps.setArray(1, pgArray);
                    return ps;
                },
                rs -> {
                    String ean = rs.getString("ean");
                    result.put(ean, new ReceiptReconciliationEngine.HistoricalEanPrice(
                            ean,
                            rs.getString("description"),
                            Money.brl(rs.getBigDecimal("unit_price")),
                            rs.getTimestamp("issued_at").toInstant().atZone(ZoneOffset.UTC).toLocalDate(),
                            "Histórico Tenant"
                    ));
                }
        );
        return result;
    }

    @Override
    public List<CreditCard> findAllCreditCards() {
        enforceRlsTenantSession();
        final String sql = "SELECT * FROM credit_cards ORDER BY card_name ASC";
        return jdbcTemplate.query(sql, CREDIT_CARD_ROW_MAPPER);
    }

    @Override
    public Optional<CreditCard> findCreditCardById(UUID cardId) {
        enforceRlsTenantSession();
        final String sql = "SELECT * FROM credit_cards WHERE id = ?";
        return jdbcTemplate.query(sql, CREDIT_CARD_ROW_MAPPER, cardId).stream().findFirst();
    }

    @Override
    public Money findTenantMonthlyNetIncome(UUID tenantId) {
        enforceRlsTenantSession();
        final String sql = "SELECT monthly_net_income, base_currency FROM tenants WHERE tenant_id = ?";
        List<Money> list = jdbcTemplate.query(
                sql,
                (rs, rowNum) -> Money.of(rs.getBigDecimal("monthly_net_income"), rs.getString("base_currency")),
                tenantId
        );
        return list.isEmpty() ? Money.zeroBrl() : list.getFirst();
    }

    @Override
    public UUID ensureTenantAndDefaultAccount(UUID tenantId) {
        enforceRlsTenantSession();
        jdbcTemplate.update(
                "INSERT INTO tenants (id, tenant_id, name) VALUES (?, ?, ?) ON CONFLICT (tenant_id) DO NOTHING",
                tenantId,
                tenantId,
                "Tenant " + tenantId.toString().substring(0, 8)
        );
        List<UUID> existing = jdbcTemplate.query(
                "SELECT id FROM financial_accounts ORDER BY created_at ASC LIMIT 1",
                (rs, rowNum) -> rs.getObject("id", UUID.class)
        );
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        UUID accountId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO financial_accounts (id, tenant_id, account_name, institution_code, account_type) VALUES (?, ?, ?, ?, ?)",
                accountId,
                tenantId,
                "Conta Corrente Principal",
                "PFM",
                "CHECKING"
        );
        return accountId;
    }

    @Override
    public CreditCard saveCreditCard(CreditCard card) {
        enforceRlsTenantSession();
        jdbcTemplate.update(
                """
                INSERT INTO credit_cards (
                    id, tenant_id, financial_account_id, card_name, card_last_four,
                    credit_limit, available_limit, closing_day, due_day
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                card.id(),
                card.tenantId(),
                card.financialAccountId(),
                card.cardName(),
                card.cardLastFour(),
                card.creditLimit().amount(),
                card.availableLimit().amount(),
                card.closingDay(),
                card.dueDay()
        );
        return card;
    }

    @Override
    public Optional<CreditCard> findCreditCardByLastFour(String lastFour) {
        enforceRlsTenantSession();
        return jdbcTemplate.query(
                "SELECT * FROM credit_cards WHERE card_last_four = ? ORDER BY created_at ASC LIMIT 1",
                CREDIT_CARD_ROW_MAPPER,
                lastFour
        ).stream().findFirst();
    }

    @Override
    public void updateCreditCardAvailableLimit(UUID cardId, Money newAvailableLimit) {
        enforceRlsTenantSession();
        jdbcTemplate.update(
                "UPDATE credit_cards SET available_limit = ? WHERE id = ?",
                newAvailableLimit.amount(),
                cardId
        );
    }

    @Override
    public void updateTenantMonthlyNetIncome(UUID tenantId, Money monthlyNetIncome) {
        enforceRlsTenantSession();
        jdbcTemplate.update(
                "UPDATE tenants SET monthly_net_income = ? WHERE tenant_id = ?",
                monthlyNetIncome.amount(),
                tenantId
        );
    }

    @Override
    public boolean receiptExistsByAccessKey(String accessKey) {
        enforceRlsTenantSession();
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM receipt_items WHERE access_key = ?",
                Integer.class,
                accessKey
        );
        return count != null && count > 0;
    }

    @Override
    public List<InstallmentSchedule> findInstallmentSchedulesByParent(UUID parentLedgerEntryId) {
        enforceRlsTenantSession();
        return jdbcTemplate.query(
                "SELECT * FROM installment_schedules WHERE parent_ledger_entry_id = ? ORDER BY installment_number ASC",
                INSTALLMENT_SCHEDULE_ROW_MAPPER,
                parentLedgerEntryId
        );
    }

    @Override
    public Optional<String> findLevel1ByLevel2(String level2Code) {
        return jdbcTemplate.query(
                "SELECT level1_code FROM categories WHERE level2_code = ?",
                (rs, rowNum) -> rs.getString("level1_code"),
                level2Code
        ).stream().findFirst();
    }

    @Override
    public Optional<String> findFirstLevel2ByLevel1(String level1Code) {
        return jdbcTemplate.query(
                "SELECT level2_code FROM categories WHERE level1_code = ? ORDER BY level2_code ASC LIMIT 1",
                (rs, rowNum) -> rs.getString("level2_code"),
                level1Code
        ).stream().findFirst();
    }

    @Override
    public List<LedgerEntry> findAll() {
        enforceRlsTenantSession();
        assertCurrentTenantNotShredded();
        // PostgreSQL Row-Level Security (RLS) enforces strict tenant isolation at the database engine level.
        final String sql = "SELECT * FROM ledger_entries ORDER BY competence_date DESC, created_at DESC";
        return jdbcTemplate.query(sql, LEDGER_ENTRY_ROW_MAPPER);
    }

    @Override
    public List<LedgerEntry> findByCompetenceDateBetween(LocalDate startInclusive, LocalDate endInclusive) {
        enforceRlsTenantSession();
        assertCurrentTenantNotShredded();
        final String sql = """
                SELECT * FROM ledger_entries
                WHERE competence_date BETWEEN ? AND ?
                ORDER BY competence_date ASC, created_at ASC
                """;
        return jdbcTemplate.query(
                sql,
                LEDGER_ENTRY_ROW_MAPPER,
                Date.valueOf(startInclusive),
                Date.valueOf(endInclusive)
        );
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerEntry> findPageByKeyset(UUID tenantId, Instant cursorCreatedAt, UUID cursorId, int limit) {
        enforceRlsTenantSession();
        int safeLimit = Math.clamp(limit, 1, 200);
        if (cursorCreatedAt == null || cursorId == null) {
            final String firstPageSql = """
                    SELECT * FROM ledger_entries
                    WHERE tenant_id = :tenantId
                    ORDER BY created_at DESC, id DESC
                    LIMIT :limit
                    """;
            return jdbcClient.sql(firstPageSql)
                    .param("tenantId", tenantId)
                    .param("limit", safeLimit)
                    .query(LEDGER_ENTRY_ROW_MAPPER)
                    .list();
        }
        final String nextPageSql = """
                SELECT * FROM ledger_entries
                WHERE tenant_id = :tenantId
                  AND (created_at, id) < (:cursorCreatedAt, :cursorId)
                ORDER BY created_at DESC, id DESC
                LIMIT :limit
                """;
        return jdbcClient.sql(nextPageSql)
                .param("tenantId", tenantId)
                .param("cursorCreatedAt", Timestamp.from(cursorCreatedAt))
                .param("cursorId", cursorId)
                .param("limit", safeLimit)
                .query(LEDGER_ENTRY_ROW_MAPPER)
                .list();
    }

    @Override
    @Transactional(readOnly = true)
    public ConsolidatedBalanceProjection findConsolidatedBalance(UUID tenantId) {
        enforceRlsTenantSession();
        final String sql = """
                SELECT
                    COALESCE(SUM(amount) FILTER (WHERE direction = 'CREDIT'), 0.0000) AS total_credits,
                    COALESCE(SUM(amount) FILTER (WHERE direction = 'DEBIT'), 0.0000)  AS total_debits,
                    COUNT(*)                                                          AS entry_count
                FROM ledger_entries
                WHERE tenant_id = :tenantId
                """;
        return jdbcClient.sql(sql)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> new ConsolidatedBalanceProjection(
                        rs.getBigDecimal("total_credits").setScale(Money.SCALE, Money.ROUNDING_MODE),
                        rs.getBigDecimal("total_debits").setScale(Money.SCALE, Money.ROUNDING_MODE),
                        rs.getLong("entry_count")
                ))
                .single();
    }

    @Override
    public void appendOutboxEvent(
            UUID tenantId,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            String idempotencyKey,
            String payloadJson
    ) {
        appendOutboxEvent(tenantId, aggregateType, aggregateId, eventType, Money.zeroBrl(), idempotencyKey, payloadJson);
    }

    @Override
    public void appendOutboxEvent(
            UUID tenantId,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            Money monetaryAmount,
            String idempotencyKey,
            String payloadJson
    ) {
        enforceRlsTenantSession();
        final String sql = """
                INSERT INTO outbox_events (
                    id, tenant_id, aggregate_type, aggregate_id,
                    event_type, monetary_amount, idempotency_key, payload, status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?,
                    CASE WHEN jsonb_typeof(?::jsonb) = 'object'
                         THEN ?::jsonb || jsonb_build_object('metadata',
                              COALESCE((?::jsonb) -> 'metadata', '{}'::jsonb)
                              || jsonb_build_object('trace_id', ?::text, 'traceparent', ?::text))
                         ELSE ?::jsonb END,
                    'PENDING', ?)
                """;
        // US-OBS-01: event metadata.trace_id / traceparent propagate the current W3C trace into the outbox
        final String traceparent = br.com.pfm.ledger.infrastructure.TraceContext.currentTraceparent();
        final String traceId = traceparent.split("-")[1];
        jdbcTemplate.update(
                sql,
                UUID.randomUUID(),
                tenantId,
                aggregateType,
                aggregateId,
                eventType,
                monetaryAmount != null ? monetaryAmount.amount() : BigDecimal.ZERO.setScale(4),
                idempotencyKey,
                payloadJson, payloadJson, payloadJson, traceId, traceparent, payloadJson,
                Timestamp.from(Instant.now())
        );
    }

    @Override
    public List<OutboxEventRecord> findPendingEvents(int limit) {
        enforceRlsTenantSession();
        final String sql = """
                SELECT id, tenant_id, aggregate_type, aggregate_id, event_type,
                       monetary_amount, idempotency_key, payload::text AS payload_json,
                       status, created_at, published_at
                FROM outbox_events
                WHERE status = 'PENDING'
                ORDER BY created_at ASC
                LIMIT ?
                """;
        return jdbcTemplate.query(sql, OUTBOX_ROW_MAPPER, limit);
    }

    @Override
    public void markEventPublished(UUID eventId, Instant publishedAt) {
        enforceRlsTenantSession();
        final String sql = """
                UPDATE outbox_events
                SET status = 'PUBLISHED', published_at = ?
                WHERE id = ?
                """;
        jdbcTemplate.update(sql, Timestamp.from(publishedAt), eventId);
    }

    private static final RowMapper<LedgerEntry> LEDGER_ENTRY_ROW_MAPPER = new RowMapper<>() {
        @Override
        public LedgerEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
            Date cashDateSql = rs.getDate("cash_date");
            return new LedgerEntry(
                    rs.getObject("id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getObject("account_id", UUID.class),
                    rs.getObject("credit_card_id", UUID.class),
                    rs.getString("category_code"),
                    rs.getString("subcategory_code"),
                    LedgerEntry.EntryDirection.valueOf(rs.getString("direction")),
                    LedgerEntry.EntryType.valueOf(rs.getString("entry_type")),
                    Money.of(rs.getBigDecimal("amount"), rs.getString("currency")),
                    rs.getDate("competence_date").toLocalDate(),
                    cashDateSql != null ? cashDateSql.toLocalDate() : null,
                    rs.getString("description"),
                    rs.getString("idempotency_key"),
                    rs.getObject("original_transaction_id", UUID.class),
                    LedgerEntry.ReconciliationStatus.valueOf(rs.getString("reconciliation_status")),
                    rs.getTimestamp("created_at").toInstant()
            );
        }
    };

    private static final RowMapper<InstallmentSchedule> INSTALLMENT_SCHEDULE_ROW_MAPPER = (rs, rowNum) ->
            new InstallmentSchedule(
                    rs.getObject("id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getObject("credit_card_id", UUID.class),
                    rs.getObject("parent_ledger_entry_id", UUID.class),
                    rs.getInt("installment_number"),
                    rs.getInt("total_installments"),
                    rs.getString("competence_month"),
                    rs.getDate("due_date").toLocalDate(),
                    Money.brl(rs.getBigDecimal("amount")),
                    InstallmentSchedule.InstallmentStatus.valueOf(rs.getString("status"))
            );

    private static final RowMapper<CreditCard> CREDIT_CARD_ROW_MAPPER = (rs, rowNum) ->
            new CreditCard(
                    rs.getObject("id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getObject("financial_account_id", UUID.class),
                    rs.getString("card_name"),
                    rs.getString("card_last_four"),
                    Money.brl(rs.getBigDecimal("credit_limit")),
                    Money.brl(rs.getBigDecimal("available_limit")),
                    rs.getInt("closing_day"),
                    rs.getInt("due_day")
            );

    private static final RowMapper<OutboxEventRecord> OUTBOX_ROW_MAPPER = (rs, rowNum) -> {
        Timestamp pubTs = rs.getTimestamp("published_at");
        return new OutboxEventRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("aggregate_type"),
                rs.getObject("aggregate_id", UUID.class),
                rs.getString("event_type"),
                Money.brl(rs.getBigDecimal("monetary_amount")),
                rs.getString("idempotency_key"),
                rs.getString("payload_json"),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                pubTs != null ? pubTs.toInstant() : null
        );
    };
}
