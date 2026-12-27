package com.flowforge;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import java.util.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;

@RestController
@RequestMapping("/api")
public class Api {
    private final JobStore jobs;private final WorkflowStore workflows;private final TenantAccess auth;private final JdbcTemplate db;private final Json json;
    private final String aiUrl;
    public Api(JobStore jobs,WorkflowStore workflows,TenantAccess auth,JdbcTemplate db,Json json,@Value("${flowforge.ai-url:}")String aiUrl){
        this.jobs=jobs;this.workflows=workflows;this.auth=auth;this.db=db;this.json=json;this.aiUrl=aiUrl;
    }
    record Submission(String type,JsonNode payload,Integer maxAttempts,Integer timeoutSeconds,Integer priority){}
    record Recovery(UUID requestId){}
    @PostMapping("/jobs") @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String,Object> submit(@RequestHeader(value="X-API-Key",required=false)String key,
        @RequestHeader(value="Idempotency-Key",required=false)String idem,@RequestBody Submission req){
        UUID team=auth.require(key).team();
        if(req.type()==null)throw ApiException.bad("type is required");
        return Map.of("id",jobs.submit(team,req.type(),req.payload(),idem,req.maxAttempts(),req.timeoutSeconds(),req.priority()==null?0:req.priority()));
    }
    private List<JsonNode> list(String sql,Object... args){return db.queryForList(sql,String.class,args).stream().map(json::read).toList();}
    private JsonNode single(String sql,Object... args){return list(sql,args).stream().findFirst().orElseThrow(ApiException::missing);}
    private static final String JOB_JSON="(to_jsonb(j)-'lease_token'-'request_hash'-'locked_by') || jsonb_build_object('type',t.name)";
    @GetMapping("/jobs")
    List<JsonNode> jobs(@RequestHeader(value="X-API-Key",required=false)String key){
        return list("SELECT ("+JOB_JSON+")::text FROM jobs j JOIN job_types t ON t.id=j.job_type_id WHERE j.team_id=? ORDER BY j.created_at DESC LIMIT 100",auth.require(key).team());
    }
    @GetMapping("/jobs/{id}")
    JsonNode get(@RequestHeader(value="X-API-Key",required=false)String key,@PathVariable UUID id){
        return single("SELECT ("+JOB_JSON+")::text FROM jobs j JOIN job_types t ON t.id=j.job_type_id WHERE j.team_id=? AND j.id=?",auth.require(key).team(),id);
    }
    @GetMapping("/jobs/{id}/attempts")
    List<JsonNode> attempts(@RequestHeader(value="X-API-Key",required=false)String key,@PathVariable UUID id){
        UUID team=auth.require(key).team();jobs.required("SELECT id FROM jobs WHERE team_id=? AND id=?",team,id);
        return list("SELECT (to_jsonb(e)-'lease_token'-'worker_id')::text FROM job_executions e JOIN jobs j ON j.id=e.job_id WHERE j.team_id=? AND e.job_id=? ORDER BY attempt_number",team,id);
    }
    @PostMapping("/jobs/{id}/cancel")
    void cancel(@RequestHeader(value="X-API-Key",required=false)String key,@PathVariable UUID id){jobs.cancel(auth.require(key).team(),id);}
    @PostMapping("/jobs/{id}/recover")
    void recover(@RequestHeader(value="X-API-Key",required=false)String key,@PathVariable UUID id,@RequestBody Recovery req){
        if(req.requestId()==null)throw ApiException.bad("requestId required");jobs.recover(auth.require(key).team(),id,req.requestId());
    }
    @GetMapping("/stats")
    JsonNode stats(@RequestHeader(value="X-API-Key",required=false)String key){
        return single("SELECT COALESCE(jsonb_object_agg(status,n),'{}')::text FROM (SELECT status,count(*) n FROM jobs WHERE team_id=? GROUP BY status)s",auth.require(key).team());
    }
    @GetMapping("/outbox")
    List<JsonNode> outbox(@RequestHeader(value="X-API-Key",required=false)String key){
        return list("SELECT (to_jsonb(e)-'claim_token')::text FROM outbox_events e WHERE team_id=? ORDER BY created_at DESC LIMIT 100",auth.require(key).team());
    }
    @PostMapping("/workflows") @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> workflow(@RequestHeader(value="X-API-Key",required=false)String key,@RequestBody WorkflowStore.Definition definition){
        return Map.of("id",workflows.create(auth.require(key),definition));
    }
    @GetMapping("/workflows")
    List<JsonNode> workflows(@RequestHeader(value="X-API-Key",required=false)String key){
        return list("SELECT to_jsonb(w)::text FROM workflows w WHERE team_id=? ORDER BY created_at DESC LIMIT 100",auth.require(key).team());
    }
    @PostMapping("/workflows/{id}/runs") @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String,Object> run(@RequestHeader(value="X-API-Key",required=false)String key,@PathVariable UUID id){
        return Map.of("id",workflows.start(auth.require(key).team(),id));
    }
    @GetMapping("/runs")
    List<JsonNode> runs(@RequestHeader(value="X-API-Key",required=false)String key){
        return list("SELECT to_jsonb(r)::text FROM workflow_runs r WHERE team_id=? ORDER BY started_at DESC LIMIT 100",auth.require(key).team());
    }
    @GetMapping("/runs/{id}/steps")
    List<JsonNode> steps(@RequestHeader(value="X-API-Key",required=false)String key,@PathVariable UUID id){
        UUID team=auth.require(key).team();jobs.required("SELECT id FROM workflow_runs WHERE team_id=? AND id=?",team,id);
        return list("""
            SELECT (to_jsonb(e)||jsonb_build_object('name',s.name))::text FROM workflow_step_executions e
            JOIN workflow_runs r ON r.id=e.workflow_run_id JOIN workflow_steps s ON s.id=e.step_id
            WHERE r.team_id=? AND r.id=? ORDER BY s.step_number
            """,team,id);
    }
    @GetMapping("/jobs/{id}/analysis")
    JsonNode analysis(@RequestHeader(value="X-API-Key",required=false)String key,@PathVariable UUID id){
        JsonNode job=get(key,id);
        if(aiUrl.isBlank())throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Optional AI service is not configured");
        // Only operational signals are sent; never payloads, credentials, or result data.
        try{
            String body=json.write(Map.of("status",job.path("status").asText(),"attempts",job.path("attempt_count").asInt(),
                "max_attempts",job.path("max_attempts").asInt(),"error",job.path("failure_kind").asText("")));
            HttpRequest request=HttpRequest.newBuilder(URI.create(aiUrl+"/analyze")).timeout(Duration.ofSeconds(15))
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()!=200)throw new IllegalStateException();
            return json.read(response.body());
        }catch(Exception e){throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Analysis service unavailable");}
    }
}
