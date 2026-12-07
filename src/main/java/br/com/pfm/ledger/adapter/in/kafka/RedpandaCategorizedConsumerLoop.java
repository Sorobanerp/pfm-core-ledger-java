package br.com.pfm.ledger.adapter.in.kafka;

import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase.CategorizedEventCommand;
import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.ObservabilityLgpdSanitizer;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Background Virtual-Thread Kafka Consumer loop for {@code tx.categorized} (Redpanda Serverless SASL_SSL).
 * Commits categorized statement transactions into PostgreSQL 16 under strict RLS ({@link TenantContextHolder}).
 */
@Component
public class RedpandaCategorizedConsumerLoop {

    private static final Logger log = LoggerFactory.getLogger(RedpandaCategorizedConsumerLoop.class);

    private final LedgerOperationsUseCase operations;
    private final ObjectMapper objectMapper;
    private final String broker;
    private final String username;
    private final String password;
    private final String saslMechanism;
    private final String securityProtocol;
    private final String groupId;
    private final boolean enabled;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread workerThread;

    public RedpandaCategorizedConsumerLoop(
            LedgerOperationsUseCase operations,
            ObjectMapper objectMapper,
            @Value("${kafka.broker:localhost:19092}") String broker,
            @Value("${kafka.username:}") String username,
            @Value("${kafka.password:}") String password,
            @Value("${kafka.sasl-mechanism:SCRAM-SHA-256}") String saslMechanism,
            @Value("${kafka.security-protocol:SASL_SSL}") String securityProtocol,
            @Value("${kafka.consumer-group:pfm-core-ledger-tx-categorized-v1}") String groupId,
            @Value("${kafka.consumer-enabled:true}") boolean enabled
    ) {
        this.operations = operations;
        this.objectMapper = objectMapper;
        this.broker = broker == null ? "" : broker.trim();
        this.username = username == null ? "" : username.trim();
        this.password = password == null ? "" : password.trim();
        this.saslMechanism = saslMechanism == null || saslMechanism.isBlank() ? "SCRAM-SHA-256" : saslMechanism.trim();
        this.securityProtocol = securityProtocol == null || securityProtocol.isBlank() ? "SASL_SSL" : securityProtocol.trim();
        this.groupId = groupId;
        this.enabled = enabled;
    }

    @PostConstruct
    public void start() {
        if (!enabled || broker.isBlank() || broker.startsWith("localhost") || broker.startsWith("127.0.0.1")) {
            log.info("Redpanda tx.categorized consumer loop disabled (local or broker not configured)");
            return;
        }
        running.set(true);
        workerThread = Thread.ofVirtual().name("redpanda-tx-categorized-consumer").start(this::pollLoop);
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (workerThread != null) {
            workerThread.interrupt();
        }
    }

    private void pollLoop() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "20");
        props.put(ConsumerConfig.FETCH_MAX_BYTES_CONFIG, "1048576");
        props.put(ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG, "262144");
        if (!username.isBlank() && !password.isBlank()) {
            props.put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, securityProtocol);
            props.put(SaslConfigs.SASL_MECHANISM, saslMechanism);
            String loginModule = saslMechanism.toUpperCase().startsWith("SCRAM")
                    ? "org.apache.kafka.common.security.scram.ScramLoginModule"
                    : "org.apache.kafka.common.security.plain.PlainLoginModule";
            props.put(
                    SaslConfigs.SASL_JAAS_CONFIG,
                    "%s required username=\"%s\" password=\"%s\";".formatted(
                            loginModule,
                            username.replace("\"", "\\\""),
                            password.replace("\"", "\\\"")
                    )
            );
        }

        while (running.get()) {
            try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
                consumer.subscribe(List.of(CategorizedTransactionKafkaConsumer.TOPIC_TX_CATEGORIZED));
                log.info("Subscribed to Redpanda topic {} with group {}",
                        CategorizedTransactionKafkaConsumer.TOPIC_TX_CATEGORIZED, groupId);
                while (running.get()) {
                    ConsumerRecords<String, String> records = consumer.poll(Duration.ofSeconds(2));
                    if (records.isEmpty()) {
                        continue;
                    }
                    for (ConsumerRecord<String, String> rec : records) {
                        processRecord(rec);
                    }
                    consumer.commitSync();
                }
            } catch (Exception ex) {
                if (!running.get()) {
                    break;
                }
                log.warn("Redpanda consumer loop error (retrying in 5s): {}",
                        ObservabilityLgpdSanitizer.maskSensitivePii(String.valueOf(ex.getMessage())));
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    public void processRecord(ConsumerRecord<String, String> rec) {
        try {
            JsonNode root = objectMapper.readTree(rec.value());
            UUID tenantId = UUID.fromString(root.path("tenant_id").asText());
            String idempotencyKey = root.path("idempotency_key").asText();
            String cardLast4 = root.path("card_last4").asText(null);
            String description = root.path("merchant_normalized").asText("");
            if (description.isBlank()) {
                description = root.path("raw_description").asText("CATEGORIZED_TX");
            }
            BigDecimal amount = new BigDecimal(root.path("amount").asText("0"));
            String dateStr = root.path("competence_date").asText("");
            if (dateStr.isBlank()) {
                dateStr = root.path("transaction_date").asText("");
            }
            LocalDate competenceDate = dateStr.isBlank() ? LocalDate.now() : LocalDate.parse(dateStr.substring(0, 10));
            String categoryCode = root.path("ledger_category_code").asText(root.path("category_code").asText("OUTROS"));
            String subcategoryCode = root.path("ledger_subcategory_code").asText("NAO_CATEGORIZADO");
            int instCurrent = root.path("installment_current").asInt(1);
            int instTotal = root.path("installment_total").asInt(1);

            String traceparent = null;
            Header tpHeader = rec.headers().lastHeader("traceparent");
            if (tpHeader != null && tpHeader.value() != null) {
                traceparent = new String(tpHeader.value());
            }

            CategorizedEventCommand cmd = new CategorizedEventCommand(
                    idempotencyKey,
                    cardLast4,
                    description,
                    amount,
                    competenceDate,
                    categoryCode,
                    subcategoryCode,
                    instCurrent,
                    instTotal
            );
            String finalTraceparent = traceparent;
            AuthenticatedActorContext kafkaActor = AuthenticatedActorContext.tenantOwner(
                    tenantId, tenantId, AccountHolderType.PF, false);
            TenantContextHolder.callWithActor(kafkaActor, () -> {
                var result = operations.commitCategorizedEvent(tenantId, cmd);
                log.info("Committed tx.categorized event id={} idempotencyKey={} category={}/{} replay={} traceparent={}",
                        result.entry().id(), idempotencyKey, categoryCode, subcategoryCode,
                        result.idempotentReplay(), finalTraceparent);
                return result;
            });
        } catch (Exception ex) {
            log.error("Failed to process tx.categorized record partition={} offset={}: {}",
                    rec.partition(), rec.offset(),
                    ObservabilityLgpdSanitizer.maskSensitivePii(String.valueOf(ex.getMessage())));
        }
    }
}
