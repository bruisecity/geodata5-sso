-- ==============================================================================================
-- geodata5-sso - core schema (Spring Authorization Server tables)
--
-- These three tables are the official Spring Authorization Server 7.1.3 DDL, translated to
-- PostgreSQL types. sql/sas/* holds the same three tables in the upstream MySQL spelling
-- (blob / timestamp) and is kept as reference material only - it is NOT deployed anywhere, see
-- deploy/docker-compose.yml for why.
--
-- P0-1 fix (quality review 2026-11-29): the oauth2_authorization table used to be missing the
-- user_code_* and device_code_* column groups (8 columns total) while carrying a user_info
-- column SAS 7.1.3 does not know. JdbcOAuth2AuthorizationService builds a fixed select list that
-- includes all of them, so any authorization-code exchange failed with BadSqlGrammarException
-- ("Column user_code_value not found") -> HTTP 500 on GET /oauth2/authorize. The column set below
-- matches the official DDL exactly, minus the MySQL/Postgres type difference.
--
-- P1-7 (re-review 2026-11-30): the paragraph that used to be here claimed "a test asserts both
-- declare the same column set". That test did not exist - `grep -rn "parity|column set" src/test`
-- hit two comments and nothing else. The claim is now true instead of deleted: DdlDialectTest
-- compares the column lists of this file against sql/sas/* column by column, and separately
-- asserts that everything deploy/docker-compose.yml mounts is PostgreSQL-typed.
--
-- NOTE: this file is executed by Spring's ScriptUtils. Only "--" line comments are safe here;
-- do not put a block-comment opener in any comment text, it is parsed as a real comment start.
-- ==============================================================================================

CREATE TABLE IF NOT EXISTS oauth2_registered_client (
    id varchar(100) NOT NULL,
    client_id varchar(100) NOT NULL,
    client_id_issued_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    client_secret varchar(200) DEFAULT NULL,
    client_secret_expires_at timestamp with time zone DEFAULT NULL,
    client_name varchar(200) NOT NULL,
    client_authentication_methods varchar(1000) NOT NULL,
    authorization_grant_types varchar(1000) NOT NULL,
    redirect_uris varchar(1000) DEFAULT NULL,
    post_logout_redirect_uris varchar(1000) DEFAULT NULL,
    scopes varchar(1000) NOT NULL,
    client_settings varchar(2000) NOT NULL,
    token_settings varchar(2000) NOT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE IF NOT EXISTS oauth2_authorization (
    id varchar(100) NOT NULL,
    registered_client_id varchar(100) NOT NULL,
    principal_name varchar(200) NOT NULL,
    authorization_grant_type varchar(100) NOT NULL,
    authorized_scopes varchar(1000) DEFAULT NULL,
    attributes bytea DEFAULT NULL,
    state varchar(500) DEFAULT NULL,
    authorization_code_value bytea DEFAULT NULL,
    authorization_code_issued_at timestamp with time zone DEFAULT NULL,
    authorization_code_expires_at timestamp with time zone DEFAULT NULL,
    authorization_code_metadata bytea DEFAULT NULL,
    access_token_value bytea DEFAULT NULL,
    access_token_issued_at timestamp with time zone DEFAULT NULL,
    access_token_expires_at timestamp with time zone DEFAULT NULL,
    access_token_metadata bytea DEFAULT NULL,
    access_token_type varchar(100) DEFAULT NULL,
    access_token_scopes varchar(1000) DEFAULT NULL,
    oidc_id_token_value bytea DEFAULT NULL,
    oidc_id_token_issued_at timestamp with time zone DEFAULT NULL,
    oidc_id_token_expires_at timestamp with time zone DEFAULT NULL,
    oidc_id_token_metadata bytea DEFAULT NULL,
    refresh_token_value bytea DEFAULT NULL,
    refresh_token_issued_at timestamp with time zone DEFAULT NULL,
    refresh_token_expires_at timestamp with time zone DEFAULT NULL,
    refresh_token_metadata bytea DEFAULT NULL,
    user_code_value bytea DEFAULT NULL,
    user_code_issued_at timestamp with time zone DEFAULT NULL,
    user_code_expires_at timestamp with time zone DEFAULT NULL,
    user_code_metadata bytea DEFAULT NULL,
    device_code_value bytea DEFAULT NULL,
    device_code_issued_at timestamp with time zone DEFAULT NULL,
    device_code_expires_at timestamp with time zone DEFAULT NULL,
    device_code_metadata bytea DEFAULT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE IF NOT EXISTS oauth2_authorization_consent (
    registered_client_id varchar(100) NOT NULL,
    principal_name varchar(200) NOT NULL,
    authorities varchar(1000) NOT NULL,
    PRIMARY KEY (registered_client_id, principal_name)
);

-- ==============================================================================================
-- sso_signing_key (P0-5): persisted RS256 signing keys so the JWKS contract survives restarts.
--
-- Before this table existed the authorization server generated a fresh key pair and a random kid
-- on every boot, so every restart invalidated all outstanding access tokens and id_tokens.
-- One row per key: `active` rows are published in JWKS (rotation grace), the newest active row
-- signs. Retire a key with `update sso_signing_key set active = false where kid = ?` once all
-- tokens it signed have expired.
-- ==============================================================================================
CREATE TABLE IF NOT EXISTS sso_signing_key (
    kid                    varchar(64) NOT NULL PRIMARY KEY,
    algorithm              varchar(16) NOT NULL DEFAULT 'RS256',
    private_key_pkcs8      text NOT NULL,
    public_key_x509        text,
    active                 boolean NOT NULL DEFAULT true,
    created_at             timestamp with time zone NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_signing_key_active ON sso_signing_key (active, created_at);
