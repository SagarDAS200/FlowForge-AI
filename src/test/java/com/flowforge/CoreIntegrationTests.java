package com.flowforge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.springframework.dao.DataIntegrityViolationException;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"flowforge.transport-enabled=false","spring.rabbitmq.listener.simple.auto-startup=false",
    "flowforge.bootstrap-key=integration-test-key-not-for-production"})
@AutoConfigureMockMvc
class CoreIntegrationTests {
    // A dedicated disposable PostgreSQL database is mandatory if bypassing Testcontainers.
    static PostgreSQLContainer<?> container;
    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry){
        String url=System.getenv("FLOWFORGE_TEST_DB_URL");
        if(url==null||url.isBlank()){
            container=new PostgreSQLContainer<>("postgres:15-alpine").withDatabaseName("flowforge_test");
            container.start();
            registry.add("spring.datasource.url",container::getJdbcUrl);
            registry.add("spring.datasource.username",container::getUsername);
            registry.add("spring.datasource.password",container::getPassword);
        }else{
            if(!url.matches("jdbc:postgresql://[^/]+/flowforge_test(?:\\?.*)?"))throw new IllegalStateException("Tests require a disposable flowforge_test DB");
            registry.add("spring.datasource.url",()->url);
            registry.add("spring.datasource.username",()->System.getenv().getOrDefault("FLOWFORGE_TEST_DB_USER","flowforge"));
            registry.add("spring.datasource.password",()->System.getenv().getOrDefault("FLOWFORGE_TEST_DB_PASSWORD","flowforge"));
        }
    }
    @AfterAll static void stop(){if(container!=null)container.stop();}
    @Autowired JdbcTemplate db;
    @Autowired JobStore store;
    @Autowired WorkflowStore workflows;
    @Autowired TenantAccess auth;
    @Autowired Flyway flyway;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    UUID team;
    static final String KEY="integration-test-key-not-for-production";
    @BeforeEach void clean(){
        db.execute("TRUNCATE jobs,workflows,workflow_runs,workflow_steps,workflow_step_executions,job_executions,outbox_events,idempotent_actions CASCADE");
        team=auth.require(KEY).team();
    }
    JsonNode data(){return mapper.createObjectNode().put("text","hello");}
    UUID submit(){return store.submit(team,"echo",data(),null,3,30,0);}
    String status(UUID job){return db.queryForObject("SELECT status::text FROM jobs WHERE id=?",String.class,job);}
    @Test void cleanMigrationAndNextMigrate(){
        assertThat(db.queryForObject("SELECT count(*) FROM pg_tables WHERE schemaname='public' AND tablename<>'flyway_schema_history'",Integer.class)).isEqualTo(16);
        assertThat(db.queryForObject("SELECT count(*) FROM pg_type WHERE typtype='e' AND typnamespace='public'::regnamespace",Integer.class)).isEqualTo(7);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("1");
        assertThat(db.queryForList("SELECT name FROM job_types",String.class)).containsExactlyInAnyOrder("echo","data-transform","demo-failure");
    }
    @Test void idempotencyMatchesPayloadAndTeam(){
        UUID first=store.submit(team,"echo",data(),"same-request",3,30,0);
        assertThat(store.submit(team,"echo",data(),"same-request",3,30,0)).isEqualTo(first);
        assertThatThrownBy(()->store.submit(team,"echo",mapper.createObjectNode().put("text","different"),"same-request",3,30,0)).isInstanceOf(ApiException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=?",Integer.class,first)).isEqualTo(1);
    }
    @Test void publisherConcurrentClaimAndStaleToken() throws Exception{
        submit();
        try(var pool=Executors.newFixedThreadPool(2)){
            var results=pool.invokeAll(List.<Callable<Optional<JobStore.Event>>>of(store::claimEvent,store::claimEvent));
            var claims=new ArrayList<JobStore.Event>();for(var r:results)r.get().ifPresent(claims::add);
            assertThat(claims).hasSize(1);
            var old=claims.getFirst();
            db.update("UPDATE outbox_events SET claim_expires_at=now()-interval '1 second' WHERE id=?",old.id());
            assertThat(store.recoverExpiredEvents()).isEqualTo(1);
            db.update("UPDATE outbox_events SET available_at=now() WHERE id=?",old.id());
            var fresh=store.claimEvent().orElseThrow();
            assertThat(fresh.token()).isNotEqualTo(old.token());
            assertThat(store.confirm(old)).isFalse();
            assertThat(store.confirm(fresh)).isTrue();
        }
    }
    @Test void workerClaimRaceAndFencing() throws Exception{
        UUID id=submit();UUID w1=store.registerWorker(),w2=store.registerWorker();
        try(var pool=Executors.newFixedThreadPool(2)){
            var results=pool.invokeAll(List.<Callable<Optional<JobStore.Claim>>>of(()->store.claimJob(id,1,w1),()->store.claimJob(id,1,w2)));
            var claims=new ArrayList<JobStore.Claim>();for(var r:results)r.get().ifPresent(claims::add);
            assertThat(claims).hasSize(1);
            var old=claims.getFirst();
            db.update("UPDATE jobs SET locked_until=now()-interval '1 second' WHERE id=?",id);
            assertThat(store.recoverExpiredJobs()).isEqualTo(1);
            assertThat(store.heartbeat(old)).isFalse();assertThat(store.finish(old,data(),null,false)).isFalse();
            assertThat(status(id)).isEqualTo("retrying");
            db.update("UPDATE jobs SET next_attempt_at=now() WHERE id=?",id);
            assertThat(store.claimJob(id,1,w1)).isEmpty();
            var fresh=store.claimJob(id,2,w2).orElseThrow();
            assertThat(fresh.attempt()).isEqualTo(2);
            assertThat(store.finish(fresh,data(),null,false)).isTrue();
            assertThat(status(id)).isEqualTo("completed");
        }
    }
    @Test void retryGenerationAndBudget(){
        UUID id=store.submit(team,"demo-failure",data(),null,2,30,0),worker=store.registerWorker();
        var first=store.claimJob(id,1,worker).orElseThrow();
        assertThat(store.finish(first,null,"transient",true)).isTrue();
        assertThat(store.claimJob(id,1,worker)).isEmpty();
        assertThat(store.claimJob(id,2,worker)).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND event_type='job.retry' AND available_at>now()",Integer.class,id)).isEqualTo(1);
        db.update("UPDATE jobs SET next_attempt_at=now() WHERE id=?",id);
        var second=store.claimJob(id,2,worker).orElseThrow();
        store.finish(second,null,"transient",true);
        assertThat(status(id)).isEqualTo("dead_lettered");
        assertThat(db.queryForObject("SELECT count(*) FROM job_executions WHERE job_id=?",Integer.class,id)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND event_type='job.dead-lettered'",Integer.class,id)).isEqualTo(1);
    }
    @Test void outboxExhaustionAndRecovery(){
        UUID id=submit();
        var claim=store.claimEvent().orElseThrow();
        db.update("UPDATE outbox_events SET attempt_count=4,claim_expires_at=now()-interval '1 second' WHERE id=?",claim.id());
        assertThat(store.recoverExpiredEvents()).isEqualTo(1);
        assertThat(status(id)).isEqualTo("dead_lettered");
        UUID request=UUID.randomUUID();
        store.recover(team,id,request);store.recover(team,id,request);
        assertThat(status(id)).isEqualTo("pending");
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND event_type='job.recover'",Integer.class,id)).isEqualTo(1);
        assertThat(store.claimJob(id,1,store.registerWorker())).isEmpty();
    }
    @Test void cancelFencesWorker(){
        UUID id=submit();var claim=store.claimJob(id,1,store.registerWorker()).orElseThrow();
        store.cancel(team,id);assertThat(store.finish(claim,data(),null,false)).isFalse();assertThat(status(id)).isEqualTo("cancelled");
    }
    @Test void workflowDagExecutesInOrder(){
        var p=auth.require(KEY);
        UUID wf=workflows.create(p,new WorkflowStore.Definition("dag",List.of(
            new WorkflowStore.Step("first","echo",data(),List.of()),
            new WorkflowStore.Step("second","echo",data(),List.of("first")))));
        UUID run=workflows.start(team,wf);
        UUID first=db.queryForObject("SELECT id FROM jobs WHERE workflow_run_id=?",UUID.class,run);
        UUID w=store.registerWorker();
        store.finish(store.claimJob(first,1,w).orElseThrow(),data(),null,false);
        workflows.reconcile();
        UUID second=db.queryForObject("SELECT id FROM jobs WHERE workflow_run_id=? AND id<>?",UUID.class,run,first);
        store.finish(store.claimJob(second,1,w).orElseThrow(),data(),null,false);workflows.reconcile();
        assertThat(db.queryForObject("SELECT status::text FROM workflow_runs WHERE id=?",String.class,run)).isEqualTo("completed");
        assertThatThrownBy(()->workflows.create(p,new WorkflowStore.Definition("cycle",List.of(
            new WorkflowStore.Step("a","echo",data(),List.of("b")),new WorkflowStore.Step("b","echo",data(),List.of("a")))))).isInstanceOf(ApiException.class);
    }
    @Test void apiAuthorizationAndTenantIsolation() throws Exception{
        UUID id=submit();
        mvc.perform(get("/api/jobs")).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        mvc.perform(get("/api/jobs/"+id).header("X-API-Key",KEY)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andExpect(jsonPath("$.id").value(id.toString()));
        UUID other=UUID.randomUUID(),u=UUID.randomUUID();String otherKey="other-key-"+UUID.randomUUID();
        new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(s->{
            db.update("INSERT INTO teams(id,name) VALUES (?,'Other')",other);
            db.update("INSERT INTO users(id,email,password_hash,team_id) VALUES (?,?,'disabled',?)",u,u+"@local.invalid",other);
            db.update("INSERT INTO team_members(team_id,user_id,role) VALUES (?,?,'admin')",other,u);
            db.update("INSERT INTO api_keys(team_id,name,key_hash,permissions) VALUES (?,'other',?,'[\"*\"]')",other,Json.hash(otherKey));
        });
        mvc.perform(get("/api/jobs/"+id).header("X-API-Key",otherKey)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
    }
    @Test void schemaRejectsOrphanLeaseAndInvalidAttempts(){
        UUID id=submit();
        assertThatThrownBy(()->db.update("UPDATE jobs SET status='running' WHERE id=?",id)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->db.update("UPDATE jobs SET attempt_count=99 WHERE id=?",id)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->db.update("UPDATE jobs SET workflow_step_id=gen_random_uuid() WHERE id=?",id)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void workflowCompositeForeignKeysRejectMismatches(){
        var p=auth.require(KEY);
        var step=new WorkflowStore.Step("first","echo",data(),List.of());
        UUID a=workflows.create(p,new WorkflowStore.Definition("a",List.of(step)));
        UUID b=workflows.create(p,new WorkflowStore.Definition("b",List.of(step)));
        UUID ra=workflows.start(team,a),rb=workflows.start(team,b);
        UUID ja=db.queryForObject("SELECT id FROM jobs WHERE workflow_run_id=?",UUID.class,ra);
        UUID jb=db.queryForObject("SELECT id FROM jobs WHERE workflow_run_id=?",UUID.class,rb);
        UUID sb=db.queryForObject("SELECT id FROM workflow_steps WHERE workflow_id=?",UUID.class,b);
        UUID foreignTeam=UUID.randomUUID();
        db.update("INSERT INTO teams(id,name) VALUES (?,'Other')",foreignTeam);
        assertThatThrownBy(()->db.update("UPDATE jobs SET team_id=? WHERE id=?",foreignTeam,ja)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->db.update("UPDATE jobs SET workflow_step_id=? WHERE id=?",sb,ja)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->db.update("UPDATE workflow_step_executions SET job_id=? WHERE workflow_run_id=?",jb,ra)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->db.update("DELETE FROM workflows WHERE id=?",a)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE id=?",Integer.class,ja)).isEqualTo(1);
    }
    @Test void leaseHistoryAndOutboxStateAreConstrained(){
        UUID id=submit(),worker=store.registerWorker();
        var claim=store.claimJob(id,1,worker).orElseThrow();
        assertThatThrownBy(()->db.update("DELETE FROM workers WHERE id=?",worker)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->db.update("UPDATE outbox_events SET status='claimed' WHERE aggregate_id=?",id)).isInstanceOf(DataIntegrityViolationException.class);
        store.finish(claim,data(),null,false);
        assertThatThrownBy(()->db.update("DELETE FROM workers WHERE id=?",worker)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void publicDemoIsDisabledInDefaultProfile() throws Exception {
        mvc.perform(get("/api/demo/status"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
            .andExpect(jsonPath("$.enabled").value(false))
            .andExpect(jsonPath("$.publicOnly").value(false));
        mvc.perform(get("/api/jobs").header("X-API-Key", "public-demo"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        mvc.perform(post("/api/demo/actions/transform").header("X-API-Key", "public-demo"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        mvc.perform(get("/api/jobs").header("X-API-Key", KEY))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
    }
}
