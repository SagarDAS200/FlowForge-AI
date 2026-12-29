BEGIN;
-- For the disposable CI database ONLY. Verifies demo isolation even if private
-- records exist. This deliberately fake key is not an operational credential.
DO $$
BEGIN
    IF (SELECT rolsuper FROM pg_roles WHERE rolname = current_user) THEN
        RAISE EXCEPTION 'Cloud app role must not be a PostgreSQL superuser';
    END IF;
END $$;
INSERT INTO teams(id,name) VALUES ('c1c10000-0000-4000-8000-000000000001','CI private tenant');
INSERT INTO users(id,email,password_hash,team_id) VALUES (
    'c1c10000-0000-4000-8000-000000000002','cloud-ci@flowforge.invalid','disabled-ci-login',
    'c1c10000-0000-4000-8000-000000000001');
INSERT INTO team_members(team_id,user_id,role) VALUES (
    'c1c10000-0000-4000-8000-000000000001','c1c10000-0000-4000-8000-000000000002','admin');
INSERT INTO api_keys(team_id,name,key_hash,permissions) VALUES (
    'c1c10000-0000-4000-8000-000000000001','CI fake key',
    encode(sha256(convert_to('ci-fixture-not-a-real-key-1234567890','UTF8')),'hex'),'["*"]');
INSERT INTO jobs(id,team_id,job_type_id,status,payload,result,completed_at)
SELECT 'c1c10000-0000-4000-8000-000000000003','c1c10000-0000-4000-8000-000000000001',
    id,'completed','{"ciPrivate":true}','{"ciPrivate":true}',now()
FROM job_types WHERE name='echo';
COMMIT;
