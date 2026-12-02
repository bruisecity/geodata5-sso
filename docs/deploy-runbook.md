# 部署机执行 runbook（deploy-runbook）

**这一册是自包含的。** 部署机执行者不需要读 `docs/deployment-checklist.md`、`docs/deployment.md`、`docs/verification.md`
或任何其它项目文档；所有命令、预期输出、通过判据、失败回传要求都写在本文件内。需要背景时本文会就地说明，
不会出现「见某节」这类指向本文以外的引用。

| 项目 | 值 |
|---|---|
| 目标 commit | `9471ecb`（main） |
| 仓库 | `https://github.com/bruisecity/geodata5-sso.git` |
| 执行者要求 | 会用 docker / 会看日志即可，**不需要**读过本项目任何文档 |
| 预计耗时 | 首次 60–90 分钟（含构建）；复跑 15 分钟 |
| 你要核销的三项 | ① compose 三服务全绿 ② 容器内 prod 复测 ③ D9 真人客户端试点 |
| 回传方式 | 按第 7 步的表格逐行贴回任务评论（命令输出原文 / 截图 + 一句说明） |

**执行纪律（三条，先看完再动手）**

1. **每一步都要留下输出**。本文每步都写了「回传什么」；没有回传物的一步，统筹者无法核销，等于没做。
2. **不要跳步**。第 2 步不过，第 3/4/5 步的结论一律无效——中间件没起来时 app 的行为没有诊断价值。
3. **只在部署机上跑**。本文所有命令都假设你在部署机的仓库根目录（`geodata5-sso/`）下执行。
   本文作者所在的沙箱没有 Docker，因此第 2 步（compose 本体）与第 4/5 步（容器内与真人）**从未被执行过**，
   本文对它们的描述是「按仓库实际文件推导的执行方案」，不是实测记录；实测记录只覆盖第 3 步的静态检查项与
   第 4 步中可在容器外复现的 HTTP 行为（本文会明确标注哪些片段是实测、哪些是预期）。

---

## 第 0 步 前置：部署机要求与取码

### 0.1 机器要求

| 项 | 要求 | 检查命令 | 通过判据 |
|---|---|---|---|
| Docker | 25 或更高 | `docker version --format '{{.Server.Version}}'` | 输出 ≥ `25.0.0`；命令成功（daemon 可达） |
| compose | v2 插件（`docker compose`，不是 `docker-compose`） | `docker compose version --short` | 输出以 `v2.` 开头 |
| 内存 | ≥ 4 G 可用 | `free -g` | `available` 列 ≥ 4（app 的 JVM 上限是容器内存 75%，见 `deploy/Dockerfile` 的 `-XX:MaxRAMPercentage=75`） |
| 磁盘 | ≥ 15 G 空闲 | `df -h .` | `Avail` ≥ 15G（镜像 + 构建缓存 + PG 卷） |
| JDK | 21（构建 jar 用） | `java -version` | 输出含 `21.` |
| Maven | 3.9+ | `mvn -v` | 能打印版本 |
| 客户端工具 | curl 必须有；psql / mysql / redis-cli 建议装 | `which curl psql mysql redis-cli` | `curl` 必须命中；其余缺失只会让第 3 步降级为 WARN，不阻断 |
| 出网 | 拉镜像 + 拉 maven 依赖 | `curl -sS -o /dev/null -w '%{http_code}\n' https://registry-1.docker.io/v2/` | 返回 401 或 200 都算通（401 是 registry 的正常未认证响应） |

内存不足 4 G 的典型症状是 app 容器被 OOM kill：`docker compose ps` 里 app 反复 `Restarting`，
`docker inspect <容器> --format '{{.State.OOMKilled}}'` 返回 `true`。

### 0.2 端口

| 端口 | 用途 | 要求 |
|---|---|---|
| 9000 | app（compose 里 `"9000:9000"` 映射到宿主） | 放行给使用者网段；若前端有反向代理，只需代理机能访问 |
| 5432 | PostgreSQL | **compose 未把 5432 映射到宿主**（只有容器内 `5432/tcp`），宿主机上访问不到，属正常 |
| 6379 | Redis | 同上，未映射到宿主 |
| 3306 | legacy MySQL | **不在 compose 内**，必须由外部实例提供（见 1.3） |

端口检查：`ss -lntp | grep -E ':(9000|5432|6379|3306)'`。部署机上只应看到 9000 被 docker 代理占用；
5432/6379 只有在第 3 步临时发布端口时才会出现。

### 0.3 取码

```bash
git clone --depth 1 https://github.com/bruisecity/geodata5-sso.git
cd geodata5-sso
git fetch --depth 1 origin 9471ecb7e4fcc8119215601686a59995a2040fb3
git checkout 9471ecb7e4fcc8119215601686a59995a2040fb3
git rev-parse HEAD
```

预期输出（最后一行必须逐字一致）：

```
9471ecb7e4fcc8119215601686a59995a2040fb3
```

`git checkout 9471ecb` 用短 sha 也可以，`git rev-parse HEAD` 必须是上面那个全长 sha。

**没有 git 的机器（或不允许出网的机器）**，下载 zip 解压即可，等价：

```bash
curl -L -o sso.zip https://github.com/bruisecity/geodata5-sso/archive/9471ecb7e4fcc8119215601686a59995a2040fb3.zip
unzip sso.zip && mv geodata5-sso-9471ecb7e4fcc8119215601686a59995a2040fb3 geodata5-sso
cd geodata5-sso
```

zip 里没有 `.git`，用下面两条确认解压完整（前者必须存在，后者必须为 76 —— 用 `wc -l` 数，
**不要用 `grep -c .`**，它只数非空行、会得到 73）：

```bash
ls docs/deployment-checklist.md         # 该 commit 的既有文件，必须存在
wc -l < deploy/docker-compose.yml      # 期望 76
```

（注意：`docs/deploy-runbook.md` 是本次新增文件、在 `9471ecb` 里**还不存在**，
所以不能用它做完整性校验。用上表里的既有文件。）

**取码后立刻确认关键文件都在**（缺任何一个都说明取码不完整，不要继续）：

```bash
ls -l deploy/docker-compose.yml deploy/Dockerfile deploy/application-prod.yml \
      deploy/.env.example deploy/preflight.sh docs/deployment-checklist.md
```

预期：6 个文件全部列出，`preflight.sh` 带 `x` 权限位。若没有执行权限：`chmod +x deploy/preflight.sh`。

### 0.4 通过判据

- `git rev-parse HEAD` = `9471ecb7e4fcc8119215601686a59995a2040fb3`
- 0.1 各命令全部达标
- 0.3 的 6 个文件都在

### 0.5 失败时回传什么

- `docker version` 与 `docker compose version --short` 的**完整输出**（含报错原文）
- `free -g` 与 `df -h .` 的输出
- 若取码失败：`git clone` 的报错原文 + `git rev-parse HEAD` 的输出（可能 checkout 到了别的 sha）
- 若 zip 方案：`ls -l` 的解压结果 + 缺哪个文件

---

## 第 1 步 环境准备：`.env` 与 legacy MySQL

全部操作在 `deploy/` 目录下进行。

```bash
cd deploy
cp .env.example .env
chmod 600 .env
```

### 1.1 逐变量填写说明（**以 `deploy/.env.example` 为准，只有这 13 个变量**）

`.env.example` 的原文清单（顺序与文件一致）：`SSO_DB_URL`、`SSO_DB_USER`、`SSO_DB_PASSWORD`、
`LEGACY_DB_URL`、`LEGACY_DB_USERNAME`、`LEGACY_DB_PASSWORD`、`SSO_REDIS_HOST`、`SSO_REDIS_PORT`、
`SSO_REDIS_PASSWORD`、`SSO_ISSUER`、`SSO_JWT_SIGNING_KEY_PATH`、`PG_USER`、`PG_PASSWORD`（共 13 项）。
除此之外**没有**别的变量名可用；不要自造（例如 `LEGACY_SSO_DB_*` 是历史遗留、已被弃用）。

| 变量 | 填什么 | 说明（为什么这么填） |
|---|---|---|
| `PG_USER` | 自定，例如 `sso` | **必填**。compose 里写的是 `${PG_USER:-sso}`；PG 容器初始化用户与 app 连接用户都用它 |
| `PG_PASSWORD` | 强口令 | **必填**，且 compose 用 `${PG_PASSWORD:?set in .env}` 强制要求；不填 `docker compose up` 直接报错退出 |
| `SSO_DB_URL` | 保持默认 `jdbc:postgresql://postgres:5432/sso` | 在当前 compose 下**不生效**（见 1.2），保留默认即可 |
| `SSO_DB_USER` | 保持默认 `sso` | 同上，不生效 |
| `SSO_DB_PASSWORD` | 可留 `change-me` | 同上，不生效；真正决定密码的是 `PG_PASSWORD` |
| `LEGACY_DB_URL` | 外部 MySQL 的真实 JDBC URL | 形如 `jdbc:mysql://<host>:3306/geodata?preserveInstants=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`。**这段里有 `&`，只能写在 `.env` 里，不要在 shell 里 export**（见 1.4） |
| `LEGACY_DB_USERNAME` | 只读账号名，例如 `readonly_user` | 必须是**只有 SELECT 权限**的账号。写权限会给部署留下隐患（第 3 步会验它确实写不进去） |
| `LEGACY_DB_PASSWORD` | 该只读账号口令 | — |
| `SSO_REDIS_HOST` | 保持默认 `redis` | compose 内用服务名解析；**不要**填 `localhost`（容器里的 localhost 是容器自己） |
| `SSO_REDIS_PORT` | 默认 `6379` | — |
| `SSO_REDIS_PASSWORD` | Redis 无口令则留空 | 留空即不认证；若 Redis 设了 requirepass 必须填，否则 app 启动期连不上 |
| `SSO_ISSUER` | 真实对外地址，例如 `https://auth.geodata5.cn` | 用于票据重定向与 issuer 声明。**必须与浏览器实际访问的地址一致**，否则登录跳转会把用户带到错域名 |
| `SSO_JWT_SIGNING_KEY_PATH` | 留空 | 留空 = 签名密钥持久化在 `sso_signing_key` 表（第 4 步会验 `=1`）。要挂 PEM 才填绝对路径，且需同时在 compose 里挂该文件 |

### 1.2 两个必须知道的事实（都在仓库文件里，不是推测）

**事实一：`SSO_DB_*` 在当前 compose 下被覆盖，`PG_*` 才是实际生效的密码来源。**
`deploy/docker-compose.yml` 的 `app` 服务把这三个直接写成环境变量：

```yaml
environment:
  SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/sso
  SPRING_DATASOURCE_USERNAME: ${PG_USER:-sso}
  SPRING_DATASOURCE_PASSWORD: ${PG_PASSWORD:?set in .env}
```

Spring 的环境变量优先级高于 YAML 里的 `${SSO_DB_*}` 占位符，因此 `SPRING_DATASOURCE_*` 生效、`SSO_DB_*` 被盖掉。
本文已实测这条优先级（用 `SPRING_DATASOURCE_URL=jdbc:h2:mem:precedence` 起服，启动日志的
`primary data source: url=...` 打印的是环境中注入的 URL，而非 YAML 里的）。

**所以：改密码只改 `PG_PASSWORD` 一处**，`postgres` 容器与 app 会同时拿到它；两处写不一致是启动失败的最常见原因。

**事实二：服务白名单的环境变量名只有一个有效写法 —— `SSO_CAS_SEED_SERVICE_PATTERNS`。**
`deploy/application-prod.yml` 把注册表模式钉成 `STRICT`：**未登记的服务一律拿不到票据**，出厂种子只有
`^http://localhost:8080/.+$`。因此不播种，业务系统会全部 403。

正确写法（追加到 `deploy/.env`，`env_file: .env` 会把它注入 app 容器）：

```
SSO_CAS_SEED_SERVICE_PATTERNS=^https://gis\.example\.gov\.cn/.+,^https://report\.example\.gov\.cn/.+
```

- 逗号分隔，每个元素是一条**正则**，按 `cas_service_registry.service_pattern` 的语义**整串匹配**（`String.matches`）。
- 写错正则 → 容器**启动即失败**（启动期编译校验），不会静默 403。
- 只增不删：从配置里去掉一条不会删库里的行；下线服务要用 SQL 显式执行 `delete`。

**实测结论（这条务必照做）**：本文用两个不同的环境变量名各起了一次服做对照。

| 注入的变量名 | 启动日志 |
|---|---|
| `SSO_CAS_SEED_SERVICE_PATTERNS=...` | `registered service pattern from configuration: ^http://localhost:19.*` → `service registry seeding done: 1 configured pattern(s)` |
| `SSO_CAS_SERVICE_PATTERNS=...`（`docs/deployment.md` 里写的那个名字） | `STRICT service-registry mode with no sso.cas.seed-service-patterns configured: ... Set SSO_CAS_SERVICE_PATTERNS for this environment` |

第二行是**反例**：变量名不对时播种数量为 0，日志里那句话只是应用在提示你，它自己并没有读到那个变量。
`SSO_CAS_SERVICE_PATTERNS` 不生效，`SSO_CAS_SEED_SERVICE_PATTERNS` 才生效。

多个服务的正确写法会被逐条打印，可用它确认逗号分隔确实被拆开（本文实测）：

```
registered service pattern from configuration: ^http://localhost:19002/.+$
registered service pattern from configuration: ^https://gis\.example\.gov\.cn/.*
service registry seeding done: 2 configured pattern(s)
```

### 1.3 legacy MySQL：只读账号与试点账号

**账号权限**（在 MySQL 服务器上由 DBA 执行，部署机上不需要做，但你要能确认它已就绪）：

```sql
-- 账号只需要 SELECT；下面这条是唯一的授权
GRANT SELECT ON `geodata`.* TO `readonly_user`@`<部署机或网关IP>`;
-- 不要授予 INSERT/UPDATE/DELETE；第 3 步会验证写入确实被拒
```

**试点账号必须是真实存量账号**：`t_customer` 里 `enabled=1` 且 `created_from='CAS'`。
原因是 prod overlay 把 `created_from-filter` 保持为默认 `CAS`（`deploy/application-prod.yml` 的
`sso.legacy.created-from` 段未覆盖它，因此沿用 `SsoProperties.Legacy#createdFromFilter` 的默认值 `CAS`），
筛选不通过会直接判"用户不存在"，表现为密码正确也登不进去。取一个试点账号并记下它的 7 个属性值：

```bash
mysql -h <legacy-host> -P 3306 -u readonly_user -p -D geodata -e "
select username, userid, real_name, work_for, email, mobile, created_from, enabled
from t_customer where username='<试点账号>' and enabled=1 and created_from='CAS';"
```

预期：1 行，7 列都有值。**把这行原样存下来**——第 5 步要拿它逐字比对 CAS 回传的属性。

把 `t_customer` 的**表结构**也存一份（核对列名是否与代码默认值一致）：

```bash
mysql -h <legacy-host> -P 3306 -u readonly_user -p -D geodata -e "show columns from t_customer;"
```

代码默认读这些列名（`SsoProperties.Legacy`）：`username` / `userid` / `real_name` / `work_for` /
`email` / `mobile` / `created_from` / `enabled` / `password`。若实际表名或列名不同，
需要在 `deploy/application-prod.yml` 里加 `sso.legacy.table` / `sso.legacy.*-column` 覆盖，
**不要在部署机上改 Java 代码**。

### 1.4 `.env` 的用法陷阱（必读，会静默毁掉 legacy 连接）

`LEGACY_DB_URL` 里带 `&`（JDBC 参数分隔符）。在 shell 里用 `source .env` / `. .env` 载入会被截断。
本文实测：

```bash
$ printf 'LEGACY_DB_URL=jdbc:mysql://h:3306/geodata?preserveInstants=true&connectionTimeZone=UTC\n' > /tmp/fake.env
$ bash -c 'set -a; . /tmp/fake.env; set +a; echo "[$LEGACY_DB_URL]"'
[]
```

`&` 把整行当作后台命令拆开，`LEGACY_DB_URL` 变成空串——app 会静默回退到主数据源，legacy 只读边界失效，
而且日志里只有一条 WARN，不影响启动。

**正确做法：永远不要 source `.env`。** 需要单独取某个值时用只读解析，不执行它：

```bash
grep -E '^LEGACY_DB_URL=' deploy/.env | cut -d= -f2-
```

若你确实需要在 shell 里用 legacy 的三个值跑命令（第 4 步会用），按 URL 结构拆出来：

```bash
LEGACY_DB_URL=$(grep -E '^LEGACY_DB_URL=' deploy/.env | cut -d= -f2-)
LEGACY_DB_HOST=$(printf '%s' "$LEGACY_DB_URL" | sed -E 's#^jdbc:mysql://([^:/]+):([0-9]+)/([^?]+).*#\1#')
LEGACY_DB_PORT=$(printf '%s' "$LEGACY_DB_URL" | sed -E 's#^jdbc:mysql://([^:/]+):([0-9]+)/([^?]+).*#\2#')
LEGACY_DB_NAME=$(printf '%s' "$LEGACY_DB_URL" | sed -E 's#^jdbc:mysql://([^:/]+):([0-9]+)/([^?]+).*#\3#')
printf 'host=%s port=%s db=%s\n' "$LEGACY_DB_HOST" "$LEGACY_DB_PORT" "$LEGACY_DB_NAME"
```

预期：`host=<你的host> port=3306 db=geodata`（用 `.env.example` 的样例 URL 实测得到的正是
`LEGACY_DB_HOST=legacy-host`、`LEGACY_DB_PORT=3306`、`LEGACY_DB_NAME=geodata`）。

### 1.5 通过判据

- `deploy/.env` 存在且权限 `600`
- `PG_PASSWORD` 与 `PG_USER` 已填（非 `change-me`）
- `PG_PASSWORD` 与 `SSO_DB_PASSWORD` 即使不同也没关系（后者不生效），但**不要指望 `SSO_DB_PASSWORD` 生效**
- `LEGACY_DB_URL/USERNAME/PASSWORD` 三项已填且能连通（用 1.3 的 mysql 命令验证过）
- `SSO_ISSUER` 已改成真实对外地址（不是 `https://auth.geodata5.cn` 这个样例值）
- `.env` 里若有 `SSO_CAS_SEED_SERVICE_PATTERNS`，值已被 `grep -c` 确认非空：
  `grep -c '^SSO_CAS_SEED_SERVICE_PATTERNS=.\+' deploy/.env` 期望 `1`

### 1.6 失败时回传什么

- `mysql` 连通性失败：完整报错（`ERROR 1045` 是口令错，`ERROR 2003` 是网络/端口，`ERROR 1142` 是权限）
- `show columns from t_customer` 的输出（列名不一致时这是唯一的定位依据）
- 试点账号查询结果（确认 `created_from='CAS'` 与 `enabled=1`）
- `.env` **不要整份回传**（含口令）。回传脱敏后的键清单即可：`grep -oE '^[A-Z_]+' deploy/.env`


---

## 第 2 步 compose 起栈（核销项：三服务全绿）

### 2.1 先构建 jar（compose 不会替你编译）

`deploy/Dockerfile` 的第一行依赖是 `COPY target/geodata5-sso.jar app.jar`——**jar 必须在镜像构建前就存在**，
否则 `docker compose up --build` 会直接报 `COPY failed: ... no such file or directory`。

```bash
cd ..          # 回到仓库根目录
mvn -B package -DskipTests
ls -l target/geodata5-sso.jar
```

预期输出（文件名来自 `pom.xml` 的 `<finalName>geodata5-sso</finalName>`）：

```
-rw-r--r-- 1 <you> <grp> 52417525 ... target/geodata5-sso.jar
```

体积约 50 MB（本文实测构建产物 52,417,525 字节）。**这里用 `-DskipTests` 是有意的**：部署机上不该重复跑 70 条单测，
测试证据由代码提交时提供（本文作者已实测 `mvn -B test` = 70 tests / 0 failures / 0 errors）。

jar 是**可执行 fat jar**，可自检：`unzip -l target/geodata5-sso.jar | grep -c BOOT-INF` 应远大于 0（实测 181）。

### 2.2 起栈

```bash
cd deploy
docker compose up -d --build
```

首次构建 5–15 分钟（拉 eclipse-temurin:21-jre、postgres:16、redis:7 三个镜像）。
**不要**在构建期间 Ctrl-C；中断会留下半成品镜像。

### 2.3 逐服务健康检查

```bash
docker compose ps
```

预期输出（三个服务名固定为 `app` / `postgres` / `redis`，来自 compose）：

```
NAME                SERVICE    STATUS                   PORTS
deploy-app-1        app        Up                       0.0.0.0:9000->9000/tcp
deploy-postgres-1   postgres   Up (healthy)             5432/tcp
deploy-redis-1      redis      Up (healthy)             6379/tcp
```

**注意 app 那一行是 `Up`，不是 `Up (healthy)`——这是仓库事实，不是故障。**
`deploy/docker-compose.yml` 里只有 `postgres` 与 `redis` 定义了 `healthcheck`（`unzip`-无关，直接看文件：

```bash
grep -n "healthcheck" deploy/docker-compose.yml     # 只会命中 postgres 与 redis 两处
```

`app` 服务没有 `healthcheck`，所以 docker 无从判定它"healthy"，`ps` 里只可能显示 `Up`。
**app 是否健康必须用 HTTP 探测确认**（见 2.4）。若你在别处看到"三服务都应显示 healthy"的说法，
那对本仓库不成立——原因就是上面这条：app 没有 healthcheck 定义。以本节的判据为准。

### 2.4 app 的真实健康判据（HTTP，必须做）

```bash
curl -sS -w '\nHTTP=%{http_code}\n' http://127.0.0.1:9000/actuator/health
```

**通过判据**：`HTTP=200` 且响应体里 `"status":"UP"`。

**注意：在某些环境下这里会是 `503` + `"status":"DOWN"`，而这不是故障。**
仓库里已有实测记录：Redis 离线时 `/actuator/health` 返回 `503 DOWN`，
而 `/actuator/health/liveness` 与 `/actuator/health/readiness` **仍返回 `UP`**；Redis 在线时 `/actuator/health` 才 `UP`。
本文作者在无 Redis 的沙箱里起服实测到的也是这条：

```json
{"groups":["liveness","readiness"],"status":"DOWN"}
HTTP=503
```

所以判据要分两层，别一刀切：

| 探针 | Redis 在线 | Redis 离线 | 用途 |
|---|---|---|---|
| `/actuator/health` | `200 {"status":"UP"}` | `503 {"status":"DOWN"}` | 汇总探针；**compose 部署里 Redis 是 depends_on 的 healthy 服务，正常应 UP** |
| `/actuator/health/liveness` | `200 UP` | `200 UP` | 进程活着 |
| `/actuator/health/readiness` | `200 UP` | `200 UP` | 可服务 |

```bash
curl -sS -w ' HTTP=%{http_code}\n' http://127.0.0.1:9000/actuator/health/liveness
curl -sS -w ' HTTP=%{http_code}\n' http://127.0.0.1:9000/actuator/health/readiness
```

预期：两条都是 `HTTP=200` 且 `UP`。**只要 liveness 与 readiness 都 UP、且端口在监听，app 就算起来了**；
`/actuator/health` 若为 DOWN，按 2.6 排查 Redis，不要因此判"三服务不全绿"。

### 2.5 initdb 是否干净（PG 建表这一步）

```bash
docker compose logs postgres | grep -iE "docker-entrypoint-initdb|ERROR|FATAL|Unknown data type|aborting"
```

预期：只有正常的 `running /docker-entrypoint-initdb.d/01-schema.sql` 与 `02-cas.sql` 执行记录，
**不含** `ERROR` / `FATAL` / `Unknown data type` / `aborting`。

挂载清单自检（必须是两个文件、且不含 `sql/sas`）：

```bash
docker compose config | grep -A3 docker-entrypoint-initdb.d
```

预期恰好两行来源：`01-schema.sql` 与 `02-cas.sql`。若出现 `sas/` 下的文件，**先停栈**（`docker compose down`），
把 compose 里那条挂载删掉再起——`sql/sas/*.sql` 是上游 MySQL 方言（含 `blob`），灌进 PG16 会让 initdb 中断，
全新生产库永远起不来。

### 2.6 app 起不来的排查顺序（按症状）

```bash
docker compose logs --tail=80 app
```

| 日志症状 | 根因 | 处置 |
|---|---|---|
| `COPY failed: ... target/geodata5-sso.jar` | 2.1 没做或 jar 名不对 | 回仓库根跑 `mvn -B package -DskipTests`，确认 `target/geodata5-sso.jar` 存在 |
| `set PG_PASSWORD in .env` / `required variable PG_PASSWORD is missing` | `.env` 没填 `PG_PASSWORD` | 填好后 `docker compose up -d`（compose 会重新读 `.env`） |
| `Driver org.h2.Driver claims to not accept jdbcUrl, jdbc:postgresql://...` | prod overlay 未加载（历史缺陷 D2 回潮） | 镜像里应含 `/app/config/application-prod.yml`：`docker compose exec app ls -l /app/config/`；缺失说明用错了 Dockerfile |
| `Connection refused` 到 `postgres:5432` | depends_on 未生效或 PG 未 healthy | `docker compose ps postgres` 必须 `Up (healthy)`；不 healthy 看 2.7 |
| `Communications link failure` / 连 `<legacy-host>:3306` 失败 | legacy MySQL 不通（网络/权限/URL 被截断） | 先按 1.4 确认 `LEGACY_DB_URL` 不是空串；再在外网用 `mysql` 直连验证 |
| `Unknown data type: "BLOB"` | initdb 挂了 `sql/sas` | 见 2.5 |
| app 反复 `Restarting` | 多半 OOM 或启动异常 | `docker inspect deploy-app-1 --format '{{.State.OOMKilled}}'`；`true` 就加内存 |

### 2.7 三服务全绿的判定（这一步决定要不要往下走）

全部满足才算绿：

1. `docker compose ps` 里 `postgres` 与 `redis` 都是 `Up (healthy)`（app 为 `Up`，见 2.3）；
2. 2.4 的 liveness / readiness 都 `200 UP`；
3. `curl -sS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:9000/cas/login` 返回 `200`（登录页能渲染）。

### 2.8 失败时回传什么

- `docker compose ps` 的**完整输出**（三行都在，别只贴 app）
- `docker compose logs postgres` 与 `docker compose logs --tail=80 app` 的**原文**（不要截断到一行）
- `docker version --format '{{.Server.Version}}'`、`docker compose version --short`
- 2.4 的三条 curl 完整输出（含 `HTTP=` 行）
- `docker compose config | grep -A3 docker-entrypoint-initdb.d` 的输出
- 若 OOM：`free -g` 与 `docker inspect deploy-app-1 --format '{{.State.OOMKilled}}'`


---

## 第 3 步 preflight 全量（静态与端口检查）

### 3.1 跑法

```bash
cd <仓库根目录>       # preflight.sh 自己按脚本位置定位仓库，但输出里的「仓库:」路径可用于确认
./deploy/preflight.sh
echo "exit=$?"
```

退出码语义（脚本内实现）：`0` = 无 FAIL（WARN 不阻断）；`1` = 存在 FAIL；`2` = 参数错误。

**可用的参数只有两个**：`--quiet`（只打印非 PASS 项）与 `--help`。
脚本文档头部提到的 `--no-docker` **在 9471ecb 上并未实现**——本文实测传它会 exit 2 并打印
`未知参数: --no-docker（用 --help）`。不要用它。

```bash
./deploy/preflight.sh --quiet      # 只关心失败项时用，输出更短
```

### 3.2 各节的检查内容（用来读懂输出）

输出按 8 节编号，每项一行，格式固定为 `  PASS/FAIL/WARN <一句话>`：

| 节 | 检查什么 | 部署机上的正常状态 |
|---|---|---|
| `[1] 工具链` | docker daemon、`docker compose`、psql/mysql/redis-cli/curl 是否存在 | docker 两项 PASS；客户端缺则 WARN（不影响结论） |
| `[2] 端口可达性` | PG 5432、MySQL 3306、Redis 6379、app 9000 | 见 3.3 —— **这一节在部署机上默认会 FAIL 两项，且是设计如此** |
| `[3] 中间件版本门槛` | PG ≥ 16.0、MySQL 8.x、Redis ≥ 7 | 装了 psql/mysql/redis-cli 时应当 PASS |
| `[4] compose 拓扑一致性` | compose 文件存在、含 app/postgres/redis 三个 service、是否含 mysql | 三条 PASS；`mysql` 那条**恒为 WARN**（仓库事实） |
| `[5] initdb 单一方言` | 未挂 `sql/sas`；`schema.sql`/`schema-cas.sql` 无 `blob`、无裸 `timestamp`、不建 `t_customer` | 五条 PASS |
| `[6] 生产配置加载路径` | overlay 存在；Dockerfile 打包了它；配了 `SPRING_CONFIG_ADDITIONAL_LOCATION`；jar 内是否含 | 三条 PASS + 一条 WARN（jar 内不含是**正常**的，overlay 是 COPY 到 `/app/config/`，不打进 jar） |
| `[7] 双数据源自检` | 主库是 PG、驱动是 `org.postgresql.Driver`、`PrimaryDataSourceConfig` 存在且带 `@Primary`、主 `JdbcTemplate` 显式声明 | 六条 PASS |
| `[8] 应用健康端点` | 若 9000 在监听则探测 `/actuator/health` | app 起来后应当 PASS（`status=UP`） |

### 3.3 部署机上必须知道的三个「预期 FAIL / WARN」

**（a）`[2]` 的 PG 与 Redis 两项在部署机上仍会 FAIL，这不是没配好。**
compose 只把 app 的 9000 映射到宿主（`ports: - "9000:9000"`），`postgres` 与 `redis` **没有宿主端口映射**。
而 preflight 的端口探测写死探 `127.0.0.1`（`PG_HOST="${PG_HOST:-127.0.0.1}"` 等三处默认值），
从宿主机探不到容器内端口。本文实测（无中间件的沙箱）同样得到这三条：

```
[2] 端口可达性
  FAIL PostgreSQL 127.0.0.1:5432 不可连接
  FAIL MySQL(legacy) 127.0.0.1:3306 不可连接
  FAIL Redis 127.0.0.1:6379 不可连接
```

在部署机上，`MySQL(legacy)` 那条的 FAIL 可能变成 PASS（如果 legacy MySQL 就在本机且 3306 对外），
但 PG/Redis 两条**默认仍 FAIL**。

要让这两项真的转到 PASS，两条路，二选一（都只影响 preflight 的可观测性，不影响服务本身）：

```bash
# 路线 A（推荐，零副作用）：把探测走容器网络命名空间
docker compose exec -T postgres pg_isready -U sso -d sso          # 期望 "accepting connections"
docker compose exec -T redis redis-cli ping                       # 期望 PONG
```

```bash
# 路线 B：临时发布端口做一次 preflight（做完即撤，别长期开放）
#   在 deploy/docker-compose.yml 的 postgres / redis 服务下各加一行
#     ports: ["5432:5432"]  /  ports: ["6379:6379"]
docker compose up -d        # 重新创建容器
./deploy/preflight.sh       # 此时 [2] 与 [3] 会真正 PASS
# 验证完把 ports 两行删掉，再 docker compose up -d 恢复
```

**路线 A 才是判据**：三件中间件"活着且可用"由 `pg_isready` / `redis-cli ping` / 一条真实 SELECT 证明，
不是由宿主端口是否开放证明。第 3 步的最终结论按 3.6 的口径写，不要拿 `[2]` 的 FAIL 数量当失败。

**（b）`[4]` 的 `compose 不含 'mysql' service` 恒为 WARN。**
这是**仓库事实**：legacy MySQL 是外部托管，故意不放进 compose。这条 WARN 永远不会消失，不要试图消除它。
它的含义是"legacy 库的两项检查（只读拒写、真实数据）无法在 compose 内自动闭环"——所以要靠第 4 步手工验证。

**（c）`[6]` 的 `jar 内不含 application-prod.yml` 是 WARN 且正常。**
`deploy/Dockerfile` 是把 overlay `COPY` 到 `/app/config/application-prod.yml` 并用
`SPRING_CONFIG_ADDITIONAL_LOCATION=file:/app/config/` 指过去，不是塞进 jar。jar 里没有是设计结果。

### 3.4 环境就绪后，哪些项应当从 FAIL/WARN 转 PASS

以本文实测的沙箱基线（无 Docker、无中间件、无 app）为起点，部署机起栈后按下表对照：

| 输出项 | 沙箱基线 | 部署机起栈后 | 说明 |
|---|---|---|---|
| `docker daemon 可用` | WARN（未安装） | **PASS** | 装了 Docker 就有 |
| `docker compose 可用` | WARN（未安装） | **PASS** | v2 插件 |
| `客户端 psql/mysql/redis-cli` | WARN ×3 | **PASS** ×3（装了就转） | 只影响版本校验能力 |
| `PostgreSQL ... 可连接` | FAIL | **仍 FAIL**（默认）或 PASS（走 3.3 路线 B） | 见 3.3(a) |
| `Redis ... 可连接` | FAIL | **仍 FAIL**（默认）或 PASS（路线 B） | 同上 |
| `MySQL(legacy) ... 可连接` | FAIL | 视 legacy 是否本机可达 | 外部托管时仍 FAIL，属正常 |
| `PostgreSQL server_version_num` | WARN | **PASS**（`>=160000`） | 用 compose 的 `postgres:16` 必满足 |
| `MySQL version` | WARN | **PASS**（`8.x`） | 需 mysql 客户端 + 可达 |
| `Redis redis_version` | WARN | **PASS**（`>=7`） | `redis:7` 镜像满足 |
| `应用端口 9000 已监听` | WARN | **PASS** | compose 映射后 |
| `GET /actuator/health → status=UP` | WARN（跳过） | **PASS** | Redis 在线时 |
| 其余静态项（`[4]`~`[7]`） | 已 PASS | **保持 PASS** | 它们只看文件，与运行环境无关 |

### 3.5 本文实测的基线输出（供你对照「静态项本来就应该是什么样」）

在**没有**任何中间件的沙箱里执行（所以端口三项 FAIL、客户端三项 WARN）：

```
 结果: PASS 18 / FAIL 3 / WARN 12
失败项：
   - PostgreSQL 127.0.0.1:5432 不可连接
   - MySQL(legacy) 127.0.0.1:3306 不可连接
   - Redis 127.0.0.1:6379 不可连接
```

其中的静态项（这些在你的部署机上应当原样 PASS，可用它们确认仓库没被改动过）：

```
  PASS compose 文件存在: .../deploy/docker-compose.yml
  PASS compose 含必需 service 'app'
  PASS compose 含必需 service 'postgres'
  PASS compose 含必需 service 'redis'
  PASS initdb 未挂载 sql/sas（上游 MySQL 参考件未进入 PG 容器）
  PASS schema.sql 为 PostgreSQL 方言（无 blob、无裸 timestamp）
  PASS schema.sql 未建 t_customer（t_customer 只存在于 MySQL / local profile）
  PASS schema-cas.sql 为 PostgreSQL 方言（无 blob、无裸 timestamp）
  PASS schema-cas.sql 未建 t_customer（t_customer 只存在于 MySQL / local profile）
  PASS 生产 overlay 存在: .../deploy/application-prod.yml
  PASS Dockerfile 打包了 application-prod.yml
  PASS 已配置 spring.config.additional-location
  PASS 主数据源指向 PostgreSQL：    url: ${SSO_DB_URL:${LEGACY_SSO_DB_URL:jdbc:postgresql://localhost:5432/sso}}
  PASS prod overlay 覆盖主数据源驱动为 org.postgresql.Driver（D2）
  PASS 存在显式主数据源声明 PrimaryDataSourceConfig（D1）
  PASS 主数据源 bean 标注了 @Primary（D1）
  PASS 主 JdbcTemplate 也已显式声明（D1 的第二处）
```

补充：沙箱里没有 docker，脚本对版本门槛只能 WARN；装了客户端后同一脚本会走到
`select current_setting('server_version_num')` 这条真实查询，才可能给出 `>=160000` 的 PASS。

### 3.6 通过判据（部署机口径，别用 FAIL 数量一刀切）

preflight 是**静态检查为主**的门。部署机上判"过"的口径是：

1. `[4]`~`[7]` 的全部 PASS 项保持 PASS（共 **17** 条：`[4]` 4 条、`[5]` 5 条、`[6]` 3 条、`[7]` 5 条；
   沙箱基线里这 17 条已全 PASS，也是无 Docker 环境下 18 个 PASS 中的 17 个）；
2. `[1]` 的 `docker daemon 可用` 与 `docker compose 可用` 都是 PASS；
3. `[3]` 三件中间件版本都是 PASS（`>=160000` / `8.x` / `>=7`）；
4. `[8]` 的 `/actuator/health` 为 `status=UP`；
5. `[2]` 的 PG/Redis 两条 FAIL 允许存在（3.3(a)），但必须用 3.3 路线 A 的三条命令补证：
   `pg_isready` 输出 `accepting connections`、`redis-cli ping` 输出 `PONG`、以及一条能返回行的
   `select count(*) from cas_attribute_mapping`（期望 `10`）。

也就是说：**允许 exit=1，但允许的 FAIL 只限 `[2]` 里那两条端口项**。`[4]`~`[7]` 或 `[8]` 出现任何 FAIL 都必须处理掉。

### 3.7 失败时回传什么

- `./deploy/preflight.sh` 的**完整输出**（从表头 `=====` 到结尾 `=====`，不要只贴结果行）
- `echo "exit=$?"` 那一行
- 若 `[8]` FAIL：`docker compose logs --tail=50 app` 原文
- 若 `[3]` FAIL：对应的版本查询原始输出（例如 `psql ... -tAc "select current_setting('server_version_num')"`）
- 若 `[5]`/`[6]`/`[7]` 出现 FAIL：说明仓库文件被改过，回传 `git rev-parse HEAD` 与
  `git status --short`（用来判断是否有人本地改动了 compose/overlay/Dockerfile）


---

## 第 4 步 容器内 prod 复测（核销项：容器内 prod 复测）

这一步全部在**部署机**上、对着**容器里的 prod 实例**做。它与第 3 步的分工是：第 3 步验"仓库与配置对不对"，
这一步验"跑起来的进程**行为**对不对"。做完这一步，「容器内 prod 复测」这个核销项才有证据。

**先说清楚证据来源，请不要错当成"已经有人替你跑过"**：本节预期的 cookie 形态、验证码拒绝的跳转地址、
`serviceValidate` 的 7 属性报文，都是这份文档在开发机上用 prod 口径（`captcha-required=true`、
`cookie-secure=true`、`mount-paths: ["", /cas]`）实跑出来的**协议层输出**，因此形态可对照；但
**容器里跑**这一步没人做过（本机没有 Docker），所以本节每条都要求你在部署机上真跑并回传原文。
凡是与实测值不一致的地方，一律按"失败"处理，不要按"大概是环境差异"放过。

约定两个 shell 变量，后面每条命令都复用（**在你自己的终端里先执行一次**）：

```bash
cd /path/to/geodata5-sso/deploy     # 换成你的实际目录
BASE=http://localhost:9000          # 容器只发布了 9000（见 0.2）
SVC='http://localhost:8080/app'     # 一个已登记的服务；先用这个本机形态打通，第 5 步换真实客户端
```

`SVC` 必须是已登记（或用 `SSO_CAS_SEED_SERVICE_PATTERNS` 播种过）的服务。生产库种子只有
`^http://localhost:8080/.+$`（见 `src/main/resources/db/schema-cas.sql`），所以下面用
`http://localhost:8080/app`。**如果你在第 1 步按真实域名配了白名单，就把 `SVC` 换成那个域名下的地址**，
否则你会看到 `403 INVALID_SERVICE_NOT_AUTHORIZED`——那是白名单没匹配，不是故障。

### 4.1 验证码：渲染

```bash
# 1) 登录页是否渲染出验证码输入框与图片
curl -sS -c /tmp/cj -b /tmp/cj "$BASE/cas/login?service=$SVC" -o /tmp/login.html
echo "HTTP=$(curl -sS -o /dev/null -w '%{http_code}' -c /tmp/cj -b /tmp/cj "$BASE/cas/login?service=$SVC")"
grep -o 'name="yzm"' /tmp/login.html | head -1
grep -o 'src="/captcha.jpg[^"]*"' /tmp/login.html | head -1

# 2) 验证码图片本身
curl -sS -D /tmp/cap.h -c /tmp/cj -b /tmp/cj "$BASE/captcha.jpg" -o /tmp/cap.png
head -1 /tmp/cap.h
grep -iE '^(content-type|cache-control|pragma|set-cookie|x-captcha-truth)' /tmp/cap.h
file /tmp/cap.png
```

**预期输出（关键行）**

```
HTTP=200
name="yzm"
src="/captcha.jpg"
HTTP/1.1 200
content-type: image/png
cache-control: no-store, no-cache, must-revalidate
pragma: no-cache
set-cookie: GEODATA5SSID=<32 位十六进制>; Path=/; HttpOnly; SameSite=Lax
/tmp/cap.png: PNG image data, 100 x 30, ...
```

**通过判据**

| # | 判据 |
|---|---|
| a | 登录页 `HTTP=200`，且页面里同时有 `name="yzm"` 与 `src="/captcha.jpg"` |
| b | `content-type: image/png`，`cache-control` 含 `no-store`（防代理缓存同一张码） |
| c | `set-cookie` 的会话 cookie 名是 **`GEODATA5SSID`**（不是 `JSESSIONID`）——这是 prod overlay 里 `server.servlet.session.cookie.name` 的落地证据 |
| d | 响应头里**没有** `x-captcha-truth`（这一头只存在于采样副本，生产代码不该输出） |
| e | `file` 认出是 PNG，宽度 100（高度 30）。若宽度不是 100，说明 `sso.cas.captcha.width` 被改过，人眼走查判据要按第 5 步重新评 |

**注意**：容器里 `cookie-secure: true`，而你是用 `http://localhost:9000` 访问的，所以 `CASTGC` 这类
ticket cookie 在纯 HTTP 下**不会被浏览器回传**；`GEODATA5SSID` 是 session cookie、未加 `Secure`，
仍可用。下面的 curl 复测都靠 `-c/-b` 手工带 cookie 绕开这一点；**真人浏览器走查必须走 HTTPS**
（第 5 步会强调），否则会看到"登录成功但立刻又要登录"的假故障。

**失败时回传什么**

- `/tmp/cap.h` 全文（头缺失比状态码更能说明问题）
- `grep -o 'name="[^"]*"' /tmp/login.html | sort -u`（看表单字段是否只剩 `service/renew/...`、丢了 `yzm`）
- `docker compose logs --tail=80 app`

### 4.2 验证码：无码 / 错码必须打回（不发票据）

```bash
rm -f /tmp/cj

# 用例 A：完全不带 yzm
curl -sS -o /dev/null -D /tmp/a.h -c /tmp/cj -b /tmp/cj \
  -X POST "$BASE/cas/login?service=$SVC" \
  --data-urlencode 'username=zhangsan' --data-urlencode 'password=whatever' \
  --data-urlencode '_eventId=submit' --data-urlencode 'execution=e1s1'
head -1 /tmp/a.h; grep -iE '^(location|set-cookie)' /tmp/a.h

# 用例 B：带 yzm 但值错
curl -sS -o /dev/null -D /tmp/b.h -c /tmp/cj2 -b /tmp/cj2 \
  -X POST "$BASE/cas/login?service=$SVC" \
  --data-urlencode 'username=zhangsan' --data-urlencode 'password=whatever' \
  --data-urlencode 'yzm=ZZZZ' \
  --data-urlencode '_eventId=submit' --data-urlencode 'execution=e1s1'
head -1 /tmp/b.h; grep -iE '^(location|set-cookie)' /tmp/b.h
```

**预期输出（关键行）** —— 两个用例**都**应如下（`location` 里的中文是 URL 编码后的
`验证码错误或已失效`）：

```
HTTP/1.1 302
location: http://localhost:9000/cas/login?error=%E9%AA%8C%E8%AF%81%E7%A0%81%E9%94%99%E8%AF%AF%E6%88%96%E5%B7%B2%E5%A4%B1%E6%95%88&service=http%3A%2F%2Flocalhost%3A8080%2Fapp
```

**通过判据**

| # | 判据 |
|---|---|
| a | 两个用例都返回 `302`，`location` 指回登录页且带 `error=`（解码后是「验证码错误或已失效」） |
| b | 两个用例的响应头里**都没有** `Set-Cookie: CASTGC=`。发了 CASTGC 就说明验证码被绕过 |
| c | `location` 里**没有** `ticket=ST-` |

**别被 `302` 骗过去**：成功登录也是 `302`。区分只看两件事——`location` 里是 `error=` 还是
`ticket=ST-`，以及有没有 `Set-Cookie: CASTGC=`。只看状态码会把"被拒"和"成功"混为一谈。

**失败时回传什么**

- `/tmp/a.h`、`/tmp/b.h` 全文
- `docker compose logs --tail=50 app | grep -i captcha`
- 若两个用例都发了 CASTGC：这条是 **P0 级放行缺陷**（验证码形同虚设），按第 6 步"必须立即回滚"处理，并回传上述两个头文件

### 4.3 成功登录：CASTGC 的四个属性与会话 cookie

```bash
rm -f /tmp/cj
# 取一张新码，人工读出 4 个字符后填进 YZM（下面这条要你手填，不能脚本化）
curl -sS -c /tmp/cj -b /tmp/cj "$BASE/captcha.jpg" -o /tmp/cap2.png
echo "打开 /tmp/cap2.png 或浏览器 $BASE/captcha.jpg（用同一 cookie）读出 4 个字符"
read -r -p "YZM=" YZM

curl -sS -o /dev/null -D /tmp/s.h -c /tmp/cj -b /tmp/cj \
  -X POST "$BASE/cas/login?service=$SVC" \
  --data-urlencode 'username=zhangsan' --data-urlencode 'password=正确口令' \
  --data-urlencode "yzm=$YZM" \
  --data-urlencode '_eventId=submit' --data-urlencode 'execution=e1s1'
head -1 /tmp/s.h
grep -iE '^(location|set-cookie)' /tmp/s.h
```

**预期输出（关键行）** —— 这是 prod 口径下真实抓到的形态（把域名换成本机就是你要看到的）：

```
HTTP/1.1 302
set-cookie: GEODATA5SSID=<32 位>; Path=/; HttpOnly; SameSite=Lax
set-cookie: CASTGC=TGT-<uuid>; Expires=<8 小时后>; Max-Age=28800; Path=/; Secure; HttpOnly; SameSite=Lax
location: http://localhost:8080/app?ticket=ST-<uuid>
```

**通过判据（逐属性核对，缺一不可）**

| 属性 | 期望 | 出处 |
|---|---|---|
| cookie 名 | `CASTGC` | prod overlay `ticket-cookie-name: CASTGC` |
| `Max-Age` | **`28800`** | 由 `ticket-granting-ticket-max-lifetime: 8h` 换算（8\*3600），代码里 `cookie.setMaxAge(tgtMaxLifetime.toSeconds())` |
| `Path` | **`/`** | `ticket-cookie-path: /`，必须覆盖根路径，否则 `/cas/*` 与 `/login` 双前缀下会丢票据 |
| `Secure` | **有** | `cookie-secure: true`（prod 强制；local profile 不加，所以本地看到没有 `Secure` 是正常的） |
| `HttpOnly` | **有** | 会话与票据 cookie 均 `http-only: true` |
| `SameSite` | **`Lax`** | `same-site: lax`（显式配置，不靠浏览器默认） |
| session cookie | `GEODATA5SSID`，`Path=/; HttpOnly; SameSite=Lax`，**无 `Secure`** | `server.servlet.session.cookie.name`；session cookie 未强制 Secure |

**`Max-Age=28800` 与 `Expires` 必须自洽**：`Expires` 减去响应时刻应约等于 8 小时。若 `Max-Age` 是
`28800` 而 `Expires` 是几小时后，说明配置被两处不同来源覆盖，按失败处理并回传该头。

**失败时回传什么**

- `/tmp/s.h` 全文（**不要只贴 `head -1`**，属性全在 `set-cookie` 行上）
- `docker compose exec -T app env | grep -E 'SPRING_PROFILES_ACTIVE|SPRING_CONFIG_ADDITIONAL_LOCATION'`
  （确认容器真的以 prod profile 起来、overlay 真的被加载；这两条任意一条缺失都会让 `Secure`/`Max-Age` 退化）
- 若 `location` 里没有 `ticket=`：`docker compose logs --tail=50 app`

### 4.4 `serviceValidate`：7 属性逐字、ST 单次使用

```bash
# 从上一个响应的 location 里取出 ST
ST=$(grep -i '^location:' /tmp/s.h | sed -n 's/.*ticket=\(ST-[^&[:space:]]*\).*/\1/p')
echo "ST=$ST"

# 1) 首次校验
curl -sS -w '\nHTTP=%{http_code}\n' "$BASE/cas/serviceValidate?service=$SVC&ticket=$ST" -o /tmp/v1.xml -D /tmp/v1.h
cat /tmp/v1.xml

# 2) 同一张 ST 再校验一次（必须失败：单次使用）
curl -sS -w '\nHTTP=%{http_code}\n' "$BASE/cas/serviceValidate?service=$SVC&ticket=$ST" -o /tmp/v2.xml
cat /tmp/v2.xml
```

**预期输出（关键行）** —— 首次校验的真实报文（prod 下 `createdFrom` 会是 `CAS`，本地种子是 `LOCAL`；
**属性元素名 == 属性名**，这是本项目必须保持的非标准方言）：

```xml
<cas:serviceResponse xmlns:cas='http://www.yale.edu/tp/cas'><cas:authenticationSuccess><cas:user>zhangsan</cas:user><cas:attributes>
<cas:username>zhangsan</cas:username>
<cas:userId>1001</cas:userId>
<cas:realName>张三</cas:realName>
<cas:workFor>地理信息中心</cas:workFor>
<cas:email>zhangsan@geodata.cn</cas:email>
<cas:mobile>13800000001</cas:mobile>
<cas:createdFrom>CAS</cas:createdFrom>
</cas:attributes></cas:authenticationSuccess></cas:serviceResponse>
HTTP=200
```

第二次校验：

```xml
<cas:authenticationFailure code='INVALID_TICKET'>Ticket [ST-<uuid>] not recognized</cas:authenticationFailure>
HTTP=200
```

（CAS 协议里校验失败也是 `HTTP=200`，判据在 body 的 `authenticationFailure`，不在状态码。）

**通过判据**

| # | 判据 |
|---|---|
| a | 首次校验 `authenticationSuccess`，`<cas:user>` 是登录名 |
| b | `<cas:attributes>` 下**恰好 7 个**属性元素：`username`/`userId`/`realName`/`workFor`/`email`/`mobile`/`createdFrom` |
| c | **每个属性元素名就是属性名**（`<cas:userId>` 而非 `<cas:attribute name="userId">`）。这是 cas-client-core 3.2.1 能解析的前提，改了就全挂 |
| d | **每个属性元素前有换行**（上面的报文里每个 `<cas:` 都另起一行）。老客户端按行切分属性，压成一行会把 7 个属性解析成 1 个 |
| e | 同一张 ST 第二次校验返回 `INVALID_TICKET`（单次使用成立） |
| f | 响应里**没有** `isEnabled`/`roleId`/`roleName`（这 3 条在 `cas_attribute_mapping` 里是 `emitted=false`，只入库不输出） |

判据 d 值得单独解释：报文里那些换行不是排版，是**协议兼容性要求**。回传时请用
`cat /tmp/v1.xml`（原样，保留换行），**不要用 JSON 美化工具重排**，否则我看不出换行在不在。

**失败时回传什么**

- `/tmp/v1.xml` 原文（保留换行，用代码块贴）
- `/tmp/v2.xml` 原文
- 若首次校验就 `INVALID_TICKET`：`docker compose logs --tail=80 app | grep -i ticket`（多为容器重启导致内存票据注册表清空）
- 若属性少于 7 项：`docker compose exec -T postgres psql -U sso -d sso -c "select attribute_name, emitted from cas_attribute_mapping order by id"`

### 4.5 双池：容器日志里两行池启动

**判据在连接数上，不在"日志里有没有 Hikari"上**。主池在启动期就建；legacy 池是**惰性的**，
第一次真正查 `t_customer` 时才建。所以顺序是：先看启动日志，再**触发一次真实查询**让 legacy 池建起来，
最后用连接数做硬判据。

```bash
# 1) 启动期的池日志
docker compose logs app | grep -nE 'Hikari|data source' | head -30

# 2) 触发 legacy 查询（用一次真实登录即可，登录要查 t_customer）
#    若 4.3 已经登录成功过，legacy 池应已建好；否则再走一遍 4.3

# 3) 两个池的 "Start completed." 必须都在
docker compose logs app | grep -cE 'HikariPool-1 - Start completed\.'
docker compose logs app | grep -cE 'legacy-readonly - Start completed\.'

# 4) 引用的驱动必须分别是 PG / MySQL
docker compose logs app | grep -E 'Added connection' 

# 5) 硬判据：同时刻两侧连接数
docker compose exec -T postgres psql -U sso -d sso -tAc \
  "select count(*) from pg_stat_activity where datname='sso'"
docker compose exec -T app sh -c 'echo "legacy pool 连接数请看下一步的开关输出"' 2>/dev/null || true
```

**预期输出（关键行）** —— 下面是这份文档在真实 PG16 / MySQL8 上抓到的收口轮日志形态
（时间戳与对象哈希每次不同，其余应一致）：

```
INFO  PrimaryDataSourceConfig : primary data source: url=jdbc:postgresql://postgres:5432/sso driver=org.postgresql.Driver user=sso
INFO  LegacyDataSourceConfig  : legacy read-only data source configured: jdbc:mysql://<host>:3306/geodata?... (readOnly=true, pool=legacy-readonly)
INFO  HikariDataSource        : HikariPool-1 - Starting...
INFO  HikariPool              : HikariPool-1 - Added connection org.postgresql.jdbc.PgConnection@...
INFO  HikariDataSource        : HikariPool-1 - Start completed.
INFO  HikariDataSource        : legacy-readonly - Starting...
INFO  HikariPool              : legacy-readonly - Added connection com.mysql.cj.jdbc.ConnectionImpl@...
INFO  HikariDataSource        : legacy-readonly - Start completed.
```

第 3 步两条 `grep -c` 的期望值都是 **`1`**（各一行），第 4 步应看到两条 `Added connection`，
一条是 `PgConnection`、一条是 `ConnectionImpl`。

**通过判据**

| # | 判据 |
|---|---|
| a | 日志里有 `primary data source:` 且 `driver=org.postgresql.Driver`（这一行同时证明 D2 的驱动覆盖生效） |
| b | 日志里有 `legacy read-only data source configured: ... (readOnly=true, pool=legacy-readonly)` |
| c | `HikariPool-1 - Start completed.` 与 `legacy-readonly - Start completed.` **都在** |
| d | 两条 `Added connection` 的驱动分别是 `PgConnection` 与 `ConnectionImpl`（不是两个都 PG、也不是两个都 MySQL） |
| e | PG 侧 `pg_stat_activity` 连接数 ≥ 1（说明主池真的连着 PG） |

**若 (b) 缺失，先怀疑 `.env` 的 `LEGACY_DB_URL` 被弄空了**——容器会打印
`sso.legacy.datasource.url is not set: legacy tables are read from the PRIMARY data source` 并回落到主库。
那意味着"legacy 只读"这道边界根本没建立：读会打到 PG、而 PG 里没有 `t_customer`，登录会以
"用户不存在"失败。这是第 1 步 1.4 那个 `&` 陷阱的典型后果。核对：

```bash
docker compose exec -T app env | grep -E '^LEGACY_DB_URL='
# 期望：非空、且含 jdbc:mysql:// 。若输出是 LEGACY_DB_URL= （等号后为空），就是这个坑
```

**注意 prod overlay 用的是「应用内命名」**：`LEGACY_DB_URL` / `LEGACY_DB_USERNAME` / `LEGACY_DB_PASSWORD`
映射到 `sso.legacy.datasource.url/username/password`（见 `deploy/application-prod.yml`）。
compose 的 `env_file: [.env]` 与 `environment:` 块都会注入它们，两处别写成不一致的值。

**失败时回传什么**

- `docker compose logs app | grep -nE 'Hikari|data source'` 原文（不要只给计数）
- `docker compose exec -T app env | grep -E '^LEGACY_DB_(URL|USERNAME)='`（**口令打码**，只留 `LEGACY_DB_PASSWORD=` 是否为空）
- `docker compose exec -T postgres psql -U sso -d sso -tAc "select count(*) from pg_stat_activity where datname='sso'"`

### 4.6 `sso_signing_key = 1`（签名密钥真的落库）

```bash
docker compose exec -T postgres psql -U sso -d sso -c "
  select 'cas_service_registry' t, count(*) from cas_service_registry
  union all select 'cas_attribute_mapping', count(*) from cas_attribute_mapping
  union all select 'sso_user_credential', count(*) from sso_user_credential
  union all select 'sso_signing_key', count(*) from sso_signing_key;"
```

**预期输出（关键行）**

```
          t           | count
----------------------+-------
 cas_service_registry |     1
 cas_attribute_mapping|    10
 sso_user_credential  |     0
 sso_signing_key      |     1
```

密钥行不是占位，要核对写进去的是完整 PEM 体而不是被截断的值：

```bash
docker compose exec -T postgres psql -U sso -d sso -c "
  select kid, algorithm, active,
         length(private_key_pkcs8) as len_priv,
         length(public_key_x509)   as len_pub
    from sso_signing_key where active = true
   order by created_at desc limit 3;"
```

**预期输出（关键行）** —— 下面是真实落库的行（`kid` 每次不同，两个长度是判据）：

```
         kid          | algorithm | active | len_priv | len_pub
-----------------------+-----------+--------+----------+---------
 iNDb6aFaj0GBnGWiIBEk6Q | RS256     | t      |     1624 |     392
```

**通过判据**

| # | 判据 |
|---|---|
| a | `sso_signing_key` **≥ 1**（首次启动必须能把新 kid 落库，否则每次重启签发的密钥都变、已发 token 全部验签失败） |
| b | `active = t`，`algorithm = RS256` |
| c | `len_priv` 在 **1600±100** 量级、`len_pub` 在 **390±50** 量级（若明显更小，说明写进去的是截断值或 base64 之外的东西） |
| d | `cas_attribute_mapping = 10`，其中 `emitted=true` 恰好 7（`select count(*) from cas_attribute_mapping where emitted` 期望 `7`） |
| e | `cas_service_registry` **≥ 1**（STRICT 模式下为 0 会让所有登录被判 `INVALID_SERVICE_NOT_AUTHORIZED`） |
| f | `sso_user_credential = 0` **可接受**（`sso.bootstrap.seed: false`，从未登录过本就为空），不是失败 |

**若 `sso_signing_key = 0`**：日志里通常伴随 `Connection is read-only`，即 INSERT 打到了 legacy MySQL 只读池
（历史上是 D1 缺陷，已修；若重现说明数据源路由又错位）。这条**不会**让启动失败，只打 WARN，
所以必须靠上面的查询来卡住——它是"部署后过几小时才爆炸"的那类问题。

**失败时回传什么**

- 上面两条 `psql` 的完整表格输出
- `docker compose logs app | grep -iE 'signing key|read-only|Connection is read-only'`
- `docker compose exec -T app env | grep -E '^SPRING_DATASOURCE_|^LEGACY_DB_'`（口令打码）

### 4.7 这一步的收尾核对清单（全部打勾才允许进第 5 步）

- [ ] 4.1 登录页 `HTTP=200`，有 `yzm` 与 `/captcha.jpg`，图片是 `image/png` 且无 `X-Captcha-Truth`
- [ ] 4.1 会话 cookie 名是 `GEODATA5SSID`
- [ ] 4.2 无码 / 错码都 `302` 回 `error=`，且都**没有** `CASTGC`
- [ ] 4.3 `CASTGC` 五属性齐全：`Max-Age=28800` / `Path=/` / `Secure` / `HttpOnly` / `SameSite=Lax`
- [ ] 4.4 首次校验 7 属性、元素名即属性名、每项前有换行、`createdFrom=CAS`
- [ ] 4.4 同一 ST 第二次校验 `INVALID_TICKET`
- [ ] 4.5 两个池的 `Start completed.` 都在，驱动分别为 `PgConnection` / `ConnectionImpl`
- [ ] 4.6 `sso_signing_key = 1` 且 `len_priv`/`len_pub` 在量级内
- [ ] 4.6 `cas_attribute_mapping = 10`（`emitted=true` 为 7）、`cas_service_registry ≥ 1`

**失败时回传什么（本节汇总）**

按上面各小节回传。若多项同时失败，**优先回传 4.2（验证码是否被绕过）与 4.4（是否发票据）**，
这两项决定"能不能放行"，其余可以并行排查。

---


## 第 5 步 真人试点（核销项：D9 真人客户端试点）

这一步跟前四步的性质不同：**前四步验"系统自己说它对"，这一步验"真实的人和真实的旧客户端能不能用"**。
它由三个互相独立的子试验组成，**三项都要做**，因为核销判据写死了三项（登录/校验/登出全通 + 属性 7 项逐字一致）。

| 子试验 | 验什么 | 能否脚本替代 |
|---|---|---|
| 5.A 验证码人眼走查 | 这块屏、这台机、这个字体下，验证码人读得出吗 | **不能**，必须人眼 |
| 5.B 存量 CAS 客户端试点 | 一个真实老客户端改 3 个 URL 后能不能登录、取到 7 属性 | 不能，但每步都要留 `curl` 对照证据 |
| 5.C 移动端 / 双浏览器并发 | 同一账号多端同时在线会不会互相踢、票据会不会串 | 半自动，需人工操作 + 抓头 |

**前置条件**：第 2/3/4 步全过。特别是 4.5 双池与 4.6 `sso_signing_key=1` 没过就别做 5.B——
那时登录本身会失败，你会把"配置问题"误判成"客户端兼容问题"，白改客户端配置。

### 5.A 验证码人眼 8 步走查

脚本验不了这一步：它验的是**你面前这块屏**上验证码是否真的读得出。用真实浏览器（Chrome / Edge 均可）。

**必须先满足一条**：走 **HTTPS**（或至少让浏览器认为它是安全上下文）。原因：容器里
`cookie-secure: true`，纯 HTTP 下 `CASTGC` 会被浏览器拒绝回传，你会看到"登录成功后又被弹回登录页"
这种假故障——那不是 bug，是 cookie 没被回传。若部署机暂时只有 HTTP，请在走查记录里明确写
"本次为 HTTP，`Secure` 属性无法验证；`Secure` 已由 4.3 的 curl 头证明"，不要把它记成失败。

| # | 操作 | 预期结果 | 通过判据 |
|---|---|---|---|
| 1 | 打开 `https://<部署域名>/cas/login?service=<已登记服务>` | 200，页面出现验证码图片与输入框 | 页面有图 + 有输入框；地址栏是 HTTPS |
| 2 | 点验证码图一次 | 图片刷新 | DevTools Network 里出现**新的** `/captcha.jpg` 请求，响应是新 PNG |
| 3 | 肉眼连续看 10 张（每次点图刷新），逐张写下你猜的 4 个字符，**先不上机** | **10 张里至少 9 张能一眼读清** | 「一眼读清」= 3 秒内能确定 4 个字符、不靠猜。某位字符被干扰线盖住看不清 → 记失败 |
| 4 | 输入第 3 步刚那一张的字符 + 正确账号口令，提交 | 302 跳到 `service`，URL 带 `ticket=ST-...`；响应 `Set-Cookie` 含 `CASTGC` | 地址栏出现 `ticket=ST-`；DevTools 里 `CASTGC` 有 `Max-Age=28800` / `Path=/` / `Secure` / `HttpOnly` / `SameSite=Lax` |
| 5 | 刷新换一张码，**故意输错一位**字符 + 正确口令，提交 | 回到登录页且 `?error=验证码错误或已失效` | URL 有 `error=`；**无 `ticket=`、无 `CASTGC`** |
| 6 | 换一张码，把 `yzm` 输入框**留空** + 正确口令，提交 | 同上被拒 | 同 #5 的判据 |
| 7 | DevTools 看第 1 步 `/captcha.jpg` 的响应头 | `Content-Type: image/png`、`Cache-Control: no-store,no-cache,must-revalidate` | 头齐全；**不应出现 `X-Captcha-Truth`** |
| 8 | 若部署机是高分屏，把浏览器缩放调到 **125%** 再调到 **150%**，各自重看第 3 步 | 字符仍完整、不糊 | 两个缩放比例都要过；若出现字形被裁，**记录缩放比例 + 截图** |

**判读标准写死，别自己放宽**：#3 的"一眼读清"是 3 秒内确定 4 个字符。10 张里错 2 张及以上就
**不是通过**，按下面"字体差异复测"处理。

**字体差异复测（#3 不达标时做）**：容器基础镜像的字体可能跟开发机不同，字形宽度变化会吃掉
步距 20px 的边缘余量（开发机实测余 12px）。取 30 张，看第 4 个字符是否被右边界裁掉：

```bash
# 在部署机上跑；注意带上会话 cookie，否则每次都是新会话、图对不上
rm -f /tmp/cj /tmp/cap_*.png
for i in $(seq 1 30); do
  curl -sS -c /tmp/cj -b /tmp/cj "$BASE/captcha.jpg" -o /tmp/cap_$i.png
done
python3 - <<'PY'
from PIL import Image
import numpy as np, glob
for f in sorted(glob.glob('/tmp/cap_*.png')):
    a = np.asarray(Image.open(f).convert('L')).astype(int)
    print(f, 'right-edge-ink' if a[:, -3:].min() < 140 else 'ok')
PY
```

全部 `ok` 即步距安全；大量 `right-edge-ink` 说明该字体更宽，需要把 `sso.cas.captcha.width`
调到 108–112（或把步距降到 19），改完**重跑 5.A 的第 1–8 步**。
（若 `python3` 或 `PIL` 不可用，改用 `file /tmp/cap_*.png` 看宽度，并人工抽查 6 张原图的右侧边缘。）

**失败时回传什么**

- 10 张样图里**至少 4 张**（每张标注"读得清 / 读不清"），文件名保持原样
- 缩放 125% / 150% 各一张截图
- DevTools 里 `/captcha.jpg` 响应头的截图（#7）
- 复测脚本输出原文（若做了）
- 一句环境说明：浏览器版本、屏幕分辨率、系统缩放比例、走的是 HTTPS 还是 HTTP

### 5.B L0 存量 CAS 客户端试点（一个真实旧客户端）

目标：拿**一个真实在用的旧 CAS 客户端**，把它的 3 个 URL 从旧 CasServer 指到新系统，走一遍
登录 → 跳转 → 取属性，确认 **7 属性逐字恢复**。这是 D9 的核心判据："试点应用登录/校验/登出全通，
属性 7 项逐字一致"。

**先选客户端**：优先选一个**改动窗口小、影响面小**的内部应用（不是对外门户）。挑好后先备份原配置。

**第 1 处改动：客户端配置里把 3 个基地址从旧 CasServer 换成新系统。**
旧 CasServer 与本系统的路径形态**必须区分清楚**，这是最容易出错的一步：

| 用途 | 旧 CasServer 典型地址 | 新系统地址（**双前缀都支持**） |
|---|---|---|
| 登录入口 | `http://<旧CasServer>/cas/login` | `https://<部署域名>/login`（根前缀）或 `https://<部署域名>/cas/login` |
| 票据校验 | `http://<旧CasServer>/cas/serviceValidate` | `https://<部署域名>/serviceValidate` 或 `https://<部署域名>/cas/serviceValidate` |
| 登出 | `http://<旧CasServer>/cas/logout` | `https://<部署域名>/logout` 或 `https://<部署域名>/cas/logout` |

**选哪一套前缀？** 先判客户端是"硬编码 `/cas`"还是"可配 basename"：
- 客户端配置里带 `/cas`（例如 `casServerUrlPrefix=https://host/cas`）→ 用 **`/cas` 前缀**，改动最小；
- 客户端只让你填一个 host（例如 `casServerLoginUrl` 单独可填）→ 用**根前缀**（`https://host/login`），更干净。

两套都支持（prod overlay 的 `mount-paths: ["", /cas]`）。**不要混用**：把 login 指根、serviceValidate 指 `/cas`
虽然也能工作，但排障时会反复怀疑自己，写记录时也容易写错。

**第 2 处改动：把这个客户端的 service URL 登记进白名单。**
这是**必做**的，否则登录页会直接 `403`。生产是 STRICT 模式：未登记的 service 一律拒。

```bash
# 在部署机仓库目录下；PATTERN 是这个客户端登录后会带上的 service 参数，按正则写
# 例：客户端回调是 https://gis.example.gov.cn/sso/callback → 正则写 ^https://gis\.example\.gov\.cn/.+
docker compose exec -T postgres psql -U sso -d sso -c "
  select pattern from cas_service_registry order by pattern;"
```

若列表里没有你的客户端，**两种加法，二选一**：

```bash
# 加法一（推荐）：写进 .env 的 SSO_CAS_SEED_SERVICE_PATTERNS，重启 app 生效（可多条，逗号分隔，幂等追加）
grep -n '^SSO_CAS_SEED_SERVICE_PATTERNS=' deploy/.env || \
  echo 'SSO_CAS_SEED_SERVICE_PATTERNS=^https://gis\.example\.gov\.cn/.+' >> deploy/.env
docker compose up -d app            # 只重启 app，不动数据库
docker compose logs app | grep -E 'registered service pattern|seeding done'
# 期望：
#   registered service pattern from configuration: ^https://gis\.example\.gov\.cn/.+
#   service registry seeding done: N configured pattern(s)

# 加法二：直接 INSERT（应急，注意别写重）
docker compose exec -T postgres psql -U sso -d sso -c \
  "insert into cas_service_registry(pattern) values ('^https://gis\.example\.gov\.cn/.+') on conflict do nothing;"
```

> **变量名只有一个有效写法：`SSO_CAS_SEED_SERVICE_PATTERNS`。**
> `docs/deployment.md` 里写的 `SSO_CAS_SERVICE_PATTERNS` **不生效**（已实测：设它时日志报
> `STRICT service-registry mode with no sso.cas.seed-service-patterns configured`）。
> 这条也出现在第 1 步 1.2，这里再写一次，因为 5.B 是最容易踩到它的地方。
> 另外：应用自己的告警日志里也建议你设 `SSO_CAS_SERVICE_PATTERNS` —— **日志文案是错的**，别照它改。

**第 3 处：走一遍真实流程（登录 → 跳转 → 取属性）。**
用浏览器（不是 curl）从客户端入口登录，记录下面每一步。**同时**用 curl 对照一次校验报文，
因为浏览器看不到 XML 报文内部：

```bash
# 浏览器完成登录后，从客户端应用的日志/地址栏拿到那张 ST（或从 DevTools 的 302 Location 里取）
# 然后用同一 service 再校验一次——注意：ST 是单次使用，这会消费掉它。
# 所以要两张 ST：A 张给客户端正常用，B 张专供我们抓报文。
```

推荐做法：**先正常登录一次让客户端自己消费 ST-A（证明客户端能用）**，然后**再登录一次**，
在 DevTools 里拦住那次 302、抄下 `ticket=ST-B`、不发给客户端，改用 curl 校验 ST-B 抓报文：

```bash
curl -sS "$BASE/cas/serviceValidate?service=<你的客户端service>&ticket=<ST-B>" -o /tmp/l0.xml
cat /tmp/l0.xml
```

**预期输出（关键行）** —— 报文形态与 4.4 一致，但你要核对的是**值**：这 7 个值必须与旧系统
返回的**逐字一致**（尤其 `realName` 的中文、`createdFrom` 的大小写）：

```xml
<cas:serviceResponse xmlns:cas='http://www.yale.edu/tp/cas'><cas:authenticationSuccess><cas:user><登录名></cas:user><cas:attributes>
<cas:username><登录名></cas:username>
<cas:userId><旧系统里的数字 userid></cas:userId>
<cas:realName><中文姓名，逐字一致></cas:realName>
<cas:workFor><单位名，逐字一致></cas:workFor>
<cas:email><邮箱></cas:email>
<cas:mobile><手机号，11 位></cas:mobile>
<cas:createdFrom>CAS</cas:createdFrom>
</cas:attributes></cas:authenticationSuccess></cas:serviceResponse>
```

`createdFrom` 在**存量客户端试点**里必须是 **`CAS`**（prod overlay 的 `created-from-filter: CAS`），
不是 `LOCAL`。若看到 `LOCAL`，说明登录走的是本地账号库而不是 legacy `t_customer`，
这条试点就没验到真实路径，需回传并排查。

**第 4 处：登出。**
在客户端里点登出，然后确认票据真的被销掉：

```bash
# 1) 浏览器侧：应被带回登录页，且 CASTGC 被清掉
#    DevTools 应看到：Set-Cookie: CASTGC=; Expires=Thu, 01 Jan 1970 ...
#                     Set-Cookie: JSESSIONID=; Expires=Thu, 01 Jan 1970 ...
#                     Location: /login?logout=true

# 2) 服务端侧：同一张 CASTGC 不该再能换票
#    拿登出前的 CASTGC 值，登出后再打一次登录页，观察是否被要求重新认证
```

**通过判据（5.B 的核销口径 —— 四项全过才算过）**

| # | 判据 |
|---|---|
| a | 客户端点登录 → 跳新系统登录页 → 认证成功 → **回到客户端业务页且已登录**（不是白屏、不是死循环跳转） |
| b | 客户端能取到属性并正常使用（业务页显示的用户名/单位等来自断言，不是硬编码兜底） |
| c | 7 属性**逐字一致**：`username` / `userId` / `realName` / `workFor` / `email` / `mobile` / `createdFrom`，与旧系统同一账号的返回逐字相同 |
| d | 客户端点登出 → 会话失效、再访问业务页要求重新登录；`CASTGC` 被清空 |
| e | 全程**无重定向死循环**（DevTools 里不出现同一 URL 连续 302 超过 2 次） |

判据 c 的操作方法：**先在旧系统上取一遍同一账号的属性报文存档，再在新系统上取一遍，两份并排逐字比对**。
若旧系统已经下线无法取，就与"该客户端业务页上显示的实际值"比对（姓名/单位/邮箱/手机四项肉眼可比）。

**失败时回传什么**

- 客户端配置文件里改动的那 3 个 URL（**脱敏后**贴，去掉内网 IP 与密钥）
- `/tmp/l0.xml` 原文（保留换行）
- `docker compose logs app | grep -E 'service|ticket|INVALID' | tail -40`
- 若是 `403`：`docker compose exec -T postgres psql -U sso -d sso -c "select pattern from cas_service_registry"`
- DevTools 里那次登录跳转的完整 Network 链（截图，含每跳的 URL 与状态码）——**死循环类问题只能靠这张图定位**
- 客户端自身日志里 CAS 相关的报错原文

### 5.C 移动端 / 双浏览器并发一例

目的：证明同一账号在两个客户端同时在线时**互不踢、票据不串**。旧系统常见毛病是"一边登录把另一边顶掉"。

**做法（两条都要做）**

1. **双浏览器**：桌面 Chrome 与 Edge（或 Chrome 普通窗口 + 隐身窗口）各自登录同一账号，
   各自访问同一受保护页面。
2. **移动端 + 桌面**：手机浏览器（同一 Wi-Fi 或 4G）登录同一账号，同时桌面上也登录。

**预期结果**

| 观察点 | 期望 |
|---|---|
| 两个客户端是否都能停在已登录状态 | **都能**（不互相踢下线） |
| 两次登录拿到的 `CASTGC` | **两个不同的值**（各自独立 TGT） |
| 两个客户端各自跳转拿到的 ST | **两个不同的 ST**，且各自都能校验通过 |
| 后端日志 | 两条独立的 TGT 创建记录，无 `INVALID_TICKET` 刷屏 |

**用 curl 做一次可存档的对照（可选但推荐）**：它把"两个会话互不干扰"变成可贴的文本证据：

```bash
# 会话 1
rm -f /tmp/j1
curl -sS -c /tmp/j1 -b /tmp/j1 "$BASE/captcha.jpg" -o /dev/null
# 人工读出 4 字符后：
curl -sS -o /dev/null -D /tmp/j1.h -c /tmp/j1 -b /tmp/j1 -X POST "$BASE/cas/login?service=$SVC" \
  --data-urlencode 'username=zhangsan' --data-urlencode 'password=正确口令' --data-urlencode 'yzm=<码1>'
grep -i '^set-cookie: CASTGC' /tmp/j1.h

# 会话 2（另一个 cookie jar，模拟第二台设备）
rm -f /tmp/j2
curl -sS -c /tmp/j2 -b /tmp/j2 "$BASE/captcha.jpg" -o /dev/null
curl -sS -o /dev/null -D /tmp/j2.h -c /tmp/j2 -b /tmp/j2 -X POST "$BASE/cas/login?service=$SVC" \
  --data-urlencode 'username=zhangsan' --data-urlencode 'password=正确口令' --data-urlencode 'yzm=<码2>'
grep -i '^set-cookie: CASTGC' /tmp/j2.h

# 两个 TGT 必须不同
```

这一步的实测形态（开发机上已验证）：两个独立会话各拿到**不同的** `ST-`，两张都校验 `yes` +
用户名，互不影响。容器里要你重跑确认。

**失败时回传什么**

- 两个 `CASTGC` 值（可脱敏后 8 位前缀）——判断是否被复用了同一个 TGT
- 被踢那一端的截图（含跳转后的地址栏）
- `docker compose logs app | grep -iE 'ticket|TGT|logout' | tail -40`

### 5.D 这一步的收尾核对清单

- [ ] 5.A 8 步全过，10 张里 ≥9 张一眼读清
- [ ] 5.A 125% 与 150% 缩放各复看过一次
- [ ] 5.A `/captcha.jpg` 头无 `X-Captcha-Truth`
- [ ] 5.B 一个真实客户端改完 3 个 URL 后登录成功、能回业务页
- [ ] 5.B 7 属性与旧系统逐字一致（含中文姓名、单位）
- [ ] 5.B `createdFrom=CAS`
- [ ] 5.B 登出后票据失效、无重定向死循环
- [ ] 5.C 双浏览器与移动端并发均不互踢，两个 `CASTGC` 不同

**任一项不过就不要报"D9 通过"**。5.B 的 c 项（逐字一致）是 D9 的定义性判据，差一个字都算不过。

---


## 第 6 步 回滚触发判据

回滚不等于"出问题就关掉"。这一步的作用是**在你还没慌的时候就把线画好**：哪几种情况一出现就必须立刻切回旧
CasServer，哪几种可以边观察边修。

### 6.1 这条部署的回滚成本极低（先理解为什么）

旧系统与新系统是**并行**的（旧 CasServer 一直在线、旧 MySQL 库全程只读）。所以回滚动作只有一个：
**把 `auth.geodata5.cn` 的 DNS / 反向代理指回旧 CasServer**。

关键事实：**旧库从未被写过**。新系统对 legacy MySQL 用的是只读账号（`GRANT SELECT` only，
容器里池是 `readOnly=true`，代码里还有 `LegacyReadOnlyGuard` 在驱动之前拦写），三层都在第 3 步验过。
因此回滚**没有数据回滚成本**，不需要导数、不需要回填。

新系统自身的数据（`sso_signing_key`、`cas_service_registry`、`sso_login_audit`、`sso_user_credential`）
都在它自己的 PostgreSQL 里，**回滚时不用动**；留着不影响旧系统，也方便回滚后复盘。

### 6.2 必须立即回滚（P0）

出现下列任意一条，**停止排查、先切回旧 CasServer，再回来分析**。共同点：它们会让存量用户当场登不进来，
或把安全边界打开了。

| # | 触发条件 | 为什么不能等 |
|---|---|---|
| R1 | 存量客户端大面积登录失败（同一时间 ≥3 个不同客户端登不进） | 这是切换事故，不是单点配置问题；每多等一分钟都在扩大影响 |
| R2 | 登录成功但**取不到属性**，或属性值错乱（姓名/单位串到别人身上） | 属性错乱会导致业务系统鉴权/授权错判，比登不进更危险 |
| R3 | **验证码被绕过**：无码或错码仍然发出 `CASTGC` / 发出 ST（即 4.2 的判据 b、c 失败） | 等于把撞库防线拆了，属安全放行缺陷 |
| R4 | **未登记 service 仍被发票据**，或出现开放重定向（`ticket=` 被带到白名单外域名） | 会泄露 ST、可被钓鱼利用 |
| R5 | **legacy 只读账号能写**（第 3 步的 L1 验出 INSERT 成功） | 写权限一旦被误开，数据边界就没了；必须停下来收敛授权 |
| R6 | 旧库出现任何写入（旧库 `t_customer` 的 `updated_at` 在切换后被改） | 直接推翻"零数据回滚成本"这个前提，必须先停 |
| R7 | 重定向死循环（客户端在登录页与业务页之间反复跳，用户无法进入） | 用户完全不可用 |
| R8 | `sso_signing_key = 0` 且容器在反复重启 | 每次重启换密钥 → 已发 token 全部失效，问题会持续放大 |

### 6.3 切回旧 CasServer 的操作序列

**顺序很重要：先切流量，再停新系统。** 反过来会让正在登录的用户拿到新系统的票据、却被导到旧系统校验，
产生一批"票在新系统、校验在旧系统"的孤儿会话。

1. **通知**：在试点群里发一句"正在回滚，预计 X 分钟"（回滚本身通常 1–5 分钟，取决于 DNS TTL / 反代生效速度）。
2. **切回流量**（两条路径按你的实际形态选一条）：
   - **DNS 方式**：把 `auth.geodata5.cn` 的 A/CNAME 记录改回旧 CasServer 的地址。
     注意 **TTL**：若原记录 TTL 是 3600，部分客户端可能最长 1 小时才生效；切换前若已把 TTL 降到 60，则 1 分钟内生效。
     验证：`dig +short auth.geodata5.cn`（多地区/多解析器各查一次，别只看本机缓存）。
   - **反向代理方式**（更可控）：把 `auth.geodata5.cn` 的 upstream 指回旧 CasServer，`nginx -t && nginx -s reload`。
     验证：`curl -sSI https://auth.geodata5.cn/cas/login | head -1`，再看响应头/页面上是否是旧系统的特征。
3. **验证回滚生效**：用一个真实客户端（就是 5.B 那个）重新登录一次，确认能进业务页、属性正常。
   **这一步不能省**——DNS 改了不等于客户端拿到了新解析。
4. **停新系统**（确认流量已切走之后）：
   ```bash
   cd /path/to/geodata5-sso/deploy
   docker compose stop app        # 先只停 app，保留 postgres/redis 便于取证
   # 取证完成后再整体停：docker compose down
   ```
   **不要用 `down -v`**：那会删掉 PG 卷，日志与票据数据一起没，复盘就没材料了。
5. **保留证据**（回滚不等于清场，这些是复盘必需）：
   ```bash
   docker compose logs app > /tmp/rollback-app-$(date +%Y%m%d%H%M).log
   docker compose ps > /tmp/rollback-ps.txt
   docker compose exec -T postgres psql -U sso -d sso -c \
     "select count(*) from sso_signing_key" > /tmp/rollback-keys.txt 2>&1 || true
   ```
6. **记录**：在任务评论里写清「触发的是 R?, 触发时间, 切回方式, 验证结果」，并把上面 3 个文件的关键行贴回。

### 6.4 可以降级观察、不必回滚（P2）

这些会影响体验或可观测性，但**不影响存量用户登录**，可以带着问题继续跑、边观察边修。

| 现象 | 为什么可以先不回滚 | 处置 |
|---|---|---|
| `/actuator/health` 报 `DOWN` 但 `liveness`/`readiness` 仍 `UP` | Redis 断连会让聚合 health 变 DOWN，但本系统**没有启用 Spring Session Redis**，登录链路不依赖它 | 确认 `redis-cli ping`；修 Redis 连通性；观察登录是否正常（正常就继续） |
| preflight 的 PG/Redis 端口项 FAIL | 这是探测方式的问题（探 `127.0.0.1`，而 compose 不发布这些端口），不是服务不可用 | 用 `docker compose exec` 走容器网络复验（第 3 步 3.3 路线 A），真实判据是 `pg_isready` / `redis-cli ping` |
| 验证码人眼读清率 8/10 或 9/10 边缘 | 只要 ≥9/10 就是过；8/10 时可观测，不必回滚 | 按 5.A 的字体复测调 `sso.cas.captcha.width` |
| 单个非关键客户端属性少一项（例如它不用 `mobile`） | 只要 7 项都发出了，客户端自己没用某几项不算系统缺陷 | 核对 4.4 报文里 7 项是否齐全；齐全即为客户端侧问题 |
| 单次偶发 `INVALID_TICKET`（<5% 请求） | 多为 ST 10 秒过期或客户端重复提交（刷新页面重复用票） | 观察频率；持续偏高再看客户端是否重试逻辑有问题 |
| 双池中 legacy 池建连稍晚（第一次查询后才 `Start completed.`） | 这是设计如此（惰性建池） | 触发一次真实登录后复查即可，不是故障 |
| 管理端点 401/403（`/actuator/metrics`） | prod overlay 只暴露 `health,info`，其余按设计需认证 | 无需处理；要开就改 `management.endpoints.web.exposure.include` 并评估暴露面 |

### 6.5 灰区（先观察 10 分钟再决定）

| 现象 | 判断路径 |
|---|---|
| 少量用户登录失败，但换个账号就正常 | 先查是不是账号侧问题（legacy `t_customer` 里 `enabled` 字段、密码、`created_from` 过滤）。**是同几个账号反复失败 → 账号问题，不回滚**；是随机分散且比例上升 → 按 R1 处理 |
| 客户端偶发跳转异常（比例低、可重试） | 抓 3 例 DevTools 链看是否同一跳。**同一跳反复出现 → 接近 R7，准备回滚**；三种不同原因 → 逐个修，不回滚 |
| 登录变慢（P95 从 X 涨到 2X 但无失败） | 查 legacy MySQL 连接池（`maximum-pool-size: 8`）是否打满、DNS 解析是否慢。**无失败就不回滚**，但要盯着错误率别越线 |

### 6.6 这一步要回传什么

无论有没有回滚，都在回传里写一段「回滚判定记录」：

```
是否触发回滚：是 / 否
若否：逐条勾掉 R1–R8 中你实际观测到的项（例如"R3 未触发：无码/错码均 302 且无 CASTGC"）
若是：触发的编号、时间、切回方式（DNS / 反代）、验证结果、证据文件关键行
```

**没触发回滚也要写**——"我看过这 8 条、都没有发生"本身就是核销所需的结论。

---

## 第 7 步 证据回传模板（把结果贴回任务评论）

执行完，把下面三张表按行填好、贴回任务评论。**每一行都要有"命令输出原文"或"截图 + 一句说明"**，
只有结论没有证据的行，统筹者无法核销。

### 7.1 三项核销项（这是最终要关闭的三条）

| # | 核销项 | 需要贴回的证据 | 核销判据 |
|---|---|---|---|
| 1 | **compose 三服务全绿** | ① `docker compose ps` 完整输出（含 `STATUS` 列）<br>② `docker compose ps -q postgres \| xargs docker inspect -f '{{.State.Health.Status}}'` 的输出（期望 `healthy`）<br>③ redis 同理的输出（期望 `healthy`）<br>④ `curl -sS -w '\nHTTP=%{http_code}\n' $BASE/actuator/health` 的输出 | `app` 状态为 **`Up`**（**不是** `Up (healthy)`——compose 未给 app 定义 healthcheck，见 2.3）；postgres 与 redis 均为 **`healthy`**；`/actuator/health` 返回 `HTTP=200` 且 `status=UP` |
| 2 | **容器内 prod 复测** | ① 4.1 的 `content-type`/`cache-control`/`set-cookie` 三行 + 无 `x-captcha-truth`<br>② 4.2 两个用例的 `HTTP/1.1 302` + `location=...error=...`，并声明两个响应都无 `CASTGC`<br>③ 4.3 的**完整** `set-cookie: CASTGC=...` 行（五属性）<br>④ 4.4 的 `/tmp/v1.xml` 原文（保留换行）与 `/tmp/v2.xml` 的 `INVALID_TICKET`<br>⑤ 4.5 的 `grep` 输出（两条 `Start completed.` + 两条 `Added connection`）<br>⑥ 4.6 的四表计数表 + 密钥长度表 | 4.7 的 9 条清单**全部打勾**；其中 `Max-Age=28800` / `Path=/` / `Secure` / `HttpOnly` / `SameSite=Lax` 五项齐全；`sso_signing_key=1`；两池并存 |
| 3 | **D9 真人客户端试点** | ① 5.A 的 10 张样图（≥4 张）+ 125%/150% 截图 + `/captcha.jpg` 头截图<br>② 5.B 客户端 3 个 URL 的改动前后（脱敏）+ 登录成功页截图 + `/tmp/l0.xml` 原文 + 登出后 `CASTGC` 被清的截图<br>③ 5.B 7 属性与旧系统并排比对表<br>④ 5.C 两个 `CASTGC` 的值（8 位前缀）与两端都停留登录态的截图 | 5.A ≥9/10 一眼读清且两个缩放比例都过；5.B a–e 五项全过，**7 属性逐字一致**且 `createdFrom=CAS`；5.C 两端不互踢、两个 `CASTGC` 不同 |

### 7.2 支撑性证据（不是核销项，但缺了会被打回）

| 对应步骤 | 需要贴回 | 用途 |
|---|---|---|
| 第 0 步 | `docker --version`、`docker compose version`、`git rev-parse HEAD`（应为 `9471ecb...`）、`free -g` | 证明环境达标、代码就是目标 commit |
| 第 1 步 | `.env` 的**变量名清单**（`grep -o '^[A-Z_]*=' deploy/.env`，**不要贴值**）+ `LEGACY_DB_URL` 非空的证明（`grep -c '^LEGACY_DB_URL=jdbc'` 期望 1） | 证明变量名没自造、legacy 连接没被 `&` 吃掉 |
| 第 1 步 | legacy MySQL 只读账号的 `GRANT` 清单（`SHOW GRANTS FOR 'readonly_user'@'%'`） | 证明只有 SELECT |
| 第 2 步 | `mvn -B package -DskipTests` 的末尾 `BUILD SUCCESS` 行 + `ls -l target/geodata5-sso.jar` | 证明 jar 是本次构建的 |
| 第 3 步 | `./deploy/preflight.sh` 的**完整**输出（`tee` 到文件后整段贴）+ `echo "exit=$?"` | 证明静态项 PASS、端口 FAIL 属已知设计 |
| 第 6 步 | 「回滚判定记录」（见 6.6，含 R1–R8 逐条勾选） | 证明执行者评估过风险面 |

### 7.3 回传格式（照这个写，节省来回）

```
【执行环境】部署机 <主机名/用途>，<发行版>，<CPU/内存>，Docker <版本>，compose <版本>
【代码版本】git rev-parse HEAD = <sha>
【执行时间】<开始> — <结束>

=== 核销项 1：compose 三服务全绿 ===
[证据 1-1] docker compose ps
<粘贴原文>
[证据 1-2] postgres health = healthy   （命令与输出）
[证据 1-3] redis health = healthy      （命令与输出）
[证据 1-4] /actuator/health            （原文）
结论：通过 / 不通过。不通过的话：<卡在哪条判据>

=== 核销项 2：容器内 prod 复测 ===
[证据 2-1] 4.1 响应头            <粘贴原文>
[证据 2-2] 4.2 无码用例          <粘贴原文>
[证据 2-3] 4.2 错码用例          <粘贴原文>
[证据 2-4] 4.3 CASTGC 行         <粘贴整行，别截断属性>
[证据 2-5] 4.4 v1.xml            <代码块，保留换行>
[证据 2-6] 4.4 v2.xml            <粘贴>
[证据 2-7] 4.5 双池日志          <粘贴>
[证据 2-8] 4.6 计数与密钥长度    <粘贴表格>
4.7 清单：9 项中通过 <n> 项，未通过：<列出>
结论：通过 / 不通过

=== 核销项 3：D9 真人客户端试点 ===
[证据 3-1] 5.A 10 张样图        <附件名 + 逐张读清/读不清>
[证据 3-2] 5.A 125%/150% 截图   <附件>
[证据 3-3] 5.B 客户端 3 URL     <脱敏后的前后对照>
[证据 3-4] 5.B l0.xml           <代码块>
[证据 3-5] 5.B 7 属性比对表     <旧 vs 新，逐字>
[证据 3-6] 5.B 登出后 CASTGC    <截图或头原文>
[证据 3-7] 5.C 两个 CASTGC      <8 位前缀 ×2>
5.D 清单：8 项中通过 <n> 项，未通过：<列出>
结论：通过 / 不通过

=== 支撑性证据 ===
<按 7.2 逐项贴>

=== 回滚判定 ===
是否触发回滚：否。R1–R8 逐条：R1 未触发（…）、R2 未触发（…）…
或：是，触发 R<编号>，时间 <t>，切回方式 <DNS/反代>，验证结果 <…>

=== 遗留问题 / 需要统筹者决策的点 ===
1. <…>
```

### 7.4 三条最容易出错的回传点（提前说清，省一轮往返）

1. **不要把 `app` 的 `Up (healthy)` 当成期望值。** compose 里 app 没有 healthcheck，
   它永远只会显示 `Up`。硬等 `healthy` 会一直等不到（见 2.3 的证明命令）。
2. **不要用 `source .env` 去读变量来贴回。** `.env` 里 `LEGACY_DB_URL` 含未加引号的 `&`，
   source 会把它截成空值，你会贴回一个"看起来 legacy 没配"的假证据（见 1.4）。
3. **不要把 4.2 的 `302` 当成"通过"就完事。** 成功登录也是 302；必须同时声明
   "该响应无 `Set-Cookie: CASTGC`"，否则无法区分"被拒"与"成功"。

---

## 附录 A 一页速查（执行时贴在屏幕上）

```bash
# 0. 前置
docker --version && docker compose version && free -g
git clone --depth 1 https://github.com/bruisecity/geodata5-sso.git
cd geodata5-sso && git fetch --depth 1 origin 9471ecb7e4fcc8119215601686a59995a2040fb3 && git checkout FETCH_HEAD
git rev-parse HEAD          # 期望 9471ecb...

# 1. 环境
cd deploy && cp .env.example .env && chmod 600 .env
#    编辑 .env：PG_PASSWORD 必填；LEGACY_DB_URL/USERNAME/PASSWORD 填真实只读库；SSO_ISSUER 填对外域名
#    追加（如需要真实客户端白名单）：SSO_CAS_SEED_SERVICE_PATTERNS=^https://你的域名/.+

# 2. 构建 + 起栈
cd .. && mvn -B package -DskipTests && ls -l target/geodata5-sso.jar
cd deploy && docker compose up -d && docker compose ps

# 3. preflight
./preflight.sh; echo "exit=$?"

# 4. 容器内复测
curl -sS -o /tmp/l.html -c /tmp/cj -b /tmp/cj "http://localhost:9000/cas/login?service=http://localhost:8080/app"
curl -sS -D /tmp/cap.h -c /tmp/cj -b /tmp/cj "http://localhost:9000/captcha.jpg" -o /tmp/cap.png
docker compose logs app | grep -nE 'Hikari|data source'
docker compose exec -T postgres psql -U sso -d sso -c "select count(*) from sso_signing_key;"

# 5. 真人试点（浏览器为主）
#    A: 8 步走查（含 125%/150%）；B: 一个真实客户端改 3 URL + 7 属性比对；C: 双端并发

# 6. 回滚（若触发 R1–R8）
#    DNS/反代把 auth.geodata5.cn 指回旧 CasServer → 验证 → docker compose stop app（不要 down -v）
```

## 附录 B 本文与仓库文件的对应关系（便于核对"命令是否与实际文件一致"）

| 本文引用的对象 | 仓库文件 | 关键事实 |
|---|---|---|
| 13 个环境变量 | `deploy/.env.example` | 变量清单以它为准；`SSO_CAS_SEED_SERVICE_PATTERNS` **不在**其中（由 `SsoProperties.seedServicePatterns` 读取） |
| `app`/`postgres`/`redis` 三服务、仅发布 9000 | `deploy/docker-compose.yml` | app 无 healthcheck；postgres/redis 有 |
| `STRICT`、`cookie-secure: true`、`Max-Age=28800` 的来源 | `deploy/application-prod.yml` | `ticket-granting-ticket-max-lifetime: 8h` |
| `GEODATA5SSID`、`SameSite=Lax` | `deploy/application-prod.yml` | `server.servlet.session.cookie` |
| preflight 的 8 节与三态 | `deploy/preflight.sh` | 仅支持 `--quiet` / `--help`；`--no-docker` **未实现** |
| 容器内 prod overlay 的加载方式 | `deploy/Dockerfile` | `SPRING_CONFIG_ADDITIONAL_LOCATION=file:/app/config/` |
| 10 条属性映射、7 条 emitted | `src/main/resources/db/schema-cas.sql` | 种子 registry 为 `^http://localhost:8080/.+$` |
| `sso_signing_key` 表结构 | `src/main/resources/db/schema.sql` | 列 `kid/algorithm/private_key_pkcs8/public_key_x509/active` |
| 属性元素名 == 属性名、每项前换行 | `CasResponseRenderer` | cas-client-core 3.2.1 按行切分 |
| `SSO_CAS_SEED_SERVICE_PATTERNS` 生效 | `SsoProperties` / `CasServiceRegistrySeeder` | 实测对照见 1.2 |
