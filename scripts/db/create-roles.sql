-- One-time setup of a database and the roles, run as a PostgreSQL superuser:
--   psql -U postgres -v db=asset -v owner_pw="'...'" -v app_pw="'...'" -v platform_pw="'...'" -v readonly_pw="'...'" -f create-roles.sql
-- db: the database (asset when left out; asset_staging for staging on the same server). The roles belong to the
-- server, not the database: a second run for another database keeps the roles and their passwords as they are (the
-- migrations name these roles, so every database on one server uses the same ones).
-- Locally the defaults in application-local.yml are asset_owner_local / asset_app_local.
-- Run it before the API's first start: Flyway (as asset_owner) then grants rights to these roles in V7.

\if :{?owner_pw} \else \set owner_pw '''asset_owner_local''' \endif
\if :{?app_pw} \else \set app_pw '''asset_app_local''' \endif
\if :{?platform_pw} \else \set platform_pw '''asset_platform_local''' \endif
\if :{?readonly_pw} \else \set readonly_pw '''asset_readonly_local''' \endif
\if :{?db} \else \set db asset \endif

-- Each role only when missing (\gexec runs the statement the SELECT returns):
-- asset_owner owns the schema, used only by Flyway migrations
SELECT format('CREATE ROLE asset_owner LOGIN PASSWORD %L', :owner_pw)
 WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'asset_owner') \gexec
-- asset_app: the running API, never the owner, never BYPASSRLS, so row-level security always applies
SELECT format('CREATE ROLE asset_app LOGIN PASSWORD %L NOSUPERUSER NOBYPASSRLS', :app_pw)
 WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'asset_app') \gexec
-- asset_platform: platform admin features, organisation status and verification only (rights granted in V7)
SELECT format('CREATE ROLE asset_platform LOGIN PASSWORD %L NOSUPERUSER NOBYPASSRLS', :platform_pw)
 WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'asset_platform') \gexec
-- asset_readonly: backups (pg_dump) and reporting checks, read only, and must see every row
SELECT format('CREATE ROLE asset_readonly LOGIN PASSWORD %L NOSUPERUSER BYPASSRLS', :readonly_pw)
 WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'asset_readonly') \gexec

CREATE DATABASE :"db" OWNER asset_owner;
\connect :"db"
ALTER SCHEMA public OWNER TO asset_owner;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO asset_app, asset_platform, asset_readonly;
