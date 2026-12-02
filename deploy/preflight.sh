#!/usr/bin/env bash
# =============================================================================
# geodata5-sso 部署前预检 (preflight)
#
# 目的：在 docker compose up 之前/之后，用可重复、可留痕的方式探测
#       "三件中间件 + 应用端口 + 配置真正生效" 是否就绪。
#
# 设计原则：
#   1) 只读。本脚本不建表、不写库、不启动/停止任何服务。
#   2) 不假设 docker 存在但也不因为 docker 缺失就整段跳过 ——
#      PG/MySQL/Redis 是外部托管时同样要能跑（用 --no-docker 或用 psql/mysql/redis-cli）。
#   3) 每一项都给出 PASS / FAIL / WARN 三态，最后按退出码聚合，
#      可以安全地接进 CI 或部署 runbook 的 gate。
#
# 退出码：0 = 全部 PASS（WARN 不算失败）；1 = 存在 FAIL
#
# 用法：
#   ./deploy/preflight.sh                 # 全量检查（在部署机上、compose up 前后都能跑）
#   ./deploy/preflight.sh --quiet         # 只打印非 PASS 项
#   ./deploy/preflight.sh --help
#
# 环境变量（都有默认值，按需覆盖）：
#   PG_HOST PG_PORT PG_DB PG_USER PG_PASSWORD
#   LEGACY_DB_HOST LEGACY_DB_PORT LEGACY_DB_NAME LEGACY_DB_USER LEGACY_DB_PASSWORD
#   REDIS_HOST REDIS_PORT REDIS_PASSWORD
#   SSO_PORT                # 应用监听端口（compose 里是 9000）
#   SSO_HEALTH_PATH         # 默认 /actuator/health
#   COMPOSE_FILE            # 默认 deploy/docker-compose.yml
#   PROD_OVERLAY            # 默认 deploy/application-prod.yml
# =============================================================================
set -uo pipefail

# ---------- 常量 ----------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

COMPOSE_FILE="${COMPOSE_FILE:-${SCRIPT_DIR}/docker-compose.yml}"
PROD_OVERLAY="${PROD_OVERLAY:-${SCRIPT_DIR}/application-prod.yml}"

PG_HOST="${PG_HOST:-127.0.0.1}"
PG_PORT="${PG_PORT:-5432}"
PG_DB="${PG_DB:-sso}"
PG_USER="${PG_USER:-sso}"

LEGACY_DB_HOST="${LEGACY_DB_HOST:-127.0.0.1}"
LEGACY_DB_PORT="${LEGACY_DB_PORT:-3306}"
LEGACY_DB_NAME="${LEGACY_DB_NAME:-geodata}"
LEGACY_DB_USER="${LEGACY_DB_USER:-readonly_user}"

REDIS_HOST="${REDIS_HOST:-127.0.0.1}"
REDIS_PORT="${REDIS_PORT:-6379}"

SSO_PORT="${SSO_PORT:-9000}"
SSO_HEALTH_PATH="${SSO_HEALTH_PATH:-/actuator/health}"

QUIET=0
for arg in "$@"; do
    case "${arg}" in
        --quiet) QUIET=1 ;;
        -h|--help) sed -n '2,30p' "${BASH_SOURCE[0]}" | sed 's/^# /  /;s/^#//'; exit 0 ;;
        *) echo "未知参数: ${arg}（用 --help）" >&2; exit 2 ;;
    esac
done

# ---------- 输出 ----------
C_PASS=$'\033[32m'; C_FAIL=$'\033[31m'; C_WARN=$'\033[33m'; C_HEAD=$'\033[1;36m'; C_OFF=$'\033[0m'
if [ ! -t 1 ]; then C_PASS=""; C_FAIL=""; C_WARN=""; C_HEAD=""; C_OFF=""; fi

PASS_N=0; FAIL_N=0; WARN_N=0
FAILED_ITEMS=()

section() { printf '\n%s[%s] %s%s\n' "${C_HEAD}" "$1" "$2" "${C_OFF}"; }
ok()   { PASS_N=$((PASS_N+1)); [ "${QUIET}" -eq 1 ] || printf '  %sPASS%s %s\n' "${C_PASS}" "${C_OFF}" "$1"; }
bad()  { FAIL_N=$((FAIL_N+1)); FAILED_ITEMS+=("$1"); printf '  %sFAIL%s %s\n' "${C_FAIL}" "${C_OFF}" "$1"; }
warn() { WARN_N=$((WARN_N+1)); [ "${QUIET}" -eq 1 ] || printf '  %sWARN%s %s\n' "${C_WARN}" "${C_OFF}" "$1"; }
note() { [ "${QUIET}" -eq 1 ] || printf '        %s\n' "$1"; }

have() { command -v "$1" >/dev/null 2>&1; }

# TCP 端口探测：不依赖 nc（容器镜像里往往没有）
tcp_open() {
    local host="$1" port="$2"
    timeout 3 bash -c "exec 3<>/dev/tcp/${host}/${port}" 2>/dev/null
}

# 取 compose 里某个 service 是否在运行（有 docker 时才可用）
compose_ps_state() {
    local svc="$1"
    have docker || { echo "no-docker"; return; }
    docker compose -f "${COMPOSE_FILE}" ps --format '{{.Service}} {{.State}}' 2>/dev/null \
        | awk -v s="${svc}" '$1==s {print $2; found=1} END{if(!found) print "absent"}'
}

echo "==================================================================="
echo " geodata5-sso 部署前预检"
echo " 时间    : $(date '+%Y-%m-%d %H:%M:%S %Z')"
echo " 主机    : $(hostname 2>/dev/null || echo unknown)"
echo " 仓库    : ${REPO_ROOT}"
echo " compose : ${COMPOSE_FILE}"
echo "==================================================================="

# =============================================================================
# 1. 工具链：docker / docker compose / 客户端
# =============================================================================
section "1" "工具链"

if have docker; then
    if docker version --format '{{.Server.Version}}' >/dev/null 2>&1; then
        ok "docker daemon 可用 ($(docker version --format '{{.Server.Version}}' 2>/dev/null))"
    else
        bad "docker 二进制存在但 daemon 不可达（检查 /var/run/docker.sock 权限或 DOCKER_HOST）"
    fi
else
    warn "docker 未安装/不在 PATH —— 若 PG/MySQL/Redis 是外部托管服务，可忽略；否则 compose up 无法执行"
fi

if have docker && docker compose version >/dev/null 2>&1; then
    ok "docker compose 可用 ($(docker compose version --short 2>/dev/null || echo '?'))"
elif have docker-compose; then
    warn "只有独立版 docker-compose（$(docker-compose version --short 2>/dev/null || echo '?')）；本项目文档用 'docker compose' 子命令，两者行为基本一致但 --format 支持不同"
else
    warn "docker compose 未安装 —— compose up 无法执行"
fi

for b in psql mysql redis-cli curl; do
    if have "${b}"; then ok "客户端 ${b} 可用"; else warn "客户端 ${b} 未安装（将退化为端口探测，版本校验能力受限）"; fi
done

# =============================================================================
# 2. 端口可达性（先探端口，再探协议）
# =============================================================================
section "2" "端口可达性"

probe() {
    local label="$1" host="$2" port="$3"
    if tcp_open "${host}" "${port}"; then
        ok "${label} ${host}:${port} 可连接"
        return 0
    else
        bad "${label} ${host}:${port} 不可连接"
        return 1
    fi
}

probe "PostgreSQL" "${PG_HOST}" "${PG_PORT}"
probe "MySQL(legacy)" "${LEGACY_DB_HOST}" "${LEGACY_DB_PORT}"
probe "Redis" "${REDIS_HOST}" "${REDIS_PORT}"
# 应用端口在前置检查阶段可能还没起来 —— 只提示，不算失败
if tcp_open "127.0.0.1" "${SSO_PORT}"; then
    ok "应用端口 127.0.0.1:${SSO_PORT} 已监听"
else
    warn "应用端口 127.0.0.1:${SSO_PORT} 未监听（compose up 之前属正常）"
fi

# =============================================================================
# 3. 版本门槛：PG>=16 / MySQL>=8 / Redis>=7
# =============================================================================
section "3" "中间件版本门槛"

# ---- PostgreSQL ----
pg_ver=""
if have psql; then
    pg_ver=$(PGPASSWORD="${PG_PASSWORD:-}" psql -h "${PG_HOST}" -p "${PG_PORT}" -U "${PG_USER}" \
             -d "${PG_DB}" -tAc "select current_setting('server_version_num')" 2>/dev/null) || pg_ver=""
fi
if [ -z "${pg_ver}" ] && have docker; then
    pg_ver=$(docker compose -f "${COMPOSE_FILE}" exec -T postgres \
             psql -U "${PG_USER}" -d "${PG_DB}" -tAc "select current_setting('server_version_num')" 2>/dev/null) || pg_ver=""
fi

if [ -n "${pg_ver}" ]; then
    pg_num=$(printf '%s' "${pg_ver}" | tr -d '[:space:]')
    if [ "${pg_num}" -ge 160000 ] 2>/dev/null; then
        ok "PostgreSQL server_version_num=${pg_num} (>=160000, 满足 PG16 要求)"
    else
        bad "PostgreSQL server_version_num=${pg_num} (<160000)；DDL 使用 bytea / timestamp with time zone，需 PG16+"
    fi
else
    warn "无法读取 PostgreSQL 版本（无 psql 且无 docker exec 通道）"
fi

# ---- MySQL ----
my_ver=""
if have mysql; then
    my_ver=$(mysql -h "${LEGACY_DB_HOST}" -P "${LEGACY_DB_PORT}" -u "${LEGACY_DB_USER}" \
             ${LEGACY_DB_PASSWORD:+-p"${LEGACY_DB_PASSWORD}"} -N -B \
             -e "select version()" 2>/dev/null) || my_ver=""
fi
if [ -n "${my_ver}" ]; then
    case "${my_ver}" in
        8.*) ok "MySQL version=${my_ver} (8.x, 满足 MySQL8 要求)" ;;
        5.*) bad "MySQL version=${my_ver} (5.x)；只读账号 + S1 策略按 MySQL8 验证" ;;
        *)   warn "MySQL version=${my_ver}（非 8.x，请人工确认兼容性）" ;;
    esac
else
    warn "无法读取 MySQL 版本（无 mysql 客户端；legacy MySQL 若外部托管请单独确认）"
fi

# ---- Redis ----
rd_ver=""
if have redis-cli; then
    rd_ver=$(redis-cli -h "${REDIS_HOST}" -p "${REDIS_PORT}" \
             ${REDIS_PASSWORD:+-a "${REDIS_PASSWORD}"} --no-auth-warning INFO server 2>/dev/null \
             | awk -F: '/^redis_version:/{print $2}' | tr -d '\r') || rd_ver=""
fi
if [ -z "${rd_ver}" ] && have docker; then
    rd_ver=$(docker compose -f "${COMPOSE_FILE}" exec -T redis \
             redis-cli INFO server 2>/dev/null \
             | awk -F: '/^redis_version:/{print $2}' | tr -d '\r') || rd_ver=""
fi
if [ -n "${rd_ver}" ]; then
    rd_major=$(printf '%s' "${rd_ver}" | cut -d. -f1)
    if [ "${rd_major}" -ge 7 ] 2>/dev/null; then
        ok "Redis redis_version=${rd_ver} (>=7, 满足 Redis7 要求)"
    else
        bad "Redis redis_version=${rd_ver} (<7)"
    fi
else
    warn "无法读取 Redis 版本（无 redis-cli；或用 PING 只能证明端口活着）"
fi

# =============================================================================
# 4. compose 拓扑一致性
# =============================================================================
section "4" "compose 拓扑一致性"

if [ -f "${COMPOSE_FILE}" ]; then
    ok "compose 文件存在: ${COMPOSE_FILE}"
else
    bad "compose 文件不存在: ${COMPOSE_FILE}"
fi

svc_list=$(awk '/^services:/{f=1;next} /^[a-zA-Z]/{if(f)exit} f && /^  [a-zA-Z0-9_.-]+:/{gsub(/[: ]/,"",$1); print $1}' "${COMPOSE_FILE}" 2>/dev/null)
note "compose 声明的 service: $(printf '%s' "${svc_list}" | tr '\n' ' ')"

for must in app postgres redis; do
    if printf '%s\n' "${svc_list}" | grep -qx "${must}"; then
        ok "compose 含必需 service '${must}'"
    else
        bad "compose 缺少必需 service '${must}'"
    fi
done

# legacy MySQL 是否在 compose 内 —— 当前仓库不含，必须显式记录，否则检查项 2/3 无从自动验证
if printf '%s\n' "${svc_list}" | grep -qx "mysql"; then
    ok "compose 内含 'mysql' service（legacy 库由 compose 托管）"
else
    warn "compose 不含 'mysql' service —— legacy MySQL 必须由外部提供（LEGACY_DB_URL 指向外部实例）。检查项 2/3 因此无法在 compose 内自动闭环"
fi

# =============================================================================
# 5. initdb 单一方言 DDL
# =============================================================================
section "5" "PG initdb DDL（必须单一方言）"

# 5.1 挂载清单：只允许 schema.sql + schema-cas.sql
mounted=$(grep -oE '/docker-entrypoint-initdb\.d/[^:]+' "${COMPOSE_FILE}" 2>/dev/null | sed 's#.*/##' | sort)
if [ -z "${mounted}" ]; then
    bad "未在 compose 中找到 docker-entrypoint-initdb.d 挂载 —— initdb 不会建表"
else
    note "initdb 挂载: $(printf '%s' "${mounted}" | tr '\n' ' ')"
fi

if printf '%s\n' "${mounted}" | grep -q "sas"; then
    bad "initdb 挂载了 sql/sas 下的文件（上游 MySQL 方言，含 blob，会 abort initdb）"
else
    ok "initdb 未挂载 sql/sas（上游 MySQL 参考件未进入 PG 容器）"
fi

# 5.2 两个被挂载的 DDL 文件是否为纯 PG 方言
for f in schema.sql schema-cas.sql; do
    path="${REPO_ROOT}/src/main/resources/db/${f}"
    if [ ! -f "${path}" ]; then bad "DDL 文件缺失: ${path}"; continue; fi

    # 剔除 SQL 行注释（-- 之后），避免注释里的 "blob"/"t_customer" 造成误判
    stripped=$(sed 's/--.*$//' "${path}")
    lower=$(printf '%s\n' "${stripped}" | tr '[:upper:]' '[:lower:]')

    # 归一化：先把合法的 PG 写法抹掉，再数剩余的裸 timestamp/datetime
    norm=$(printf '%s\n' "${lower}" \
           | sed -E 's/timestamp[[:space:]]+with[[:space:]]+time[[:space:]]+zone//g; s/timestamptz//g')

    blob_n=$(printf '%s\n' "${norm}" | grep -cw 'blob' || true)
    bare_ts=$(printf '%s\n' "${norm}" | grep -cE '(^|[^a-z_])(timestamp|datetime)([^a-z_]|$)' || true)

    ddl_ok=1
    if [ "${blob_n}" -gt 0 ]; then
        bad "${f} 含 MySQL 类型 'blob' ×${blob_n}（PG16 会报 Unknown data type）"; ddl_ok=0
    fi
    if [ "${bare_ts}" -gt 0 ]; then
        bad "${f} 含裸 'timestamp'/'datetime' ×${bare_ts} 行（instant 列必须 timestamp with time zone）"; ddl_ok=0
    fi
    if [ "${ddl_ok}" -eq 1 ]; then
        ok "${f} 为 PostgreSQL 方言（无 blob、无裸 timestamp）"
    fi

    if printf '%s\n' "${lower}" | grep -qE 'create[[:space:]]+table.*t_customer'; then
        bad "${f} 在 PG initdb 里建 t_customer —— 生产 PG 会长出假 legacy 表"
    else
        ok "${f} 未建 t_customer（t_customer 只存在于 MySQL / local profile）"
    fi
done

# =============================================================================
# 6. 生产配置是否真正会被加载  ★ 关键前置
# =============================================================================
section "6" "生产配置加载路径（application-prod.yml）"

if [ -f "${PROD_OVERLAY}" ]; then
    ok "生产 overlay 存在: ${PROD_OVERLAY}"
else
    bad "生产 overlay 不存在: ${PROD_OVERLAY}"
fi

# Dockerfile 是否把 prod overlay 打进镜像
dockerfile="${SCRIPT_DIR}/Dockerfile"
if [ -f "${dockerfile}" ]; then
    if grep -q "application-prod.yml" "${dockerfile}"; then
        ok "Dockerfile 打包了 application-prod.yml"
    else
        bad "Dockerfile 未 COPY application-prod.yml，且未设 spring.config.additional-location"
        note "→ 仅设 SPRING_PROFILES_ACTIVE=prod 不会加载任何 prod 配置：双数据源/STRICT 注册表/验证码/cookie-secure 全部不生效"
        note "→ 处置：在 compose 的 app.volumes 里挂载 ${PROD_OVERLAY}:/app/config/application-prod.yml:ro"
        note "        或用 SPRING_CONFIG_ADDITIONAL_LOCATION=file:/app/config/"
    fi
    if grep -qE "SPRING_CONFIG_ADDITIONAL_LOCATION|spring.config.additional-location" "${dockerfile}" "${COMPOSE_FILE}" 2>/dev/null; then
        ok "已配置 spring.config.additional-location"
    fi
else
    bad "Dockerfile 不存在: ${dockerfile}"
fi

# jar 里是否已含 application-prod.yml（若打包进去则第 6 节的失败不再成立）
jar="${REPO_ROOT}/target/geodata5-sso.jar"
if [ -f "${jar}" ] && have unzip; then
    if unzip -l "${jar}" 2>/dev/null | grep -q "application-prod.yml"; then
        ok "jar 内已含 application-prod.yml"
    else
        warn "jar 内不含 application-prod.yml（与 Dockerfile 结论一致）"
    fi
fi

# =============================================================================
# 7. 配置项自检：双数据源是否真的分开
# =============================================================================
section "7" "双数据源配置自检"

if [ -f "${PROD_OVERLAY}" ]; then
    main_url=$(grep -E '^ +url:' "${PROD_OVERLAY}" | head -1 | sed 's/^ +//')
    if printf '%s' "${main_url}" | grep -q "postgresql"; then
        ok "主数据源指向 PostgreSQL：${main_url}"
    else
        bad "主数据源不是 PostgreSQL：${main_url}"
    fi
    if grep -qE "driver-class-name: *org\.postgresql\.Driver" "${PROD_OVERLAY}"; then
        ok "prod overlay 覆盖主数据源驱动为 org.postgresql.Driver（D2）"
    elif grep -qE "driver-class-name: *org\.h2\.Driver" "${PROD_OVERLAY}"; then
        bad "prod overlay 仍显式声明 H2 驱动（D2 回归）"
    else
        bad "prod overlay 未覆盖 driver-class-name —— 会继承 base 的 org.h2.Driver 去连 PG URL（D2）"
    fi
fi

base_yml="${REPO_ROOT}/src/main/resources/application.yml"
if [ -f "${base_yml}" ]; then
    base_driver=$(awk '/datasource:/{f=1} f&&/driver-class-name:/{print $2; exit}' "${base_yml}" | tr -d ' ')
    note "base application.yml 主数据源驱动 = ${base_driver:-<未声明>}"
    if [ "${base_driver}" = "org.h2.Driver" ]; then
        if grep -qE "driver-class-name: *org\.postgresql\.Driver" "${PROD_OVERLAY}" 2>/dev/null; then
            note "base 的 H2 是本地 demo 依赖（保留）；prod overlay 已覆盖为 PG 驱动 —— D2 成立"
        else
            bad "base 硬编码 H2 驱动且 prod 未覆盖 → 主数据源会以 H2 驱动连 PG URL（D2）"
        fi
    fi
fi

# D1：主数据源必须显式声明并标 @Primary（只加 @Primary 而不声明 jdbcTemplate 不够，
# 因为 legacyJdbcTemplate 已是 JdbcOperations，会抑制 Boot 的主模板）。
primary_cfg="${REPO_ROOT}/src/main/java/cn/geodata/sso/config/PrimaryDataSourceConfig.java"
if [ -f "${primary_cfg}" ]; then
    ok "存在显式主数据源声明 PrimaryDataSourceConfig（D1）"
    if grep -q "@Primary" "${primary_cfg}"; then
        ok "主数据源 bean 标注了 @Primary（D1）"
    else
        bad "PrimaryDataSourceConfig 未标注 @Primary → 主池会重新被 legacy 池挤掉（D1）"
    fi
    if grep -qE "@Bean.*(jdbcTemplate|PRIMARY_JDBC_TEMPLATE)" "${primary_cfg}" \
       || grep -q "PRIMARY_JDBC_TEMPLATE" "${primary_cfg}"; then
        ok "主 JdbcTemplate 也已显式声明（D1 的第二处）"
    else
        warn "未显式声明主 JdbcTemplate —— legacyJdbcTemplate 会抑制它，按类型注入会落到只读池"
    fi
else
    bad "缺少 PrimaryDataSourceConfig → 配置了 legacy 数据源后主池不会被创建（D1）"
fi

ee=$(grep -cE "^\s*enabled: true" "${PROD_OVERLAY}" 2>/dev/null || echo 0)
note "sso.legacy.enabled 行数(参考) = ${ee}"

# =============================================================================
# 8. 应用健康（若已启动）
# =============================================================================
section "8" "应用健康端点"

if have curl && tcp_open "127.0.0.1" "${SSO_PORT}"; then
    body=$(curl -sS -m 10 -w '\n__HTTP=%{http_code}' "http://127.0.0.1:${SSO_PORT}${SSO_HEALTH_PATH}" 2>/dev/null)
    code=$(printf '%s' "${body}" | sed -n 's/__HTTP=//p')
    status=$(printf '%s' "${body}" | grep -oE '"status":"[A-Z]+"' | head -1 | cut -d'"' -f4)
    if [ "${status}" = "UP" ]; then
        ok "GET ${SSO_HEALTH_PATH} → HTTP ${code}, status=UP"
    else
        bad "GET ${SSO_HEALTH_PATH} → HTTP ${code}, status=${status:-<无>}"
        note "若 Redis 离线：/actuator/health 会 503 DOWN，但 /actuator/health/liveness 仍 UP —— 两者语义不同，不要混用探针"
    fi
    rb=$(curl -sS -m 10 "http://127.0.0.1:${SSO_PORT}/actuator/health/readiness" 2>/dev/null)
    note "readiness = ${rb}"
else
    warn "应用未启动或无 curl，跳过健康检查（compose up 之后再跑一次本脚本）"
fi

# =============================================================================
# 汇总
# =============================================================================
echo
echo "==================================================================="
printf ' 结果: %sPASS %d%s / %sFAIL %d%s / %sWARN %d%s\n' \
    "${C_PASS}" "${PASS_N}" "${C_OFF}" "${C_FAIL}" "${FAIL_N}" "${C_OFF}" "${C_WARN}" "${WARN_N}" "${C_OFF}"
if [ "${FAIL_N}" -gt 0 ]; then
    echo " 失败项："
    for it in "${FAILED_ITEMS[@]}"; do printf '   - %s\n' "${it}"; done
fi
echo "==================================================================="

if [ "${FAIL_N}" -gt 0 ]; then
    exit 1
fi
exit 0
