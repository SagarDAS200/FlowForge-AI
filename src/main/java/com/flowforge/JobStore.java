package com.flowforge;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.EmptyResultDataAccessException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class JobStore {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Json json;
    public JobStore(JdbcTemplate db, TransactionTemplate tx, Json json){this.db=db;this.tx=tx;this.json=json;}

    public record Claim(UUID jobId,UUID teamId,UUID workerId,UUID token,long version,int attempt,int maxAttempts,
                        int timeoutSeconds,String type,JsonNode payload){}
    public record Event(UUID id,UUID jobId,UUID teamId,long generation,UUID token,int failures,int maxAttempts,String eventType){}
    static UUID uuid(Map<String,Object> r,String key){return (UUID)r.get(key);}
    static long number(Map<String,Object> r,String key){return ((Number)r.get(key)).longValue();}
    Optional<Map<String,Object>> one(String sql,Object... args){return db.queryForList(sql,args).stream().findFirst();}
    Map<String,Object> required(String sql,Object... args){return one(sql,args).orElseThrow(ApiException::missing);}
    static int backoff(int attempt){
        int base=(int)Math.min(300,2L << Math.min(20,Math.max(0,attempt-1)));
        return Math.max(1,Math.min(300,(int)Math.round(base*ThreadLocalRandom.current().nextDouble(0.8,1.2))));
    }

    public UUID submit(UUID team,String type,JsonNode payload,String key,Integer max,Integer timeout,int priority){
        if(payload==null||!payload.isObject()||json.write(payload).length()>65536)throw ApiException.bad("Payload must be an object of at most 64 KiB");
        if(key!=null&&(key.isBlank()||key.length()>255))throw ApiException.bad("Invalid idempotency key");
        if(priority < -100 || priority > 100)throw ApiException.bad("Priority must be between -100 and 100");
        return tx.execute(s->{
            Map<String,Object> jt=one("SELECT * FROM job_types WHERE name=?",type).orElseThrow(()->ApiException.bad("Unknown job type"));
            int m=max==null?((Number)jt.get("default_max_attempts")).intValue():max;
            int t=timeout==null?((Number)jt.get("default_timeout_seconds")).intValue():timeout;
            if(m<1||m>20||t<1||t>3600)throw ApiException.bad("maxAttempts 1–20, timeoutSeconds 1–3600");
            String hash=key==null?null:Json.hash(json.write(List.of(type,json.normalize(payload),m,t,priority)));
            UUID id=UUID.randomUUID();
            int inserted=db.update("""
                INSERT INTO jobs(id,team_id,job_type_id,payload,idempotency_key,request_hash,max_attempts,timeout_seconds,priority)
                VALUES (?,?,?,?::jsonb,?,?,?,?,?) ON CONFLICT (team_id,idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING
                """,id,team,uuid(jt,"id"),json.write(payload),key,hash,m,t,priority);
            if(inserted==0){
                Map<String,Object> found=required("SELECT id,request_hash FROM jobs WHERE team_id=? AND idempotency_key=?",team,key);
                if(!hash.equals(found.get("request_hash")))throw ApiException.conflict("Idempotency key was already used with different input");
                return uuid(found,"id");
            }
            dispatch(id,team,1,"job.submitted","job.submitted:"+id,0);
            audit(team,"job.submitted",id);
            return id;
        });
    }

    // Called only from a transaction, with the same job/generation as its state transition.
    void dispatch(UUID id,UUID team,long generation,String type,String dedupe,int delay){
        db.update("""
            INSERT INTO outbox_events(team_id,event_type,aggregate_id,dedupe_key,payload,generation,available_at)
            VALUES (?,?,?,?,?::jsonb,?,now()+make_interval(secs=>?))
            """,team,type,id,dedupe,json.write(Map.of("jobId",id,"generation",generation)),generation,delay);
    }
    void audit(UUID team,String action,UUID id){
        db.update("INSERT INTO audit_logs(team_id,action,resource_type,resource_id) VALUES (?,?,'job',?)",team,action,id);
    }
    public Optional<Event> claimEvent(){
        return tx.execute(s->one("""
            WITH candidate AS (SELECT id FROM outbox_events WHERE status='pending' AND available_at<=now()
             ORDER BY available_at,id LIMIT 1 FOR UPDATE SKIP LOCKED)
            UPDATE outbox_events e SET status='claimed',claim_token=gen_random_uuid(),
             claim_expires_at=now()+interval '30 seconds',updated_at=now()
            FROM candidate c WHERE e.id=c.id RETURNING e.*
            """).map(this::event));
    }
    private Event event(Map<String,Object> r){
        return new Event(uuid(r,"id"),uuid(r,"aggregate_id"),uuid(r,"team_id"),number(r,"generation"),
            uuid(r,"claim_token"),(int)number(r,"attempt_count"),(int)number(r,"max_attempts"),r.get("event_type").toString());
    }
    public boolean confirm(Event e){
        return Boolean.TRUE.equals(tx.execute(s->{
            int n=db.update("""
                UPDATE outbox_events SET status='confirmed',published_at=now(),claim_token=NULL,claim_expires_at=NULL,updated_at=now()
                WHERE id=? AND status='claimed' AND claim_token=? AND claim_expires_at>now()
                """,e.id,e.token);
            if(n==0)return false;
            db.update("""
                UPDATE jobs SET status='queued',updated_at=now() WHERE id=? AND dispatch_generation=?
                AND status IN ('pending','retrying') AND ? NOT LIKE 'job.dead-lettered%'
                """,e.jobId,e.generation,e.eventType);
            return true;
        }));
    }
    public boolean failEvent(Event e,String error){return Boolean.TRUE.equals(tx.execute(s->failEventLocked(e,error,false)));}
    private boolean failEventLocked(Event e,String error,boolean expired){
        int count=e.failures+1; boolean exhausted=count>=e.maxAttempts;
        int n=db.update("""
            UPDATE outbox_events SET status=?::outbox_status,attempt_count=?,claim_token=NULL,claim_expires_at=NULL,
                last_error=?,available_at=now()+make_interval(secs=>?),updated_at=now()
            WHERE id=? AND status='claimed' AND claim_token=? AND
            ((? AND claim_expires_at<=now()) OR (NOT ? AND claim_expires_at>now()))
            """,exhausted?"skipped":"pending",count,error,backoff(count),e.id,e.token,expired,expired);
        if(n==0)return false;
        if(exhausted && !e.eventType.equals("job.dead-lettered")){
            int changed=db.update("""
                UPDATE jobs SET status='dead_lettered',failure_kind='outbox',error_message='Dispatch attempts exhausted',
                 completed_at=now(),updated_at=now(),version=version+1 WHERE id=? AND dispatch_generation=?
                 AND status IN ('pending','queued','retrying')
                """,e.jobId,e.generation);
            if(changed==1)audit(e.teamId,"job.outbox_exhausted",e.jobId);
        }
        return true;
    }
    public int recoverExpiredEvents(){
        return tx.execute(s->{
            List<Map<String,Object>> rows=db.queryForList("""
                SELECT * FROM outbox_events WHERE status='claimed' AND claim_expires_at<=now()
                ORDER BY claim_expires_at LIMIT 10 FOR UPDATE SKIP LOCKED
                """);
            for(var row:rows)failEventLocked(event(row),"Publisher claim expired",true);
            return rows.size();
        });
    }

    public Optional<Claim> claimJob(UUID jobId,long generation,UUID worker){
        return tx.execute(s->{
            Optional<Map<String,Object>> row=one("""
                UPDATE jobs j SET status='running',locked_by=?,lease_token=gen_random_uuid(),locked_until=now()+interval '30 seconds',
                attempt_count=attempt_count+1,version=version+1,started_at=COALESCE(started_at,now()),updated_at=now()
                WHERE id=? AND dispatch_generation=? AND status IN ('pending','queued','retrying')
                AND next_attempt_at<=now() AND attempt_count<max_attempts RETURNING j.*
                """,worker,jobId,generation);
            return row.map(r->{
                int attempt=(int)number(r,"attempt_count"); UUID token=uuid(r,"lease_token");
                db.update("INSERT INTO job_executions(job_id,attempt_number,worker_id,lease_token) VALUES (?,?,?,?)",jobId,attempt,worker,token);
                String type=db.queryForObject("SELECT name FROM job_types WHERE id=?",String.class,uuid(r,"job_type_id"));
                return new Claim(jobId,uuid(r,"team_id"),worker,token,number(r,"version"),attempt,
                    (int)number(r,"max_attempts"),(int)number(r,"timeout_seconds"),type,json.read(r.get("payload")));
            });
        });
    }
    private static final String FENCE=" WHERE id=? AND status='running' AND locked_by=? AND lease_token=? AND version=? AND locked_until>now()";
    public boolean heartbeat(Claim c){
        return db.update("UPDATE jobs SET locked_until=now()+interval '30 seconds',updated_at=now()"+FENCE,
                c.jobId,c.workerId,c.token,c.version)==1;
    }
    public boolean finish(Claim c,JsonNode result,String error,boolean retryable){
        return Boolean.TRUE.equals(tx.execute(s->{
            Optional<Map<String,Object>> row=one("SELECT * FROM jobs"+FENCE+" FOR UPDATE",c.jobId,c.workerId,c.token,c.version);
            if(row.isEmpty())return false;
            return transition(row.get(),result,error,retryable);
        }));
    }
    private boolean transition(Map<String,Object> row,JsonNode result,String error,boolean retryable){
        UUID id=uuid(row,"id"),team=uuid(row,"team_id"),token=uuid(row,"lease_token");
        int attempt=(int)number(row,"attempt_count");long generation=number(row,"dispatch_generation");
        boolean success=error==null;
        boolean retry=!success && retryable && attempt<number(row,"max_attempts");
        String status=success?"completed":retry?"retrying":retryable?"dead_lettered":"failed";
        int delay=retry?backoff(attempt):0;
        db.update("""
            UPDATE jobs SET status=?::job_status,result=?::jsonb,error_message=?,failure_kind=?,locked_by=NULL,
            lease_token=NULL,locked_until=NULL,version=version+1,updated_at=now(),
            completed_at=CASE WHEN ? THEN NULL ELSE now() END,
            dispatch_generation=dispatch_generation+CASE WHEN ? THEN 1 ELSE 0 END,
            next_attempt_at=now()+make_interval(secs=>?) WHERE id=?
            """,status,result==null?null:json.write(result),error,success?null:"handler",retry,retry,delay,id);
        if(db.update("""
            UPDATE job_executions SET status=?::job_execution_status,result=?::jsonb,error_message=?,completed_at=now()
            WHERE job_id=? AND attempt_number=? AND lease_token=? AND status='in_progress'
            """,success?"succeeded":"failed",result==null?null:json.write(result),error,id,attempt,token)!=1)
            throw new IllegalStateException("Attempt history missing");
        if(retry)dispatch(id,team,generation+1,"job.retry","job.retry:"+id+":"+(attempt+1),delay);
        if(status.equals("dead_lettered"))dispatch(id,team,generation,"job.dead-lettered","job.dead-lettered:"+id+":"+attempt,0);
        audit(team,"job."+status,id);
        return true;
    }
    public int recoverExpiredJobs(){
        return tx.execute(s->{
            List<Map<String,Object>> rows=db.queryForList("""
                SELECT * FROM jobs WHERE status='running' AND locked_until<=now()
                ORDER BY locked_until LIMIT 10 FOR UPDATE SKIP LOCKED
                """);
            for(var row:rows)transition(row,null,"Worker lease expired",true);
            return rows.size();
        });
    }
    public UUID registerWorker(){
        UUID id=UUID.randomUUID(); db.update("INSERT INTO workers(id,host) VALUES (?,?)",id,"worker-"+id);return id;
    }
    public void workerHeartbeat(UUID id){db.update("UPDATE workers SET last_heartbeat_at=now() WHERE id=? AND status='active'",id);}
    public void deactivate(UUID id){db.update("UPDATE workers SET status='inactive' WHERE id=?",id);}
    public void cancel(UUID team,UUID id){
        tx.executeWithoutResult(s->{
            var row=required("SELECT * FROM jobs WHERE team_id=? AND id=? FOR UPDATE",team,id);
            String status=row.get("status").toString();
            if(status.equals("cancelled"))return;
            if(Set.of("completed","failed","dead_lettered").contains(status))throw ApiException.conflict("Job already terminal");
            if(status.equals("running"))db.update("""
                UPDATE job_executions SET status='failed',error_message='Cancelled',completed_at=now()
                WHERE job_id=? AND attempt_number=? AND status='in_progress'
                """,id,number(row,"attempt_count"));
            db.update("""
                UPDATE jobs SET status='cancelled',locked_by=NULL,lease_token=NULL,locked_until=NULL,version=version+1,
                completed_at=now(),updated_at=now() WHERE id=?
                """,id);
            audit(team,"job.cancelled",id);
        });
    }
    public void recover(UUID team,UUID id,UUID requestId){
        tx.executeWithoutResult(s->{
            var row=required("SELECT * FROM jobs WHERE team_id=? AND id=? FOR UPDATE",team,id);
            String key="job.recover:"+id+":"+requestId;
            if(one("SELECT id FROM outbox_events WHERE dedupe_key=?",key).isPresent())return;
            if(!row.get("status").toString().equals("dead_lettered")||!"outbox".equals(row.get("failure_kind"))
                ||number(row,"attempt_count")>=number(row,"max_attempts"))
                throw ApiException.conflict("Only dispatch failures with remaining attempts are recoverable");
            long gen=number(row,"dispatch_generation")+1;
            db.update("""
                UPDATE jobs SET status='pending',failure_kind=NULL,error_message=NULL,completed_at=NULL,
                dispatch_generation=?,next_attempt_at=now(),version=version+1,updated_at=now() WHERE id=?
                """,gen,id);
            dispatch(id,team,gen,"job.recover",key,0);audit(team,"job.recovered",id);
        });
    }
}
