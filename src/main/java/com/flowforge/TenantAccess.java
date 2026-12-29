package com.flowforge;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.http.HttpStatus;
import java.util.*;

@Component
public class TenantAccess {
    private final JdbcTemplate db; private final TransactionTemplate tx;private final String key;private final DemoWorkspace demo;
    public TenantAccess(JdbcTemplate db,TransactionTemplate tx,@Value("${flowforge.bootstrap-key:}") String key,DemoWorkspace demo){
        this.db=db;this.tx=tx;this.key=key;this.demo=demo;
    }
    public record Principal(UUID team,UUID user){}
    @Bean ApplicationRunner seedLocalTenant(){
        return args->{
            if(key.isBlank())return;
            if(key.length()<32)throw new IllegalStateException("FLOWFORGE_API_KEY must contain at least 32 characters");
            tx.executeWithoutResult(s->{
                // Serializes bootstrap across local application replicas.
                db.execute("SELECT pg_advisory_xact_lock(812231)");
                if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM api_keys WHERE key_hash=?)",Boolean.class,Json.hash(key))))return;
                UUID team=UUID.randomUUID(),user=UUID.randomUUID();
                db.update("INSERT INTO teams(id,name) VALUES (?,'Local workspace')",team);
                db.update("INSERT INTO users(id,email,password_hash,team_id) VALUES (?,?,'disabled-api-key-only',?)",user,user+"@local.invalid",team);
                db.update("INSERT INTO team_members(team_id,user_id,role) VALUES (?,?,'admin')",team,user);
                db.update("INSERT INTO api_keys(team_id,name,key_hash,permissions) VALUES (?,'Local API key',?,'[\"*\"]')",team,Json.hash(key));
            });
        };
    }
    /** Read-only public access is explicit and only targets the reserved synthetic tenant. */
    public Principal read(String supplied){
        return DemoWorkspace.MARKER.equals(supplied) ? demo.principal(supplied) : require(supplied);
    }
    public Principal require(String supplied){
        if(supplied==null||supplied.isBlank()||supplied.length()>512||DemoWorkspace.MARKER.equals(supplied))throw unauthorized();
        var rows=db.queryForList("""
            SELECT k.team_id,m.user_id FROM api_keys k JOIN team_members m ON m.team_id=k.team_id AND m.role='admin'
            WHERE k.key_hash=? AND k.team_id<>? AND (k.expires_at IS NULL OR k.expires_at>now()) AND k.permissions @> '["*"]'::jsonb
            ORDER BY m.joined_at,m.user_id LIMIT 1
            """,Json.hash(supplied),DemoWorkspace.TEAM);
        if(rows.isEmpty())throw unauthorized();
        return new Principal((UUID)rows.getFirst().get("team_id"),(UUID)rows.getFirst().get("user_id"));
    }
    private ApiException unauthorized(){return new ApiException(HttpStatus.UNAUTHORIZED,"Provide a valid X-API-Key");}
}
