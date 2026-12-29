package com.flowforge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Opt-in synthetic, shared sandbox. The public marker is NOT an API credential.
 * Writes enter only through the fixed server-side presets, with a DB-serialized budget.
 */
@Component
public class DemoWorkspace {
    static final String MARKER = "public-demo";
    static final UUID TEAM = UUID.fromString("f059f047-916b-4ba1-9a11-86c411f10001");
    static final UUID USER = UUID.fromString("f059f047-916b-4ba1-9a11-86c411f10002");
    static final String NAME = "Public demonstration (synthetic data)";
    private static final String WORKFLOW = "Demo branching pipeline";
    private static final Set<String> ACTIONS = Set.of("transform", "retry", "dead-letter", "workflow");

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final JobStore jobs;
    private final WorkflowStore workflows;
    private final Json json;
    private final boolean enabled;
    private final int dailyLimit, totalLimit;
    private volatile boolean ready;

    DemoWorkspace(JdbcTemplate db, TransactionTemplate tx, JobStore jobs, WorkflowStore workflows, Json json,
                  @Value("${flowforge.demo-enabled:false}") boolean enabled,
                  @Value("${flowforge.demo-daily-limit:40}") int dailyLimit,
                  @Value("${flowforge.demo-total-limit:500}") int totalLimit) {
        this.db = db;
        this.tx = tx;
        this.jobs = jobs;
        this.workflows = workflows;
        this.json = json;
        this.enabled = enabled;
        if (dailyLimit < 4 || dailyLimit > 100 || totalLimit < dailyLimit || totalLimit > 1000)
            throw new IllegalArgumentException("Invalid public demo budget");
        this.dailyLimit = dailyLimit;
        this.totalLimit = totalLimit;
    }

    @Bean
    ApplicationRunner seedDemoWorkspace() {
        return args -> {
            if (!enabled) return;
            tx.executeWithoutResult(status -> {
                db.execute("SELECT pg_advisory_xact_lock(812232)");
                int created = db.update("INSERT INTO teams(id,name) VALUES (?,?) ON CONFLICT(id) DO NOTHING", TEAM, NAME);
                if (created == 1) {
                    db.update("INSERT INTO users(id,email,password_hash,team_id) VALUES (?,?,'disabled-demo-login',?)",
                        USER, "public-demo@flowforge.invalid", TEAM);
                    db.update("INSERT INTO team_members(team_id,user_id,role) VALUES (?,?,'viewer')", TEAM, USER);
                    workflows.create(new TenantAccess.Principal(TEAM, USER), new WorkflowStore.Definition(WORKFLOW, List.of(
                        new WorkflowStore.Step("prepare", "data-transform", json.read("{\"text\":\"  FlowForge  \",\"operation\":\"trim\"}"), List.of()),
                        new WorkflowStore.Step("uppercase", "data-transform", json.read("{\"text\":\"FlowForge\",\"operation\":\"uppercase\"}"), List.of("prepare")),
                        new WorkflowStore.Step("verify", "echo", json.read("{\"verified\":true}"), List.of("prepare")),
                        new WorkflowStore.Step("finish", "echo", json.read("{\"pipeline\":\"complete\"}"), List.of("uppercase","verify"))
                    )));
                    // Only known, synthetic data. Seeded using the actual job/queue/DAG code.
                    for (String action : List.of("transform","retry","dead-letter","workflow")) launchLocked(action);
                } else {
                    // Reserved identifiers must never be reused for another workspace.
                    String name = db.queryForObject("SELECT name FROM teams WHERE id=?", String.class, TEAM);
                    if (!NAME.equals(name) || !Boolean.TRUE.equals(db.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM team_members WHERE team_id=? AND user_id=? AND role='viewer')",
                        Boolean.class, TEAM, USER))) {
                        throw new IllegalStateException("Reserved demo workspace identity is inconsistent");
                    }
                }
            });
            ready = true;
        };
    }

    boolean available() { return enabled && ready; }

    TenantAccess.Principal principal(String marker) {
        if (!available() || !MARKER.equals(marker))
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Public demo access is not available");
        return new TenantAccess.Principal(TEAM, USER);
    }

    Map<String,Object> run(String marker, String action) {
        principal(marker);
        if (!ACTIONS.contains(action)) throw ApiException.missing();

        return tx.execute(status -> {
            // Serialize all public demo mutations across requests and process restarts.
            db.queryForObject("SELECT id FROM teams WHERE id=? FOR UPDATE", UUID.class, TEAM);
            var recent = db.queryForList("""
                SELECT resource_id,resource_type FROM audit_logs
                WHERE team_id=? AND action=? AND timestamp>=now()-interval '5 minutes'
                ORDER BY timestamp DESC LIMIT 1
                """, TEAM, "demo.run."+action);
            if (!recent.isEmpty()) {
                var event = recent.getFirst();
                return Map.of("id", event.get("resource_id"), "kind", event.get("resource_type"), "reused", true);
            }
            long lastDay = db.queryForObject("""
                SELECT count(*) FROM audit_logs WHERE team_id=? AND action LIKE 'demo.run.%'
                AND timestamp>=now()-interval '24 hours'
                """, Long.class, TEAM);
            long total = db.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE team_id=? AND action LIKE 'demo.run.%'", Long.class, TEAM);
            if (lastDay >= dailyLimit || total >= totalLimit)
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "Public demo run limit reached. Existing results remain available.");
            return launchLocked(action);
        });
    }

    private Map<String,Object> launchLocked(String action) {
        UUID id;
        String kind = "job";
        switch (action) {
            case "transform" -> id = jobs.submit(TEAM, "data-transform",
                json.read("{\"text\":\"hello FlowForge\",\"operation\":\"uppercase\"}"), null, 1, 30, 0);
            case "retry" -> id = jobs.submit(TEAM, "demo-failure",
                json.read("{\"failUntilAttempt\":1}"), null, 3, 30, 0);
            case "dead-letter" -> id = jobs.submit(TEAM, "demo-failure",
                json.read("{\"failUntilAttempt\":3}"), null, 2, 30, 0);
            case "workflow" -> {
                UUID wf = db.queryForObject("SELECT id FROM workflows WHERE team_id=? AND name=?", UUID.class, TEAM, WORKFLOW);
                id = workflows.start(TEAM, wf);
                kind = "workflow_run";
            }
            default -> throw ApiException.missing();
        }
        db.update("INSERT INTO audit_logs(team_id,action,resource_type,resource_id) VALUES (?,?,?,?)",
            TEAM, "demo.run."+action, kind, id);
        return Map.of("id", id, "kind", kind, "reused", false);
    }
}
