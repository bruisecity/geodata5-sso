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

### 4.1 上线前人工走查（部署机浏览器，必做）

脚本无法替代这一步：它验的是**你面前这块屏、这台机器的字体渲染**下验证码是否真的读得出。
在部署机上用真实浏览器（Chrome / Edge 均可）执行：

| # | 操作 | 预期结果 |
|---|---|---|
| 1 | 打开 `https://<部署域名>/cas/login?service=<已登记服务>` | 200，页面出现验证码图片与输入框 |
| 2 | 点验证码图一次 | 图片刷新（`/captcha.jpg?t=...`，浏览器 Network 里是新的 PNG 请求） |
| 3 | 肉眼连续看 10 张（每次点图刷新），逐张写下猜的 4 个字符，先不上机 | **10 张里至少 9 张能一眼读清**；出现"某位字符被干扰线盖住看不清"记为失败 |
| 4 | 输入第 3 步刚那一张的字符 + 正确账号口令，提交 | 302 跳到 `service`，URL 带 `ticket=ST-...`；响应 `Set-Cookie` 含 `CASTGC` |
| 5 | 刷新页面换一张码，故意输错一位字符 + 正确账号口令，提交 | 回到登录页且 `?error=验证码错误或已失效`；**无 `ticket=`、无 `CASTGC`** |
| 6 | 提交时把页面里 `yzm` 输入框留空 | 同上被拒，不发票据 |
| 7 | 浏览器 DevTools 看第 1 步的 `/captcha.jpg` 响应头 | `Content-Type: image/png`、`Cache-Control: no-store,no-cache,must-revalidate`；**不应出现 `X-Captcha-Truth`**（该头只存在于采样副本，仓库代码不会输出） |
| 8 | 若部署机是高分屏，把浏览器缩放到 125%/150% 再看第 3 步 | 字符仍完整、不糊；若出现字形被裁，记录缩放比例与截图 |

判读标准说明：步骤 3 的"一眼读清"指 3 秒内能确定 4 个字符，不需要靠猜。
不达标的处理路径见本节下方"字体差异复测"。

**字体差异复测**：容器基础镜像若与本机字体不同，字形宽度会变，步距 20px 的边缘余量（本机实测余 12px）
可能被吃掉。复测方式：

```bash
# 在部署机上取 30 张，看第 4 个字符是否被右边界裁掉（纯背景列应为 0，裁切会看到贴边墨迹）
for i in $(seq 1 30); do curl -s -c /tmp/cj -b /tmp/cj \
  "http://localhost:9000/captcha.jpg" -o /tmp/cap_$i.png; done
python3 - <<'PY'
from PIL import Image; import numpy as np, glob
for f in sorted(glob.glob('/tmp/cap_*.png')):
    a=np.asarray(Image.open(f).convert('L')).astype(int)
    print(f, 'right-edge-ink' if a[:,-3:].min()<140 else 'ok')
PY
```

全部 `ok` 即步距安全；若普遍 `right-edge-ink`，说明该字体更宽，需把 `sso.cas.captcha.width`
调到 108–112（或把步距降到 19），改后重跑本节步骤 1–6。

### 4.2 本机已完成的实测（供对照，不必重做）

- 40 张样本人眼盲读 40/40；OCR 整串 60%（改前同口径 36/40、36.7%）——方法与明细见 `docs/verification.md` §8。
- 样本图归档在 `docs/captcha-samples/`（before / after 各 40 张，配 `readability-*.csv`）。



## 5. 启动与自检

```bash
docker compose -f deploy/docker-compose.yml up -d --build
curl -fsS http://localhost:9000/actuator/health   # 仅 health/info 暴露，其余需认证
```

`/actuator/metrics` 匿名应为 401；`/cas/login?service=<未登记>` 应为 403。
