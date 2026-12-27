-- PostgreSQL 15+. Flyway is the sole schema owner.
CREATE TYPE job_status AS ENUM ('pending','queued','running','retrying','completed','failed','cancelled','dead_lettered');
CREATE TYPE workflow_status AS ENUM ('draft','active','deprecated','archived');
CREATE TYPE workflow_run_status AS ENUM ('running','completed','failed','cancelled');
CREATE TYPE job_execution_status AS ENUM ('in_progress','succeeded','failed');
CREATE TYPE outbox_status AS ENUM ('pending','claimed','confirmed','skipped');
CREATE TYPE user_role AS ENUM ('admin','member','viewer');
CREATE TYPE worker_status AS ENUM ('active','inactive');

CREATE TABLE job_types (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), name VARCHAR(100) NOT NULL UNIQUE,
 handler_class VARCHAR(255) NOT NULL, default_timeout_seconds INT NOT NULL DEFAULT 300 CHECK(default_timeout_seconds>0),
 default_max_attempts INT NOT NULL DEFAULT 3 CHECK(default_max_attempts>0), schema JSONB NOT NULL DEFAULT '{}',
 created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE workers (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), host VARCHAR(255) NOT NULL,
 status worker_status NOT NULL DEFAULT 'active', registered_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 last_heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT now(), jobs_running INT NOT NULL DEFAULT 0 CHECK(jobs_running>=0),
 total_jobs_processed BIGINT NOT NULL DEFAULT 0 CHECK(total_jobs_processed>=0)
);
CREATE INDEX idx_workers_status_heartbeat ON workers(status,last_heartbeat_at);
CREATE TABLE system_metrics (
 id BIGSERIAL PRIMARY KEY, metric_name VARCHAR(100) NOT NULL, metric_value DOUBLE PRECISION NOT NULL,
 labels JSONB NOT NULL DEFAULT '{}', timestamp TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_system_metrics_name_ts ON system_metrics(metric_name,timestamp DESC);
CREATE TABLE teams (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), name VARCHAR(100) NOT NULL,
 created_at TIMESTAMPTZ NOT NULL DEFAULT now(), updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE users (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), email VARCHAR(255) NOT NULL UNIQUE,
 password_hash VARCHAR(255) NOT NULL, display_name VARCHAR(100),
 team_id UUID NOT NULL REFERENCES teams(id) ON DELETE RESTRICT,
 created_at TIMESTAMPTZ NOT NULL DEFAULT now(), updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE team_members (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), team_id UUID NOT NULL REFERENCES teams(id) ON DELETE CASCADE,
 user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE, role user_role NOT NULL DEFAULT 'member',
 joined_at TIMESTAMPTZ NOT NULL DEFAULT now(), UNIQUE(team_id,user_id)
);
-- User and primary membership must be inserted in a single transaction.
ALTER TABLE users ADD CONSTRAINT fk_users_primary_membership FOREIGN KEY(team_id,id)
 REFERENCES team_members(team_id,user_id) DEFERRABLE INITIALLY DEFERRED;
CREATE TABLE api_keys (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), team_id UUID NOT NULL REFERENCES teams(id) ON DELETE CASCADE,
 name VARCHAR(100) NOT NULL, key_hash VARCHAR(255) NOT NULL UNIQUE,
 permissions JSONB NOT NULL DEFAULT '[]', created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 expires_at TIMESTAMPTZ, last_used_at TIMESTAMPTZ
);
CREATE TABLE workflows (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), team_id UUID NOT NULL REFERENCES teams(id) ON DELETE CASCADE,
 name VARCHAR(255) NOT NULL, description TEXT, definition JSONB NOT NULL,
 version INT NOT NULL DEFAULT 1 CHECK(version>0), status workflow_status NOT NULL DEFAULT 'active',
 created_by UUID NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now(), updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 UNIQUE(team_id,name), UNIQUE(team_id,id),
 FOREIGN KEY(team_id,created_by) REFERENCES team_members(team_id,user_id) ON DELETE RESTRICT
);
CREATE TABLE workflow_steps (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), workflow_id UUID NOT NULL REFERENCES workflows(id) ON DELETE CASCADE,
 step_number INT NOT NULL CHECK(step_number>0), name VARCHAR(255) NOT NULL,
 job_type_id UUID NOT NULL REFERENCES job_types(id) ON DELETE RESTRICT,
 depends_on UUID[] NOT NULL DEFAULT '{}', condition JSONB, config JSONB NOT NULL DEFAULT '{}',
 UNIQUE(workflow_id,step_number), UNIQUE(workflow_id,id)
);
CREATE TABLE workflow_runs (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), team_id UUID NOT NULL, workflow_id UUID NOT NULL,
 parent_run_id UUID, status workflow_run_status NOT NULL DEFAULT 'running',
 current_step_count INT NOT NULL DEFAULT 0, total_steps INT NOT NULL DEFAULT 0,
 started_at TIMESTAMPTZ NOT NULL DEFAULT now(), completed_at TIMESTAMPTZ, error_message TEXT,
 context JSONB NOT NULL DEFAULT '{}', version INT NOT NULL DEFAULT 0, last_reconciled_at TIMESTAMPTZ,
 UNIQUE(workflow_id,id), UNIQUE(team_id,id),
 FOREIGN KEY(team_id,workflow_id) REFERENCES workflows(team_id,id) ON DELETE CASCADE,
 FOREIGN KEY(team_id,parent_run_id) REFERENCES workflow_runs(team_id,id) ON DELETE SET NULL(parent_run_id),
 CHECK(current_step_count>=0 AND total_steps>=current_step_count), CHECK(parent_run_id IS DISTINCT FROM id)
);
CREATE INDEX idx_workflow_runs_status ON workflow_runs(status,last_reconciled_at,started_at);
CREATE TABLE jobs (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), team_id UUID NOT NULL REFERENCES teams(id) ON DELETE CASCADE,
 job_type_id UUID NOT NULL REFERENCES job_types(id) ON DELETE RESTRICT,
 workflow_id UUID, workflow_run_id UUID, workflow_step_id UUID,
 idempotency_key VARCHAR(255), request_hash TEXT, status job_status NOT NULL DEFAULT 'pending',
 priority INT NOT NULL DEFAULT 0, payload JSONB NOT NULL DEFAULT '{}', result JSONB, error_message TEXT, error_details JSONB,
 attempt_count INT NOT NULL DEFAULT 0, max_attempts INT NOT NULL DEFAULT 3, timeout_seconds INT NOT NULL DEFAULT 300,
 created_at TIMESTAMPTZ NOT NULL DEFAULT now(), updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 started_at TIMESTAMPTZ, completed_at TIMESTAMPTZ, version BIGINT NOT NULL DEFAULT 0,
 locked_by UUID REFERENCES workers(id) ON DELETE RESTRICT, lease_token UUID, locked_until TIMESTAMPTZ,
 dispatch_generation BIGINT NOT NULL DEFAULT 1 CHECK(dispatch_generation>0), next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 failure_kind VARCHAR(40),
 UNIQUE(team_id,id), UNIQUE(workflow_id,workflow_run_id,workflow_step_id,id),
 CONSTRAINT fk_jobs_workflow FOREIGN KEY(team_id,workflow_id) REFERENCES workflows(team_id,id) ON DELETE RESTRICT,
 CONSTRAINT fk_jobs_workflow_run FOREIGN KEY(workflow_id,workflow_run_id) REFERENCES workflow_runs(workflow_id,id) ON DELETE RESTRICT,
 CONSTRAINT fk_jobs_workflow_step FOREIGN KEY(workflow_id,workflow_step_id) REFERENCES workflow_steps(workflow_id,id) ON DELETE RESTRICT,
 CONSTRAINT chk_jobs_workflow_tuple CHECK((workflow_id IS NULL AND workflow_run_id IS NULL AND workflow_step_id IS NULL)
 OR (workflow_id IS NOT NULL AND workflow_run_id IS NOT NULL AND workflow_step_id IS NOT NULL)),
 CONSTRAINT chk_jobs_attempt_count_nonneg CHECK(attempt_count>=0),
 CONSTRAINT chk_jobs_max_attempts_positive CHECK(max_attempts>0),
 CONSTRAINT chk_jobs_timeout_positive CHECK(timeout_seconds BETWEEN 1 AND 3600),
 CONSTRAINT chk_jobs_attempt_not_exceed_max CHECK(attempt_count<=max_attempts),
 CONSTRAINT chk_jobs_lease_consistency CHECK(
 (status='running' AND locked_by IS NOT NULL AND lease_token IS NOT NULL AND locked_until IS NOT NULL AND attempt_count>0)
 OR (status<>'running' AND locked_by IS NULL AND lease_token IS NULL AND locked_until IS NULL)),
 CHECK((idempotency_key IS NULL)=(request_hash IS NULL))
);
CREATE UNIQUE INDEX uq_jobs_idempotency ON jobs(team_id,idempotency_key) WHERE idempotency_key IS NOT NULL;
CREATE INDEX idx_jobs_status_priority ON jobs(status,priority DESC,created_at);
CREATE INDEX idx_jobs_team_status ON jobs(team_id,status,created_at DESC);
CREATE INDEX idx_jobs_workflow_run ON jobs(workflow_run_id);
CREATE INDEX idx_jobs_lease_expiry ON jobs(locked_until) WHERE status='running';
CREATE TABLE workflow_step_executions (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), workflow_id UUID NOT NULL, workflow_run_id UUID NOT NULL,
 step_id UUID NOT NULL, job_id UUID, status VARCHAR(50) NOT NULL DEFAULT 'pending'
 CHECK(status IN ('pending','scheduled','completed','failed','cancelled')),
 started_at TIMESTAMPTZ, completed_at TIMESTAMPTZ, error_message TEXT, result JSONB,
 UNIQUE(workflow_run_id,step_id), UNIQUE(job_id),
 FOREIGN KEY(workflow_id,workflow_run_id) REFERENCES workflow_runs(workflow_id,id) ON DELETE CASCADE,
 FOREIGN KEY(workflow_id,step_id) REFERENCES workflow_steps(workflow_id,id) ON DELETE CASCADE,
 FOREIGN KEY(workflow_id,workflow_run_id,step_id,job_id) REFERENCES jobs(workflow_id,workflow_run_id,workflow_step_id,id)
 ON DELETE SET NULL(job_id)
);
CREATE INDEX idx_step_executions_run ON workflow_step_executions(workflow_run_id,status);
CREATE TABLE job_executions (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), job_id UUID NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
 attempt_number INT NOT NULL CHECK(attempt_number>0), status job_execution_status NOT NULL DEFAULT 'in_progress',
 started_at TIMESTAMPTZ NOT NULL DEFAULT now(), completed_at TIMESTAMPTZ, error_message TEXT, error_stack TEXT,
 result JSONB, metrics JSONB NOT NULL DEFAULT '{}',
 worker_id UUID NOT NULL REFERENCES workers(id) ON DELETE RESTRICT, lease_token UUID NOT NULL,
 UNIQUE(job_id,attempt_number)
);
CREATE TABLE idempotent_actions (
 action_key VARCHAR(255) PRIMARY KEY, team_id UUID NOT NULL, job_id UUID NOT NULL,
 status VARCHAR(20) NOT NULL DEFAULT 'reserved' CHECK(status IN ('reserved','completed','failed','uncertain')),
 result JSONB, provider_reference TEXT, created_at TIMESTAMPTZ NOT NULL DEFAULT now(), completed_at TIMESTAMPTZ,
 FOREIGN KEY(team_id,job_id) REFERENCES jobs(team_id,id) ON DELETE RESTRICT
);
CREATE TABLE outbox_events (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), team_id UUID NOT NULL REFERENCES teams(id) ON DELETE CASCADE,
 event_type VARCHAR(100) NOT NULL, aggregate_type VARCHAR(50) NOT NULL DEFAULT 'job' CHECK(aggregate_type='job'),
 aggregate_id UUID NOT NULL, dedupe_key TEXT NOT NULL UNIQUE, payload JSONB NOT NULL,
 generation BIGINT NOT NULL CHECK(generation>0), status outbox_status NOT NULL DEFAULT 'pending',
 attempt_count INT NOT NULL DEFAULT 0, max_attempts INT NOT NULL DEFAULT 5,
 available_at TIMESTAMPTZ NOT NULL DEFAULT now(), created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 updated_at TIMESTAMPTZ NOT NULL DEFAULT now(), published_at TIMESTAMPTZ, claim_token UUID, claim_expires_at TIMESTAMPTZ,
 last_error TEXT,
 FOREIGN KEY(team_id,aggregate_id) REFERENCES jobs(team_id,id) ON DELETE CASCADE,
 CHECK(attempt_count>=0 AND max_attempts>0 AND attempt_count<=max_attempts),
 CHECK((status='claimed' AND claim_token IS NOT NULL AND claim_expires_at IS NOT NULL)
 OR (status<>'claimed' AND claim_token IS NULL AND claim_expires_at IS NULL)),
 CHECK((status='confirmed')=(published_at IS NOT NULL)),
 CHECK(status NOT IN ('pending','claimed') OR attempt_count<max_attempts)
);
CREATE INDEX idx_outbox_due_pending ON outbox_events(available_at,id) WHERE status='pending';
CREATE INDEX idx_outbox_claimed_expired ON outbox_events(claim_expires_at) WHERE status='claimed';
CREATE TABLE audit_logs (
 id UUID PRIMARY KEY DEFAULT gen_random_uuid(), team_id UUID NOT NULL REFERENCES teams(id) ON DELETE CASCADE,
 user_id UUID REFERENCES users(id) ON DELETE SET NULL, action VARCHAR(100) NOT NULL, resource_type VARCHAR(50) NOT NULL,
 resource_id UUID, details JSONB NOT NULL DEFAULT '{}', timestamp TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_audit_logs_team ON audit_logs(team_id,timestamp DESC);
INSERT INTO job_types(name,handler_class,default_timeout_seconds,default_max_attempts) VALUES
 ('data-transform','TransformHandler',30,3),('echo','EchoHandler',30,3),('demo-failure','FailureHandler',30,3)
 ON CONFLICT(name) DO NOTHING;
