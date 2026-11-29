-- ==============================================================================================
-- geodata5-sso - LOCAL PROFILE ONLY: the legacy user table
--
-- P0-6 fix (quality review 2026-11-29): this file used to live inside db/schema-cas.sql, which
-- deploy/docker-compose.yml mounted into PostgreSQL's docker-entrypoint-initdb.d. That meant the
-- production database silently grew its own t_customer table with a local surrogate primary key,
-- while the real legacy table lives in a separate MySQL instance reached read-only (strategy S1,
-- architecture 5.7.4). The table definition is therefore split out here and is applied ONLY by the
-- local and test profiles (see spring.sql.init.schema-locations). Production never creates it.
--
-- Types are the REAL production DDL, obtained 2026-11-27 (T-18 closed), not guesses:
--   username varchar(120)  - NO unique index in production (uniqueness not guaranteed); local H2
--                            needs a key for row identity, hence the local-only surrogate below.
--   userid   varchar(36)   - unique index in production, "CAS" + digits.
--   password varchar(50)   - hex_md5(pw + "{username}") is 32 chars and fits; BCrypt is 60 chars
--                            and does NOT fit -> BCrypt lives ONLY in sso_user_credential and the
--                            legacy column is never rewritten.
-- Production scale reference: ~380k rows (AUTO_INCREMENT = 385417).
--
-- NOTE: executed by Spring ScriptUtils - only "--" line comments are safe here.
-- ==============================================================================================

CREATE TABLE IF NOT EXISTS t_customer (
    -- local surrogate key; production has no primary key on username
    username     varchar(120) NOT NULL PRIMARY KEY,
    userid       varchar(36),
    real_name    varchar(128),
    work_for     varchar(255),
    email        varchar(255),
    mobile       varchar(64),
    created_from varchar(32),
    enabled      int NOT NULL DEFAULT 1,
    -- legacy semantics: hex_md5(pw + braced username) stored as plain text, compared verbatim;
    -- varchar(50) per production DDL - physically cannot hold BCrypt(60)
    password     varchar(50)
);
