#!/usr/bin/env bash
set -eu
# 仅用于全新 DS 元数据库，由 PostgreSQL 管理账号执行。
psql --username "${POSTGRES_USER:-postgres}" --dbname postgres -X -v ON_ERROR_STOP=1 <<'SQL'
\getenv ds_secret DS_META_PASSWORD
CREATE ROLE dsmeta LOGIN PASSWORD :'ds_secret';
CREATE DATABASE dolphinscheduler OWNER dsmeta;
SQL
