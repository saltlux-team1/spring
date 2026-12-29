package com.nagalge.domain.knowledge.service;

import java.util.Map;

import com.nagalge.domain.handover.service.CaseCleanup;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import org.neo4j.driver.Driver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

@Component
@Conditional(GraphCaseCleanup.ConfiguredNeo4j.class)
@ConditionalOnProperty(name = "nagalge.neo4j.case-cleanup-enabled", havingValue = "true", matchIfMissing = true)
public class GraphCaseCleanup implements CaseCleanup {

    private static final Logger log = LoggerFactory.getLogger(GraphCaseCleanup.class);

    private final Driver graph;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate readCommitted;

    public GraphCaseCleanup(Driver graph, JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.graph = graph;
        this.jdbc = jdbc;
        this.readCommitted = new TransactionTemplate(transactions);
        this.readCommitted.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readCommitted.setReadOnly(true);
    }

    @Override
    public void clean(Closed event) {
        var scope = new Scope(event.companyId(), event.handoverId());
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Graph cleanup must be registered in the closing transaction");
        }

        // Persist the request before the relational commit so a process restart cannot lose it.
        graph.executableQuery("""
                MERGE (:GraphCleanupTicket {companyId: $companyId, handoverId: $handoverId})
                """).withParameters(parameters(scope)).execute();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                tryCleanup(scope);
            }
        });
    }

    @Scheduled(fixedDelay = 30_000)
    public void retryPending() {
        try {
            var pending = graph.executableQuery("""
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
            Boolean closed = readCommitted.execute(status -> jdbc.queryForObject("""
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
        try (var session = graph.session()) {
            session.executeWriteWithoutResult(tx -> {
                var tickets = tx.run("""
                        MATCH (ticket:GraphCleanupTicket {companyId: $companyId, handoverId: $handoverId})
                        SET ticket.writeVersion = coalesce(ticket.writeVersion, 0) + 1
                        RETURN ticket
                        """, parameters).list();
                if (tickets.isEmpty()) {
                    return;
                }
                tx.run("""
                        MATCH ({companyId: $companyId, handoverId: $handoverId})-[edge]->
                              ({companyId: $companyId, handoverId: $handoverId})
                        DELETE edge
                        """, parameters).consume();
                // Plain DELETE rejects cross-scope relationships and rolls back the entire cleanup.
                tx.run("""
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
