-- Run as checkpoint database owner, AFTER PostgresSaver.setup().
-- Supply psql variables reader_role and reader_password through your deployment secrets.
-- Existing login passwords are not reset. This grants SELECT only, no graph execution writes.
SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', :'reader_role', :'reader_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'reader_role')
\gexec
SELECT format('GRANT CONNECT ON DATABASE %I TO %I', current_database(), :'reader_role')
\gexec
GRANT USAGE ON SCHEMA public TO :"reader_role";
GRANT SELECT ON public.checkpoints, public.checkpoint_blobs, public.checkpoint_writes TO :"reader_role";
ALTER ROLE :"reader_role" SET default_transaction_read_only = on;
