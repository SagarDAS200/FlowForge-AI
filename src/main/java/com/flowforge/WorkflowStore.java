package com.flowforge;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import java.util.*;

@Service
public class WorkflowStore {
    private final JdbcTemplate db;private final TransactionTemplate tx;private final JobStore jobs;private final Json json;
    public WorkflowStore(JdbcTemplate db,TransactionTemplate tx,JobStore jobs,Json json){this.db=db;this.tx=tx;this.jobs=jobs;this.json=json;}
    record Step(String key,String type,JsonNode payload,List<String> dependsOn){}
    record Definition(String name,List<Step> steps){}

    static List<Step> validate(Definition d){
        if(d==null||d.name()==null||d.name().isBlank()||d.name().length()>255||d.steps()==null||d.steps().isEmpty()||d.steps().size()>30)
            throw ApiException.bad("Workflow requires a name and 1–30 steps");
        Map<String,Step> byKey=new LinkedHashMap<>();
        for(Step step:d.steps()){
            if(step==null||step.key()==null||!step.key().matches("[a-zA-Z0-9_-]{1,64}")||step.type()==null||
                step.payload()==null||!step.payload().isObject()||byKey.putIfAbsent(step.key(),step)!=null)
                throw ApiException.bad("Steps require unique keys, types and object payloads");
        }
        List<Step> order=new ArrayList<>();Set<String> done=new HashSet<>();
        while(order.size()<byKey.size()){
            int size=order.size();
            for(Step step:byKey.values()){
                List<String> deps=step.dependsOn()==null?List.of():step.dependsOn();
                if(deps.stream().anyMatch(k->k==null||!byKey.containsKey(k)))throw ApiException.bad("Unknown dependency");
                if(!done.contains(step.key())&&done.containsAll(deps)){order.add(step);done.add(step.key());}
            }
            if(order.size()==size)throw ApiException.bad("Workflow has a dependency cycle");
        }
        return order;
    }
    public UUID create(TenantAccess.Principal p,Definition d){
        List<Step> ordered=validate(d);
        if(json.write(d).length()>131072)throw ApiException.bad("Workflow definition too large");
        return tx.execute(s->{
            UUID wf=UUID.randomUUID();
            db.update("INSERT INTO workflows(id,team_id,name,definition,created_by) VALUES (?,?,?,?::jsonb,?)",wf,p.team(),d.name(),json.write(d),p.user());
            Map<String,UUID> ids=new HashMap<>();int i=0;
            for(Step step:ordered){
                UUID id=UUID.randomUUID();
                UUID type=jobs.one("SELECT id FROM job_types WHERE name=?",step.type()).map(r->JobStore.uuid(r,"id"))
                    .orElseThrow(()->ApiException.bad("Unknown job type "+step.type()));
                List<String> deps=step.dependsOn()==null?List.of():step.dependsOn();
                String array="{"+String.join(",",deps.stream().map(k->ids.get(k).toString()).toList())+"}";
                db.update("""
                    INSERT INTO workflow_steps(id,workflow_id,step_number,name,job_type_id,depends_on,config)
                    VALUES (?,?,?,?,?,?::uuid[],?::jsonb)
                    """,id,wf,++i,step.key(),type,array,json.write(step.payload()));
                ids.put(step.key(),id);
            }
            return wf;
        });
    }
    public UUID start(UUID team,UUID wf){
        return tx.execute(s->{
            jobs.required("SELECT id FROM workflows WHERE team_id=? AND id=? AND status='active' FOR SHARE",team,wf);
            UUID run=UUID.randomUUID();
            db.update("""
                INSERT INTO workflow_runs(id,team_id,workflow_id,total_steps)
                SELECT ?,?,?,count(*)::int FROM workflow_steps WHERE workflow_id=?
                """,run,team,wf,wf);
            db.update("""
                INSERT INTO workflow_step_executions(workflow_id,workflow_run_id,step_id)
                SELECT workflow_id,?,id FROM workflow_steps WHERE workflow_id=?
                """,run,wf);
            advance(run);
            return run;
        });
    }
    @Scheduled(fixedDelayString="${flowforge.workflow-poll-ms:2000}")
    public void reconcile(){
        List<UUID> ids=db.queryForList("SELECT id FROM workflow_runs WHERE status='running' ORDER BY last_reconciled_at NULLS FIRST,started_at LIMIT 50",UUID.class);
        for(UUID id:ids){tx.executeWithoutResult(s->advance(id));}
    }
    private void advance(UUID run){
        var found=jobs.one("SELECT * FROM workflow_runs WHERE id=? AND status='running' FOR UPDATE SKIP LOCKED",run);
        if(found.isEmpty())return;
        UUID team=JobStore.uuid(found.get(),"team_id"),wf=JobStore.uuid(found.get(),"workflow_id");
        db.update("""
            UPDATE workflow_step_executions e SET status=CASE WHEN j.status='completed' THEN 'completed'
                WHEN j.status='cancelled' THEN 'cancelled' ELSE 'failed' END, completed_at=now(),result=j.result,error_message=j.error_message
            FROM jobs j WHERE e.workflow_run_id=? AND e.job_id=j.id AND e.status='scheduled'
                AND j.status IN ('completed','failed','dead_lettered','cancelled')
            """,run);
        boolean failed=Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM workflow_step_executions WHERE workflow_run_id=? AND status IN ('failed','cancelled'))
            """,Boolean.class,run));
        if(failed){
            db.update("""
                UPDATE workflow_step_executions SET status='cancelled',completed_at=now(),error_message='Workflow branch failed'
                WHERE workflow_run_id=? AND status='pending'
                """,run);
        }else{
            List<Map<String,Object>> ready=db.queryForList("""
                SELECT e.id AS execution_id,s.id AS step_id,s.job_type_id,s.config,t.default_timeout_seconds,t.default_max_attempts
                FROM workflow_step_executions e JOIN workflow_steps s ON s.id=e.step_id JOIN job_types t ON t.id=s.job_type_id
                WHERE e.workflow_run_id=? AND e.status='pending' AND NOT EXISTS(
                    SELECT 1 FROM unnest(s.depends_on) d(dep_id) WHERE NOT EXISTS(
                        SELECT 1 FROM workflow_step_executions prev WHERE prev.workflow_run_id=e.workflow_run_id AND prev.step_id=d.dep_id
                        AND prev.status='completed'))
                ORDER BY s.step_number
                """,run);
            for(var r:ready){
                UUID job=UUID.randomUUID(),step=JobStore.uuid(r,"step_id");
                db.update("""
                    INSERT INTO jobs(id,team_id,job_type_id,workflow_id,workflow_run_id,workflow_step_id,payload,max_attempts,timeout_seconds)
                    VALUES (?,?,?,?,?,?,?::jsonb,?,?)
                    """,job,team,JobStore.uuid(r,"job_type_id"),wf,run,step,r.get("config").toString(),
                    r.get("default_max_attempts"),r.get("default_timeout_seconds"));
                db.update("UPDATE workflow_step_executions SET job_id=?,status='scheduled',started_at=now() WHERE id=?",job,JobStore.uuid(r,"execution_id"));
                jobs.dispatch(job,team,1,"job.submitted","job.submitted:"+job,0);
            }
        }
        int completed=db.queryForObject("SELECT count(*)::int FROM workflow_step_executions WHERE workflow_run_id=? AND status='completed'",Integer.class,run);
        int remaining=db.queryForObject("SELECT count(*)::int FROM workflow_step_executions WHERE workflow_run_id=? AND status IN ('pending','scheduled')",Integer.class,run);
        if(remaining==0){
            db.update("UPDATE workflow_runs SET status=?::workflow_run_status,completed_at=now(),current_step_count=?,last_reconciled_at=now(),version=version+1 WHERE id=?",
                failed?"failed":"completed",completed,run);
        }else db.update("UPDATE workflow_runs SET current_step_count=?,last_reconciled_at=now() WHERE id=?",completed,run);
    }
}
