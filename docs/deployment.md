# 部署说明

本文只写**部署时必须做的配置**与各自的环境变量。完整修复记录见 `docs/verification.md`。

## 1. 数据库

### 1.1 自有表（PostgreSQL，可写）

`deploy/docker-compose.yml` 的 postgres 服务在**首次启动**时执行 `src/main/resources/db/schema.sql`
与 `db/schema-cas.sql`（`CREATE TABLE IF NOT EXISTS`，幂等）。**只部署这一套 PostgreSQL 方言 DDL**。

`sql/sas/*.sql` 是 Spring Authorization Server 的**上游 MySQL 原文**，仅作参照，**不得**挂进 postgres 容器：
其中 `blob` 列会让 initdb 直接中断（`Unknown data type: "BLOB"`），全新生产库起不来。
`DdlDialectTest` 会断言 compose 实际挂载的每个 `.sql` 都不含 `blob` / 裸 `timestamp`，并把 `schema.sql` 与
`sql/sas/*` 的列集逐列比对——改任何一边的列，测试都会红。

| 变量 | 说明 |
|---|---|
| `SPRING_DATASOURCE_URL` | 形如 `jdbc:postgresql://postgres:5432/sso` |
| `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | 同上，compose 用 `PG_USER` / `PG_PASSWORD` 注入 |

### 1.2 legacy 表（MySQL，只读）

`t_customer` 等 legacy 表在既有 MySQL 里，**只读账号**访问，走独立的第二个 Hikari 池（`legacy-readonly`），
写操作被 `LegacyReadOnlyGuard` 拒绝。驱动为 `com.mysql.cj.jdbc.Driver`（`mysql-connector-j`，runtime scope）。

| 变量 | 说明 |
|---|---|
| `LEGACY_DB_URL` / `LEGACY_DB_USERNAME` / `LEGACY_DB_PASSWORD` | 留空则回落到主数据源，仅限本地 H2 联调 |

> `MySQLDriverPresenceTest` 会在构建期断言 `Class.forName("com.mysql.cj.jdbc.Driver")` 可加载，
> 并与 `deploy/application-prod.yml` 的 `driver-class-name` 对齐。驱动被删或换名，测试立刻红，
> 不会等到生产容器启动才发现。

## 2. CAS 服务白名单（必配，STRICT 模式下）

`service-registry-mode: STRICT`（即生产默认值）下，**未登记的服务一律拿不到票据**。
出厂种子只含 `localhost:8080`，仅供本地演示。**每个环境都必须按实际接入地址播种**，否则该环境的业务系统全部 403。

方式：环境变量 `SSO_CAS_SERVICE_PATTERNS`（等价 YAML `sso.cas.seed-service-patterns`），
逗号分隔，元素是**正则**（按 `cas_service_registry.service_pattern` 的语义整串匹配）。

```yaml
sso:
  cas:
    seed-service-patterns:
      - https://gis\.example\.gov\.cn/.*
      - https://report\.example\.gov\.cn/.*
```

```bash
SSO_CAS_SERVICE_PATTERNS='https://gis\.example\.gov\.cn/.*,https://report\.example\.gov\.cn/.*'
```

投放规则：

- 由 `CasServiceRegistrySeeder` 在启动时**幂等** upsert（已存在同 pattern 则跳过），可安全重复启动。
- 元素会在启动时校验正则可编译——写错的正则让容器**启动即失败**，而不是运行时静默不匹配。
- 只增不改：不会覆盖人工在库里改过的 `enabled` / `allow_proxy`。
- 未配置该变量时不播种任何东西；STRICT 模式下只打一行提示。

## 3. Cookie 与代理

| 配置 | 值 | 说明 |
|---|---|---|
| `server.servlet.session.cookie.same-site` | `lax` | 与 `CASTGC` 保持一致；跨站 POST 不带会话 |
| `sso.cas.cookie-secure`（prod） | `true` | 仅 HTTPS 下发 |
| `server.forward-headers-strategy` | `framework` | 反向代理后同源判定与 HTTPS 识别依赖它 |

`CASTGC` 与 `JSESSIONID` 均带 `HttpOnly` + `SameSite=Lax`。

## 4. 验证码

| 配置 | prod | local |
|---|---|---|
| `sso.cas.login-page.captcha-required` | `true` | `false` |
| `sso.cas.login-page.captcha-bypass-for-local-profile` | **`false`** | `true` |

基础配置里 bypass 默认 `false`，只有 `local` profile 显式打开。
历史上基础配置默认 `true` 而 prod 只设了 `captcha-required: true`、从未覆盖 bypass，
导致生产"开了验证码"却从不强制（`CaptchaEnforcementTest` 现在锁住这两种情况：
缺 `yzm`、错 `yzm` 都必须失败且不发票据）。

## 5. 启动与自检

```bash
docker compose -f deploy/docker-compose.yml up -d --build
curl -fsS http://localhost:9000/actuator/health   # 仅 health/info 暴露，其余需认证
```

`/actuator/metrics` 匿名应为 401；`/cas/login?service=<未登记>` 应为 403。
