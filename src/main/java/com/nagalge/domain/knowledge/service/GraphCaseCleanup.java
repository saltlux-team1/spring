package com.nagalge.domain.knowledge.service;

import java.util.Map;

import com.nagalge.domain.handover.service.CaseCleanup;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/** JOB-09 종료가 확정된 인수인계 건의 지식그래프를 정리한다. */
@Slf4j
@Component
@Conditional(GraphCaseCleanup.ConfiguredNeo4j.class)
@ConditionalOnProperty(name = "nagalge.neo4j.case-cleanup-enabled", havingValue = "true", matchIfMissing = true)
public class GraphCaseCleanup implements CaseCleanup {

    private static final long RETRY_DELAY_MILLIS = 30_000;

    private final Driver driver;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate readCommittedTransaction;

    public GraphCaseCleanup(
            Driver driver,
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager
    ) {
        this.driver = driver;
        this.jdbcTemplate = jdbcTemplate;
        this.readCommittedTransaction = new TransactionTemplate(transactionManager);
        this.readCommittedTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readCommittedTransaction.setReadOnly(true);
    }

    @Override
    public void clean(Closed event) {
        var scope = new Scope(event.companyId(), event.handoverId());
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Graph cleanup must be registered in the closing transaction");
        }

        // 종료 커밋 직후 서버가 멈춰도 재시도할 수 있게 그래프에 먼저 요청을 남긴다.
        driver.executableQuery("""
                MERGE (:GraphCleanupTicket {companyId: $companyId, handoverId: $handoverId})
                """).withParameters(parameters(scope)).execute();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                tryCleanup(scope);
            }
        });
    }

    @Scheduled(fixedDelay = RETRY_DELAY_MILLIS)
    public void retryPending() {
        try {
            var pending = driver.executableQuery("""
                    MATCH (ticket:GraphCleanupTicket)
                    RETURN ticket.companyId AS companyId, ticket.handoverId AS handoverId
                    """).execute().records();
            for (var ticket : pending) {
                tryCleanup(new Scope(ticket.get("companyId").asString(), ticket.get("handoverId").asString()));
            }
        } catch (RuntimeException failure) {
            log.warn("Could not read pending graph cleanups", failure);
        }
    }

    private void tryCleanup(Scope scope) {
        try {
            Boolean closed = readCommittedTransaction.execute(status -> jdbcTemplate.queryForObject("""
                    SELECT NOT EXISTS (SELECT 1 FROM handovers WHERE company_id = ? AND id = ?)
                    """, Boolean.class, Long.valueOf(scope.companyId()), Long.valueOf(scope.handoverId())));
            if (Boolean.TRUE.equals(closed)) {
                deleteTicketAndGraph(scope);
            }
        } catch (RuntimeException failure) {
            log.warn("Graph cleanup will be retried for company {} handover {}",
                    scope.companyId(), scope.handoverId(), failure);
        }
    }

    private void deleteTicketAndGraph(Scope scope) {
        var parameters = parameters(scope);
        try (var session = driver.session()) {
            session.executeWriteWithoutResult(transaction -> {
                var tickets = transaction.run("""
                        MATCH (ticket:GraphCleanupTicket {companyId: $companyId, handoverId: $handoverId})
                        SET ticket.writeVersion = coalesce(ticket.writeVersion, 0) + 1
                        RETURN ticket
                        """, parameters).list();
                if (tickets.isEmpty()) {
                    return;
                }
                transaction.run("""
                        MATCH ({companyId: $companyId, handoverId: $handoverId})-[edge]->
                              ({companyId: $companyId, handoverId: $handoverId})
                        DELETE edge
                        """, parameters).consume();
                // 다른 건과 연결된 노드는 DELETE가 거절하도록 해 정리 전체를 되돌린다.
                transaction.run("""
                        MATCH (node {companyId: $companyId, handoverId: $handoverId})
                        DELETE node
                        """, parameters).consume();
            });
        }
    }

    private static Map<String, Object> parameters(Scope scope) {
        return Map.of("companyId", scope.companyId(), "handoverId", scope.handoverId());
    }

    static class ConfiguredNeo4j implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var environment = context.getEnvironment();
            return StringUtils.hasText(environment.getProperty("NEO4J_URI"))
                    || StringUtils.hasText(environment.getProperty("SPRING_NEO4J_URI"));
        }
    }
}
