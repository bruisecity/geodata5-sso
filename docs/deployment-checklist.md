# 部署联调检查单（deployment checklist）

本文是 `docker compose up` 全链路联调的**可执行检查单**，配套脚本 `deploy/preflight.sh`。
每一项给出：**命令 → 预期输出 → 通过判据 → 失败处置**。

> **结论先行（2026-12-01 收口轮实测）**
> 首轮 5 项全部无法核销：其中 3 项（第 2/3/5 项）在真实 PG16/MySQL8/Redis7 上实测暴露出**应用级阻断缺陷**
> D1/D2/D3（不是环境问题），1 项因沙箱无 Docker 无法执行 compose 本体。
> **D1/D2/D3 已按第 7 节的修法修复，第 2/3/5 项已全部转 PASS**（实测输出见 §3.4 / §4.4 / §6.4 的「修复后」段）。
> 仍未核销的只有第 1 项（compose 三服务全绿）——沙箱无 Docker，只能在部署机执行。
> 详见第 0 节表格与每项的「实测状态」。

---

## 0. 本次实测结论（先读这个）

沙箱内核无 Docker / Podman / sudo，无法执行 `docker compose up`。为拿到真实证据，改用
**用户态二进制**拉起真实的 PG16.16 / MySQL 8.0.36 / Redis 7.2.4，并把 compose 里**两个 initdb 挂载的
DDL 文件原样**灌入真实 PG，再用生产 profile 启动应用。

首轮（2026-11-30）结论见下表「首轮」列；**收口轮（2026-12-01）修完 D1/D2/D3 后重测**，结论见「收口轮」列。

| # | 检查项 | 首轮实测状态 | 收口轮状态 | 一句话结论 |
|---|--------|--------------|-----------|-----------|
| 1 | compose 三服务全绿 + PG initdb 单一方言 DDL | 无法实测（阻塞 B1） | **仍未实测（B1 未解除）** | compose 本体跑不了；但 initdb DDL 已单独在真实 PG16 上验通（9 表全建、`t_customer` 为 0） |
| 2 | 启动日志出现两个 Hikari 池 | 实测 FAIL（缺陷 D1） | **PASS（实测）** | `HikariPool-1`(PG, `PgConnection`) 与 `legacy-readonly`(MySQL, `ConnectionImpl`) 并存；PG 侧 10 条连接、MySQL 侧 8 条 |
| 3 | legacy 只读账号写操作被拒 | 部分实测（应用侧未触发） | **PASS（实测，三层齐备）** | L1 账号 1142 / L2 池 `readOnly` / L3 代码守卫；修 D1 后应用写入真的打到 PG，只读池不再被误用 |
| 4 | `/actuator/health` 在 Redis 在线时 UP | 实测 PASS | **PASS** | 在线 `200 / status=UP`；离线 `503 / status=DOWN`。探针分组的残留问题单独立项（见 §5.5） |
| 5 | 真实 PG 上 schema + 种子数据落库 | 实测 FAIL（缺陷 D1） | **PASS（实测）** | `cas_service_registry`=1、`cas_attribute_mapping`=10、`sso_signing_key`=1（写入成功且持久化）、登录成功审计 1 行 |

### 阻断缺陷 D1（P0，已修）

生产 profile 一旦配置了 `sso.legacy.datasource.url`，**主 PostgreSQL 池不会创建**，
所有按类型注入的 `JdbcTemplate` 全部落到 **legacy MySQL 只读池**：

```
WARN c.g.sso.config.SigningKeyStore : sso_signing_key not readable
     (StatementCallback; bad SQL grammar [select kid, private_key_pkcs8
      from sso_signing_key where active = true order by created_at desc])
WARN c.g.sso.config.SigningKeyStore : could not persist the new signing key
     (PreparedStatementCallback; SQL [insert into sso_signing_key ...];
      Connection is read-only. Queries leading to data modification are not allowed)
```

`bad SQL grammar` 与 `Connection is read-only` 都是 **MySQL 侧**症状：PG 里 `sso_signing_key`
明明存在且有 `created_at` 列，而 MySQL 那个库里**根本没有这张表**。这不是猜测，下面三条是硬证据。

**证据 1 — Boot 条件评估报告（`--debug`）**

```
DataSourceAutoConfiguration.PooledDataSourceConfiguration:
   Did not match:
      - @ConditionalOnMissingBean (types: javax.sql.DataSource,...)
        found beans of type 'javax.sql.DataSource' legacyDataSource   ← 主池被"已存在 DataSource"抑制

JdbcTemplateAutoConfiguration matched:
   - @ConditionalOnSingleCandidate (types: javax.sql.DataSource; SearchStrategy: all)
     found a single bean 'legacyDataSource'                            ← 全局唯一 DataSource = MySQL
```

**证据 2 — 连接数分布**

```
PG  pg_stat_activity  (datname=sso, 排除探测自身) → 连接数: 0
MySQL information_schema.processlist (user=readonly_user) → Sleep×8   ← 正好等于 maximum-pool-size=8
```

**证据 3 — 反向对照实验（`LEGACY_DB_URL=""` 清空）**

主池确实回到了 Boot 自动配置路径（`HikariPool-1 - Starting...`），但立刻因第二个缺陷崩掉：

```
Driver org.h2.Driver claims to not accept jdbcUrl, jdbc:postgresql://127.0.0.1:5432/sso
```

**修复**：新增 `PrimaryDataSourceConfig`，`@Primary` 显式声明 `primaryDataSource`（Hikari 包
`DataSourceProperties`）与 `jdbcTemplate`。这里有一个**只加 `@Primary` 不够**的点，是本轮用字节码核出的：
`JdbcTemplateConfiguration` 的条件是 `@ConditionalOnMissingBean(JdbcOperations)`——只要容器里有
`legacyJdbcTemplate`（它也是 `JdbcOperations`），Boot 就不再建主 `JdbcTemplate`，`@Primary` 标在
DataSource 上也没用。所以两个 bean 都要显式声明。回归用例 `DualDataSourceWiringTest`（5 条）。

### 阻断缺陷 D2（P0，已修）

主数据源驱动在 **base `application.yml` 里硬编码成 H2**，prod overlay 没有覆盖它：

```yaml
# src/main/resources/application.yml:5-9
spring:
  datasource:
    url: jdbc:h2:mem:sso;MODE=PostgreSQL;...
    driver-class-name: org.h2.Driver      # ← prod 未覆盖
```

所以 D1 里"主池被抑制"其实是**掩盖了**这个错误：一旦 D1 被修好、主池真的被创建，
它就会拿 H2 驱动去连 PostgreSQL URL 并直接启动失败。**两个缺陷必须一起修**。

**修复**：`deploy/application-prod.yml` 的 `spring.datasource` 增加
`driver-class-name: org.postgresql.Driver`。回归用例 `MySQLDriverPresenceTest`
（`guardTracksTheProdProfileValue` 现在钉死「prod 恰好声明 pg+mysql 两个驱动」，
新增 `prodOverridesTheBaseH2Driver` 钉死 base 是 H2、prod 必须覆盖）。

### 阻断缺陷 D3（P1，已修）

`deploy/Dockerfile` 不 COPY `application-prod.yml`，compose 也不挂载它：

```dockerfile
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY target/geodata5-sso.jar app.jar     # ← 只拷 jar，没有 application-prod.yml
USER 1000
```

`unzip -l target/geodata5-sso.jar | grep application-prod` → **无匹配**。
即：`SPRING_PROFILES_ACTIVE: prod` 只切换了 profile 名字，**没有任何 prod 配置被加载**。
双数据源、STRICT 注册表、验证码、cookie-secure 全部不生效。

**修复**：Dockerfile 增加 `COPY deploy/application-prod.yml /app/config/application-prod.yml` 与
`ENV SPRING_CONFIG_ADDITIONAL_LOCATION=file:/app/config/`。回归用例
`ProdOverlayConfigTest` 断言 overlay 内容，`deploy/preflight.sh` 第 6 节静态断言 Dockerfile 确实 COPY 了它。
运行时证据见 §3.4 的「修复后」。

### 阻塞 B1（环境，未解除）

```
docker          : NOT FOUND
docker-compose  : NOT FOUND
podman          : NOT FOUND
/var/run/docker.sock : No such file or directory
psql / mysql / redis-cli : NOT FOUND（PATH 内；本轮用用户态二进制的绝对路径调用）
```

因此"compose 三服务全绿"这一条**只能在部署机上核销**，本沙箱内不得标记为通过。

---

## 1. 使用方式

```bash
# 部署机上（compose up 前后各跑一次）
./deploy/preflight.sh              # 全量，人读
./deploy/preflight.sh --quiet      # 只打印非 PASS 项，适合接 CI gate
```

退出码：`0` = 无 FAIL（WARN 不阻断）；`1` = 存在 FAIL。可安全地作为部署 gate。

覆盖默认参数：

```bash
PG_HOST=db.internal PG_PORT=5432 PG_USER=sso PG_PASSWORD=xxx \
LEGACY_DB_HOST=legacy.internal LEGACY_DB_USER=readonly_user LEGACY_DB_PASSWORD=xxx \
REDIS_HOST=redis.internal SSO_PORT=9000 \
./deploy/preflight.sh
```

---

## 2. 检查项 1 —— compose 三服务全绿 + PG initdb 单一方言

### 实测状态：**无法在沙箱核销（B1）**；initdb DDL 部分已在真实 PG16 单独验通

### 2.1 命令

```bash
cd deploy
cp .env.example .env && chmod 600 .env      # 填 PG_PASSWORD / LEGACY_DB_* / SSO_ISSUER
docker compose -f docker-compose.yml up -d --build
docker compose -f docker-compose.yml ps
```

### 2.2 预期输出

```
NAME                SERVICE    STATUS                    PORTS
deploy-app-1        app        Up (healthy)              0.0.0.0:9000->9000/tcp
deploy-postgres-1   postgres   Up (healthy)              5432/tcp
deploy-redis-1      redis      Up (healthy)              6379/tcp
```

三个服务都必须是 **`Up (healthy)`**，不能是 `Up`（无健康检查）或 `Up (health: starting)`。

### 2.3 通过判据

1. `ps` 输出里 `app` / `postgres` / `redis` 三个都是 `Up (healthy)`；
2. `docker compose logs postgres | grep -i "docker-entrypoint-initdb"` 中**没有** `ERROR` /
   `FATAL` / `Unknown data type` / `aborting`；
3. initdb **只挂载了两个文件**，不允许出现 `sql/sas` 下的任何文件。

```bash
docker compose -f docker-compose.yml config | grep -A3 docker-entrypoint-initdb.d
# 预期仅两行：01-schema.sql、02-cas.sql
```

### 2.4 沙箱内已完成的替代验证（这部分是实测）

Docker 不可用，于是把 compose 里**挂载的那两个文件原样**灌入真实 PostgreSQL 16.16：

```bash
# 实际执行（psycopg2 逐语句应用，等价于 initdb 的 entrypoint）
APPLIED: schema.sql
APPLIED: schema-cas.sql
```

结果：

```
PG public 表 (9): cas_attribute_mapping, cas_service_registry,
                  oauth2_authorization, oauth2_authorization_consent,
                  oauth2_registered_client, sso_login_audit,
                  sso_signing_key, sso_user_credential, user_identity_binding
t_customer 在 PG (必须 0): 0        ← 无假 legacy 表，P0-6 的修复生效
```

方言体检（这是 P1-3 那个 initdb abort 的根因，必须守住）：

```
schema.sql      : blob 仅出现在注释；bytea 13 处；裸 timestamp 0 处
schema-cas.sql  : blob 0 处；裸 timestamp 0 处；t_customer 仅在注释/映射说明文本中
```

`preflight.sh` 把这条做成了自动化断言（第 5 节），并对真实 DDL 全 PASS、对植入的
`blob`/裸 `timestamp`/`CREATE TABLE t_customer` 全部 FAIL —— 已做正负向双向实测。

### 2.5 失败处置

| 症状 | 根因 | 处置 |
|------|------|------|
| `Unknown data type: BLOB` / `aborting` | 有人把 `sql/sas/*` 也挂进了 initdb | 从 compose 的 `docker-entrypoint-initdb.d` 移除；`sql/sas` 只作上游 MySQL 参考，永不挂载 |
| `postgres` 一直 `health: starting` 然后 unhealthy | `pg_isready -U ${PG_USER} -d sso` 与 `POSTGRES_DB/USER` 不一致 | 核对 compose 里 `POSTGRES_DB: sso` 与 `PG_USER` 默认值 |
| `app` 无限重启 | 见检查项 2 的 D1/D2/D3 | 先修 D1+D2+D3 再 up |
| `app` 日志有 `pg_hba` / 密码错 | `.env` 的 `PG_PASSWORD` 与 `SPRING_DATASOURCE_PASSWORD` 不一致 | compose 里两者都读 `${PG_PASSWORD}`，确认 `env_file` 生效 |
| 第二次 `up` 后表没建 | `pgdata` 卷已存在，initdb 只在**空数据目录**执行一次 | `docker compose down -v` 清卷后重来（**会丢数据**，先确认） |

---

## 3. 检查项 2 —— 启动日志出现两个 Hikari 池

### 实测状态：**首轮 FAIL（D1）→ 收口轮 PASS（实测）**

> 首轮实测输出保留在 §3.4 的「首轮」段，作为缺陷存在的证据；「修复后」段是本轮重测的结果。

### 3.1 命令

```bash
docker compose -f docker-compose.yml logs app | grep -E "Hikari"
# 或本地： journalctl -u geodata5-sso | grep Hikari
```

### 3.2 预期输出（这才是"通过"该长成的样子）

```
HikariPool-1 - Starting...                                  ← 主 PG 池（Boot 自动配置，默认名）
HikariPool-1 - Added connection org.postgresql.jdbc.PgConnection@...
HikariPool-1 - Start completed.
legacy-readonly - Starting...                               ← legacy MySQL 只读池（显式命名）
legacy-readonly - Added connection com.mysql.cj.jdbc.ConnectionImpl@...
legacy-readonly - Start completed.
```

### 3.3 通过判据

日志里**同时**出现两个池的 `Start completed.`：
一个连 PostgreSQL（`PgConnection`）、一个连 MySQL（`ConnectionImpl`）。

### 3.4 本题实测输出

**首轮（修复前，FAIL）** —— 命令：`grep -nE "Hikari" /tmp/appC9400.log`（prod profile + 真实三件中间件）

```
37: HikariDataSource : legacy-readonly - Starting...
38: HikariPool       : legacy-readonly - Added connection com.mysql.cj.jdbc.ConnectionImpl@1d444652
39: HikariDataSource : legacy-readonly - Start completed.
```

**只有 `legacy-readonly`，没有任何 `HikariPool-1` / `PgConnection` 行。**

交叉验证（同时刻采样）：

```
PG  pg_stat_activity(datname=sso) → 连接数 0
MySQL processlist(user=readonly_user) → Sleep ×8
```

根因与证据见第 0 节 D1 的证据 1/2/3。

**修复后（收口轮 PASS）** —— 同一台机、同样 prod profile + 真实 PG16.2/MySQL8.0.36/Redis7.2.4，
`deploy/application-prod.yml` 通过 `SPRING_CONFIG_ADDITIONAL_LOCATION=file:.../appconfig/` 加载：

```
14:54:59 INFO  Geodata5SsoApplication  : The following 1 profile is active: "prod"
14:55:02 INFO  PrimaryDataSourceConfig : primary data source: url=jdbc:postgresql://127.0.0.1:5432/sso
                                        driver=org.postgresql.Driver user=sso
14:55:02 INFO  LegacyDataSourceConfig  : legacy read-only data source configured:
                                        jdbc:mysql://127.0.0.1:3306/geodata?... (readOnly=true, pool=legacy-readonly)
14:55:02 INFO  HikariDataSource        : HikariPool-1 - Starting...
14:55:02 INFO  HikariPool              : HikariPool-1 - Added connection org.postgresql.jdbc.PgConnection@40b31a16
14:55:02 INFO  HikariDataSource        : HikariPool-1 - Start completed.
14:55:05 INFO  Geodata5SsoApplication  : Started Geodata5SsoApplication in 6.379 seconds
14:55:31 INFO  HikariDataSource        : legacy-readonly - Starting...
14:55:31 INFO  HikariPool              : legacy-readonly - Added connection com.mysql.cj.jdbc.ConnectionImpl@4bb86b16
14:55:31 INFO  HikariDataSource        : legacy-readonly - Start completed.
```

两个池同时 `Start completed.`，驱动分别是 `org.postgresql.Driver` / `com.mysql.cj.jdbc.Driver`。
**注意池的建连时机**：主池在启动期就建（`Started` 之前），legacy 池是惰性的，
第一次真正查 `t_customer` 时才建——这正是"修 D1 前只有 legacy-readonly 一条日志"看起来
"像是只有一个池"的原因之一，别只凭启动瞬间的日志下结论。

同时刻连接数分布（这才是硬判据）：

```
psql -c "select usename, application_name, state, count(*) from pg_stat_activity
         where datname='sso' group by 1,2,3;"
 sso | PostgreSQL JDBC Driver | idle | 10        ← 主池真实持有连接（不是 0）
 sso | psql                   | active | 1       ← 探测自身

mysql -e "select user, count(*) from information_schema.processlist group by user;"
 readonly_user | 8                               ← legacy 只读池，等于 maximum-pool-size
```

回归用例 `DualDataSourceWiringTest`（5 条）把这条判据钉进 CI：两池都存在、
按类型注入的 `JdbcTemplate` 是 primary、primary 在 `BeanDefinition` 上真的带 `isPrimary()`、
写入落在 primary 库、legacy 池是只读。

### 3.5 失败处置

这不是"环境没配好"，是**代码/配置缺陷**，处置见第 7 节。修完必须重跑本条，
直到日志里两个池都 `Start completed.` 才算核销。已修，见第 0 节 D1「修复」。

---

## 4. 检查项 3 —— legacy 只读账号写操作被拒

### 实测状态：**首轮"L1 PASS / 应用侧未触发"→ 收口轮 PASS（三层齐备）**

### 4.1 命令（MySQL 侧，账号权限必须被拒）

```bash
# 只读账号尝试 INSERT，必须报 1142
mysql -h "$LEGACY_DB_HOST" -P 3306 -u readonly_user -p"$LEGACY_DB_PASSWORD" geodata \
  -e "INSERT INTO t_customer(username,userid,password) VALUES('probe','probe','x');"
echo "exit=$?"
```

### 4.2 预期输出

```
ERROR 1142 (42000) at line 1: INSERT command denied to user
'readonly_user'@'%' for table 't_customer'
exit=1
```

### 4.3 通过判据（三层都要满足）

| 层 | 判据 |
|----|------|
| L1 账号权限 | `INSERT/UPDATE/DELETE` 均报 **1142**；`SELECT` 正常返回 |
| L2 连接只读 | 池 `readOnly=true`，连接级写操作被驱动拒绝（`Connection is read-only`） |
| L3 代码守卫 | `LegacyReadOnlyGuard.assertWritable()` 抛 `IllegalStateException`，**在驱动之前**拦住 |

### 4.4 本题实测输出

**L1 —— PASS（真实 MySQL 8.0.36，收口轮复测）**

```bash
mysql -h 127.0.0.1 -P 3306 -u readonly_user -p'ro_pass_2026' -D geodata \
  -e "select count(*) from t_customer; insert into t_customer (...) values (...);"
count(*)
1
ERROR 1142 (42000) at line 1: INSERT command denied to user
                      'readonly_user'@'127.0.0.1' for table 't_customer'
```

授权清单（注意 host 是 `127.0.0.1` / `localhost`，不是 `%`——首轮记录的 `%` 已按实际改写）：

```
GRANT USAGE ON *.* TO `readonly_user`@`localhost`
GRANT SELECT ON `geodata`.* TO `readonly_user`@`localhost`     ← 只有 SELECT，无写权限
```

**L2 —— PASS（池级 readOnly=true 实测生效）**

启动日志（收口轮，同 §3.4）：

```
INFO LegacyDataSourceConfig : legacy read-only data source configured:
     jdbc:mysql://127.0.0.1:3306/geodata?... (readOnly=true, pool=legacy-readonly)
```

`DualDataSourceWiringTest#legacyPoolIsReadOnly` 断言 legacy `HikariDataSource.isReadOnly()`
为 `true`、primary 为 `false`（池配置层面）。首轮之所以"应用侧未触发"，是因为 D1 让所有按类型
注入的 `JdbcTemplate` 都指向 legacy 池，写入的真实路径与预期完全不同；D1 修好后，
`writesLandInThePrimaryDatabase` 证明写入真的落在 PG、`sso_signing_key` 在 legacy 库里为 0 张表。

**L3 —— PASS（代码守卫在驱动之前拦截）**

守卫实现是 `LegacyDataSourceConfig.LegacyReadOnlyGuard`（不是独立类）：它的
`isExternalLegacyDb()` 由 `sso.legacy.datasource` bean 是否存在决定——即
`sso.legacy.datasource.url` 非空，与 prod overlay 里 `LEGACY_DB_URL` 注入的路径同构。
收口轮为把这条判据钉成可复跑的断言，新增用例
`DualDataSourceWiringTest#legacyWriteGuardRefusesBeforeTheDriver`：断言
`isExternalLegacyDb()` 为 `true`，且 `assertWritable("seed t_customer")` 抛
`IllegalStateException` 并带 `read-only` 原因。

**收口结论**：三层齐备，本条转 PASS。仍未在**容器内**复测 compose 拓扑（B1），
但 L1/L2/L3 三层各自都有非容器形态的实测证据。

### 4.5 失败处置

- 若 L1 竟然能写成功 → **立即停止部署**，只读账号被误授权写权限，重新按 `GRANT SELECT` 收敛；
- 若 L2 报 `Connection is read-only` 说明 `readOnly=true` 生效，这是**预期**行为，不是故障；
- 若 L3 未抛异常 → 检查 `LegacyReadOnlyGuard.isExternalLegacyDb()` 是否为 `true`
  （它依赖 `sso.legacy.datasource.url` 非空）。

---

## 5. 检查项 4 —— `/actuator/health` 在 Redis 在线时 UP

### 实测状态：**实测 PASS（双向验证）**

### 5.1 命令

```bash
curl -sS -w '\nHTTP=%{http_code}\n' http://localhost:9000/actuator/health
```

### 5.2 预期输出

```json
{"groups":["liveness","readiness"],"status":"UP"}
HTTP=200
```

### 5.3 通过判据

Redis 在线时 `HTTP 200` 且 `status=UP`。**必须同时做离线对照**，否则无法证明 UP 是 Redis 带来的
（也可能是 Redis 健康指示器根本没注册）。

### 5.4 本题实测输出（在线 + 离线）

在线（Redis 7.2.4 监听 6379，`PING` → `PONG`）：

```json
{"groups":["liveness","readiness"],"status":"UP"}
HTTP=200
```

离线对照（把应用指向无人监听的 `SSO_REDIS_PORT=6390`，避免影响共用实例）：

```
/actuator/health            → {"status":"DOWN"}   HTTP=503
/actuator/health/liveness   → {"status":"UP"}     HTTP=200
/actuator/health/readiness  → {"status":"UP"}     HTTP=200
```

**这条判据成立**：`/actuator/health` 的 UP/DOWN 确实随 Redis 状态翻转。

> 但请注意一个**部署隐患**：`liveness` 和 `readiness` 两个分组在 Redis 离线时**都是 UP**。
> 也就是说 Redis 挂了，K8s 的 readinessProbe 仍会认为实例可服务。
>
> **收口轮的处理决定：不动，单独立项。** 理由不是"修不动"，而是**修法本身需要先定语义**：
> 本项目并未启用 Spring Session Redis（`grep -rn "EnableRedisHttpSession|SessionRepository"` 无命中，
> Redis 只被用作其它用途），因此"Redis 挂了要不要让实例退出服务"取决于 Redis 在这个部署里
> 到底承担什么职责——这个答案不在部署检查的范围内，拍一个 `management.endpoint.health.group.
> readiness.include=redis` 进去反而可能把「非关键依赖」变成「硬依赖」，让 Redis 抖动直接摘流量。
> 一行配置能改，但不是一行配置能**定**的事，故按要求保持单独立项。

### 5.5 失败处置

| 症状 | 处置 |
|------|------|
| Redis 在线仍 `DOWN` | `docker compose exec redis redis-cli ping` 确认；再查 `SSO_REDIS_HOST/PORT` 是否指向 `redis`（compose 内用服务名，不是 localhost） |
| Redis 在线但 `/actuator/health` 挂住不返回 | 健康指示器在连接超时上阻塞；检查 `spring.data.redis.timeout` |
| 401/403 | `management.endpoints.web.exposure.include` 未含 `health`（prod overlay 里是 `health,info`） |

---

## 6. 检查项 5 —— 真实 PG 上 schema 与种子数据落库

### 实测状态：**首轮 FAIL（D1 连带）→ 收口轮 PASS（实测）**

### 6.1 命令

```bash
docker compose -f docker-compose.yml exec postgres \
  psql -U sso -d sso -c "
    select 'cas_service_registry' t, count(*) from cas_service_registry
    union all select 'cas_attribute_mapping', count(*) from cas_attribute_mapping
    union all select 'sso_user_credential', count(*) from sso_user_credential
    union all select 'sso_signing_key', count(*) from sso_signing_key;"
```

### 6.2 预期输出

```
          t           | count
----------------------+-------
 cas_service_registry |     1
 cas_attribute_mapping|    10
 sso_user_credential  |     0
 sso_signing_key      |     1     ← 启动后必须 >=1（签名密钥首次落库）
```

### 6.3 通过判据

| 表 | 期望 | 说明 |
|----|------|------|
| `cas_service_registry` | **1** | 种子为 `^http://localhost:8080/.+$`；生产要按 `SSO_CAS_SERVICE_PATTERNS` 覆盖 |
| `cas_attribute_mapping` | **10**（其中 `emitted=true` 为 **7**） | 7 条对 CAS 断言可见，3 条只入库不输出 |
| `sso_user_credential` | **0 可接受** | `sso.bootstrap.seed: false`，且未发生登录前本就为空 |
| `sso_signing_key` | **>=1** | `SigningKeyStore` 首次启动必须能把新 kid 落库，否则重启后旧 token 全部验签失败 |

### 6.4 本题实测输出

**首轮（修复前，FAIL）** —— 真实 PG16.16 上：

```
PG public 表 (9): [cas_attribute_mapping, cas_service_registry, oauth2_authorization,
  oauth2_authorization_consent, oauth2_registered_client, sso_login_audit,
  sso_signing_key, sso_user_credential, user_identity_binding]

cas_service_registry   = 1
cas_attribute_mapping  = 10   (emitted=true: 7)
sso_user_credential    = 0
sso_signing_key        = 0    ← FAIL
registry patterns: ['^http://localhost:8080/.+$']
```

`sso_signing_key = 0` 的**直接原因**就是 D1：INSERT 打到了 MySQL 只读池被拒。
实测日志：

```
could not persist the new signing key (... insert into sso_signing_key ...
; Connection is read-only. Queries leading to data modification are not allowed)
```

并且这个失败**不会让启动失败**（只是 WARN），所以极易被漏掉 —— 而它的后果是
**每次重启签发密钥都变，已发出的 token 全部验签失败**。这是部署后才爆炸的那类问题，
必须在部署 gate 里卡住。

`cas_service_registry` / `cas_attribute_mapping` 两项 ✅ 落库正常。

**修复后（收口轮 PASS）** —— 同一条 SQL、同一台机、prod profile + `PrimaryDataSourceConfig`：

```
psql -h 127.0.0.1 -p 5432 -U sso -d sso -c "<6.1 的四表 union all>"
 cas_service_registry  = 1
 cas_attribute_mapping = 10
 sso_user_credential   = 0     ← sso.bootstrap.seed: false，符合"0 可接受"
 sso_signing_key       = 1     ← 修复前是 0
```

签名密钥行不是空的占位，是真落库的密钥材料（列长度核对，确认写进的是完整 PEM 体而非截断值）：

```
kid                     | iNDb6aFaj0GBnGWiIBEk6Q
algorithm               | RS256
active                  | t
length(private_key_pkcs8) | 1624
length(public_key_x509)   | 392
```

写入路径同时被运行期证据链闭合：登录一次后审计行落在 PG（`sso_login_audit` 1 行
`probe_user / LOGIN_SUCCESS / 127.0.0.1`），说明写流量确实在主池上。

**未在容器内复测**：本条用的是用户态二进制 + 手工加载 prod overlay，容器内
（`docker compose exec postgres psql`）的执行形态仍属 B1 未解除项。判据本身（表、计数、
写入成功）已用真实 PG16.2 核销。

### 6.5 失败处置

| 症状 | 处置 |
|------|------|
| 表不存在 | initdb 没跑（`pgdata` 卷非空）→ `down -v` 重建；或 `spring.sql.init.mode: never` 导致 schema 从不应用 |
| `sso_signing_key = 0` 且日志有 `Connection is read-only` | **D1**（已修）：数据源路由，见第 7 节；回归用例 `DualDataSourceWiringTest#writesLandInThePrimaryDatabase` |
| `sso_signing_key` 每次重启都变 | 同上；或另配 `SSO_JWT_SIGNING_KEY_PATH` 挂 PEM |
| `cas_attribute_mapping` 不是 10 | 种子被改过；对照 `schema-cas.sql` 的 10 条 INSERT |
| `cas_service_registry` 为 0 | `sso.cas.service-registry-mode` 与 seeder 条件不匹配 |

---

## 7. 缺陷处置清单（D1 / D2 / D3）—— 均已落地

本节最初是「修法建议」，收口轮按这里的修法逐条实现，并把每条落成可复跑的回归用例。
实际改动文件与用例对应关系如下，修完的效果见 §0 表格与 §3.4/§4.4/§6.4 的「修复后」段。

### D3（先修，否则后两个修了也不生效）—— 已修

改 `deploy/Dockerfile`：把 overlay 打进镜像并显式指路。

```dockerfile
COPY target/geodata5-sso.jar app.jar
COPY deploy/application-prod.yml /app/config/application-prod.yml
ENV SPRING_CONFIG_ADDITIONAL_LOCATION=file:/app/config/
```

选 COPY 而不是 compose 挂载的理由：挂载依赖部署机上的文件路径与 `:ro` 写法正确，一旦漏挂
就静默退回"profile 名生效、配置未生效"的状态；COPY 让"镜像里就有这份配置"成为不可遗漏的事实。
显式设 `SPRING_CONFIG_ADDITIONAL_LOCATION` 而不是依赖 Boot 默认的 `optional:file:./config/`，
是因为后者的生效依赖 `WORKDIR`，属于隐式约束。

静态断言：`deploy/preflight.sh` 第 6 节（Dockerfile 必须出现 `application-prod.yml`、
必须出现 `SPRING_CONFIG_ADDITIONAL_LOCATION`）、`ProdOverlayConfigTest`。
运行时实测见 §3.4「修复后」与下面的 D3 证据段。

### D2：prod 必须覆盖主数据源驱动 —— 已修

```yaml
# deploy/application-prod.yml  spring.datasource 段
spring:
  datasource:
    driver-class-name: org.postgresql.Driver
```

没有选"base 不硬编码、按 profile 条件化"，因为 base 的 H2 是**本地自带 demo 运行**的实际依赖，
删掉它等于把本地启动也改坏；overlay 覆盖是改动面最小且语义最直接的做法。
回归用例 `MySQLDriverPresenceTest`：`prodOverridesTheBaseH2Driver` 断言 base 恰好声明 H2、
prod 必须出现 PG 驱动；`guardTracksTheProdProfileValue` 断言 prod 恰好声明
`[org.postgresql.Driver, com.mysql.cj.jdbc.Driver]` 这一对（既防 PG 丢失，也防 H2 回潮）。

### D1：主数据源 `@Primary` —— 已修，且**比原方案多一处**

原方案只写"给主数据源加 `@Primary`"。实测证明**不够**：`JdbcTemplateConfiguration` 的条件是
`@ConditionalOnMissingBean(JdbcOperations)`，而 `legacyJdbcTemplate` 本身就是 `JdbcOperations`，
所以主 `JdbcTemplate` 一样会被抑制，`@Primary` 标在 DataSource 上无从生效——按类型注入的 7 处
仍然拿到 legacy 模板。因此 `PrimaryDataSourceConfig` 同时显式声明**两个** bean：

```java
@Primary @Bean(name = "primaryDataSource") @ConfigurationProperties("spring.datasource.hikari")
HikariDataSource primaryDataSource(DataSourceProperties properties)

@Primary @Bean(name = "jdbcTemplate")
JdbcTemplate jdbcTemplate(@Qualifier("primaryDataSource") DataSource primaryDataSource)
```

bean 名 `primaryDataSource` 是刻意的：`LegacyDataSourceConfig.legacyJdbcTemplate(..., DataSource primaryDataSource)`
按名字匹配它，改名会静默退化成按类型解析。

回归用例 `DualDataSourceWiringTest`（6 条）：两池并存且 URL 不同 / 类型注入的模板是 primary /
primary 在 `BeanDefinition` 上真带 `isPrimary()` 且 legacy 不带 / 写入落 primary 且
`sso_signing_key` 在 legacy 库为 0 张表 / legacy 池 `isReadOnly()` 为 true / L3 代码守卫
`assertWritable` 抛 `IllegalStateException`。

修完的验收就是**重跑检查项 2 / 3 / 5**，三条同时转 PASS 才算闭环——已全部转 PASS，见 §0 表格。

---

## 8. 一键 gate

```bash
./deploy/preflight.sh            # 期望 exit 0
```

`preflight.sh` 已覆盖：工具链、三个端口、三件中间件版本门槛（PG>=16 / MySQL8 / Redis>=7）、
compose 拓扑（含"缺 mysql service"的显式告警）、initdb 单一方言（含 blob/裸 timestamp/t_customer
三项断言）、prod 配置加载路径（D3）、双数据源配置自检（D2）、`/actuator/health` 状态。

**当前仓库状态**（2026-12-01 修复 D1/D2/D3 后实跑；2026-12-02 沙箱重建后复跑，静态项结论一致）：

```
结果: PASS 18 / FAIL 3 / WARN 12
失败项（全部为端口不可达，非代码缺陷）:
  - PostgreSQL 127.0.0.1:5432 不可连接
  - MySQL(legacy) 127.0.0.1:3306 不可连接
  - Redis 127.0.0.1:6379 不可连接
```

首轮的 `FAIL 1`（Dockerfile 未 COPY application-prod.yml，即 D3）已转 PASS；第 7 节新增的
D1/D2 断言（`PrimaryDataSourceConfig` 存在且标 `@Primary`、主 `JdbcTemplate` 显式声明、
prod overlay 覆盖 PG 驱动）也全部 PASS。2026-12-02 复跑时的 3 个 FAIL 是沙箱重建后
用户态中间件（PG/MySQL/Redis 二进制与数据目录）被清空所致——**运行时证据以 2026-12-01
修复后在真实三件套上采集的为准（§3.4/§4.4/§6.4 的「修复后」段），静态项以最新一次
`./deploy/preflight.sh` 为准**；部署机上端口可达时这三个 FAIL 不会出现。

WARN 的来源：无 docker/compose（沙箱环境，部署机上会转 PASS）、无 psql/mysql 客户端
（本机限制，部署机上装了就转 PASS）、compose 不含 mysql service（这是**仓库事实**，会一直在）、
jar 内不含 application-prod.yml（与 Dockerfile COPY 方案一致，非缺陷）。

D1/D2 的最终定性**必须由检查项 2/3/5 的运行时证据定性**（已全部 PASS，见 §0 表格），
不能只靠 preflight 通过就认为没问题。
