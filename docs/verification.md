# 验证记录（真实命令与结果）

本文件只记录**实际运行过**的命令与输出。凡未验证的项，显式标注「未验证」与原因。
构建环境：沙箱（2C/4G），Temurin JDK 21，Maven 3.9.16，依赖经镜像拉取。

质量复审（2026-11-29，任务评论 7713262299527515403）判定的 6 条 P0 + 5 条 P1 已修复并逐条复验如下。
之后独立复检（2026-11-30，任务评论 7713440057486494731）又判出 4 条必修 + 5 条建议项，修复与复验见 §7。
每条都附「修复内容 + 实际执行的复验命令 + 实际输出」。

## 0. 总口径：`mvn -B test`（2026-11-30 实测，本轮修复后）

```
rm -rf target && mvn -B test
```

```
Tests run: 5,  Failures: 0, Errors: 0, Skipped: 0 -- ApplicationContextTest
Tests run: 2,  Failures: 0, Errors: 0, Skipped: 0 -- DdlDialectTest
Tests run: 2,  Failures: 0, Errors: 0, Skipped: 0 -- MySQLDriverPresenceTest
Tests run: 3,  Failures: 0, Errors: 0, Skipped: 0 -- ProviderRegistrationTest
Tests run: 9,  Failures: 0, Errors: 0, Skipped: 0 -- CasResponseDialectTest
Tests run: 7,  Failures: 0, Errors: 0, Skipped: 0 -- BaselineReviewR2HttpTest
Tests run: 2,  Failures: 0, Errors: 0, Skipped: 0 -- CaptchaEnforcementTest
Tests run: 19, Failures: 0, Errors: 0, Skipped: 0 -- EndpointRegressionTest
Tests run: 49, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

> 上一版此处写 `Tests run: 33`，那是复检前（main @ d91ab45）的数字，而当时的 33 条全绿**并没有**覆盖复检判出的
> 4 条缺陷——这正是复检"绿灯 ≠ 正确"的论据。本轮新增 16 条（7 + 2 + 2 + 2 + 3），总数 49。

`EndpointRegressionTest` 为 2026-11-29 那轮新增的 **HTTP 级回归**（真实端口 + JDK HttpClient + cookie jar，非 MockMvc），
每条用例的 `@DisplayName` 都钉死它复验的是哪条缺陷。

**更正一处虚报（P1-7，复检指出 :24 原文错误）**：上一版此处写"P0-1~P0-4、P1-1/P1-3/P1-4/P1-6 各有对应用例"。
实际当时**没有**同源登录成功用例，也**没有**验证码强制用例——`EndpointRegressionTest` 里只有"跨站 Origin 被拒"，
缺少其对照组"同源 Origin 应放行"，所以 P0-新1 才能带着绿灯上线。两类用例本轮已补，见 §7。

## 1. P0 逐条修复与复验（2026-11-29 实测）

### P0-1 授权表缺列 / 授权码流 500
**修复**：`db/schema.sql` 的 `oauth2_authorization` 补齐 `user_code_*` 与 `device_code_*` 共 8 列并删掉多余的 `user_info`，与 `sql/sas/oauth2-authorization-schema.sql` 官方 DDL 列集对齐。

**更正（P1-7）**：上一版在此写"已用脚本核对列名集合一致"。那次核对是手动跑的一次性命令，**没有**落成测试，
仓库里 `grep -rn "parity\|column set" src/test` 只命中注释。本轮补成真测试：`DdlDialectTest.columnParityBetweenDeployedAndUpstream`
逐列比对两套 DDL，`mvn -B test` 中实际运行（见 §7.5）。
另修掉一层复审未测到的缺陷：SAS 持久化 Principal 时自带的 Jackson 3 行映射器不认识 `CasUserPrincipal`
（`PolymorphicTypeValidator denied`），code 换 token 会 500。`AuthorizationServerConfig.authorizationService` 现在装了带
`cn.geodata.sso.` 白名单的自定义 `JsonMapper`。
**复验**（打包后双次重启探针，见 §3）：

```
GET /oauth2/authorize（无会话）        -> 302 → /login（不再 500）
带会话完成授权                        -> 302 → callback?code=tQE-…&state=xyz
POST /oauth2/token（code+PKCE）       -> 200，含 access_token/id_token/refresh_token
```

### P0-2 客户端密钥 401 invalid_client
**修复**：`PasswordEncoder` 改为 `PasswordEncoderFactories.createDelegatingPasswordEncoder()`；密钥存 `{bcrypt}` 前缀格式，由前缀路由算法。
**复验**：

```
curl -u demo-service:demo-service-secret -d grant_type=client_credentials /oauth2/token -> 200（JWT，3 段）
curl -u demo-service:not-the-secret    同上 -> 401 invalid_client（防"全放行"回归哨兵）
```

### P0-3 服务白名单校验缺失（开放重定向/ST 泄漏）
**修复**：`service-registry-mode` 默认改 STRICT；`CasEndpointController.loginGet` 入口先查 `isAllowed(service)`；
`CasServiceTicketSuccessHandler` 在签发 ST 前同样强制校验；`redirectToService` 只回白名单绝对 URL。
**复验**：

```
GET  /cas/login?service=http://evil.example.com/steal（未登录） -> 403
POST /cas/login?service=http://evil.example.com/steal（已认证） -> 403（无 ticket 泄漏）
POST /cas/login?service=<已注册 localhost:8080>               -> 302 + ST-…（正常路径不受影响）
```

### P0-4 无失败计数/锁定，验证码零调用
**修复**：登录前置 `countRecentFailures >= 5`（30 分钟窗口）即拒绝并写 `sso_login_audit`；按用户名与来源 IP 双计数；
`CasCaptchaValidationFilter` 在登录 POST 上真实调用 `captchaService.verify(session, yzm)`。
过程中发现并修掉一个隐藏根因：`authenticate()` 上的 `@Transactional` 会把失败审计行随异常一起回滚、令锁定阈值永远达不到——已移除该注解并将审计写入改为 `REQUIRES_NEW`。
**复验**：

```
5 次错误口令后，第 6 次用正确口令登录 -> 仍被拒（302 ?error=用户名或密码错误）
验证码开启态（SPRING_APPLICATION_JSON 强制 captcha-required=true 且不 bypass）：
  POST /cas/login 不带 yzm          -> 302 ?error=验证码错误或已失效
  POST /cas/login 带错误 yzm=ZZZZ   -> 302 ?error=验证码错误或已失效
```

### P0-5 签名密钥每次重启随机生成
**修复**：新增 `sso_signing_key` 表 + `SigningKeyStore`；`kid = SHA-256(公钥 DER) 前 16 字节 base64url`（指纹而非随机数）；密钥落库持久化，亦支持 `sso.jwt.signing-key-path` 挂 PEM；轮换时旧公钥仍发布用于验签。
**复验**（两次独立 `java -jar` 重启，共用同一个文件库）：

```
kid（第 1 次启动）= Z_e3-xd3DyWijweBxiiw-g
kid（第 2 次启动）= Z_e3-xd3DyWijweBxiiw-g        ← 完全一致
第 1 次启动签发的 access_token，第 2 次启动后调用 /api/me -> 200 ← 跨重启仍可验签
```

### P0-6 单数据源混用 legacy 表 / 环境变量错位
**修复**：新增 `sso.legacy.datasource`（第二只读数据源，`readOnly=true` + 独立 Hikari pool `legacy-readonly`）；
`LegacyUserRepository` 走 `@Qualifier("legacyJdbcTemplate")`；`LegacyReadOnlyGuard` 在代码层拒绝任何对 legacy 表的写（`BootstrapSeeder` 播种前必查）；
`deploy/application-prod.yml` 双数据源（自有表 PG 可写 + legacy MySQL 只读账号）；`deploy/.env.example` 变量名与 prod 对齐；
`docker-compose.yml` initdb 不再挂 `t_customer`（移至 `db/schema-local-legacy.sql`，仅 local/test profile 应用）。
**复验**：

- 单测 `mvn -B test` 全绿（H2 local 模式下 guard 明确告警"仅本地正确"）。
- 结构性验证：本地无外部 MySQL 时启动日志打出 `sso.legacy.datasource.url is not set ... Only correct for local/dev H2`；
  生产配置了 `LEGACY_DB_URL` 时走独立池并拒绝写。**生产 PG/MySQL 真实联调未验证**（沙箱无 PG/MySQL，见 §5）。

## 2. P1 修复与复验

- **P1-1 幻影测试**：已从本文档删除；对应行为由真实单测覆盖。**更正（P1-7，复检指出 :98 归属错误）**：上一版把三件事全部
  归给 `ApplicationContextTest`，实际归属是——登录页字段名 `EndpointRegressionTest.loginPageKeepsLegacyFieldNames`、
  `enabled=0` 拒绝 `EndpointRegressionTest.disabledAccountRejected`、而"服务身份客户端不注册 authorization_code"
  **当时根本没有测试**。前两项本轮确认在 `EndpointRegressionTest` 第 353/363 行附近实际运行；
  第三项本轮补了断言（`ApplicationContextTest` 内新增用例，见 §7.5），不再是空口声明。
- **P1-2 ≥6 条 HTTP 测试**：`EndpointRegressionTest` 19 条（清单见 §0），覆盖授权码全流程、client_credentials、PKCE 强制、未注册 service 三路径 403、/api/me 无 token 401、ST 一次性等；本轮再补 `BaselineReviewR2HttpTest` 7 条与 `CaptchaEnforcementTest` 2 条。
- **P1-3 CSRF 禁用 + 跨站 POST**：保留禁用（兼容 legacy 表单），加 `CasLoginOriginValidationFilter`（Origin/Referer 主机不一致即 403）。复验：`Origin: http://attacker.example.com` 的登录 POST → 403。
- **P1-4 Cookie 属性**：`CASTGC`/`JSESSIONID` 统一 `SameSite=Lax` + prod `cookie-secure: true` + `server.forward-headers-strategy: framework`。复验（Set-Cookie 原文）：`CASTGC=TGT-…; Max-Age=28800; Path=/; HttpOnly; SameSite=Lax`。
- **P1-6 actuator 收口**：默认仅暴露 `health,info`；`/actuator/metrics` 匿名 → 401；`/actuator/health` 保持容器健康检查可达（单测断言 200）。

## 3. 运行时冒烟（2026-11-29 实测，打包后独立进程）

打包：`rm -rf target && mvn -B -DskipTests package`（沙箱文件系统 bug 见 §4）。

启动：`SPRING_PROFILES_ACTIVE=local SPRING_DATASOURCE_URL=jdbc:h2:file:… SSO_ISSUER=… java -jar target/geodata5-sso.jar`
（文件库而非内存库——锁定状态、签名密钥随重启存续，才能测出 P0-4/P0-5 的真实行为）。

| 探测 | 结果 | 说明 |
|---|---|---|
| GET `/.well-known/openid-configuration` | **200** | OIDC discovery 元数据完整 |
| GET `/oauth2/jwks` | **200** | kid 两次重启一致（P0-5） |
| GET `/oauth2/authorize`（无会话） | **302 → /login** | 不再 500（P0-1） |
| 授权码全流程（authorize→login→authorize→token） | **200** | access_token / id_token / refresh_token 齐全 |
| POST `/oauth2/token` client_credentials | **200** | JWT；错误 secret → 401（P0-2） |
| GET `/cas/login?service=<未注册>` | **403** | P0-3 |
| POST `/cas/login`（已认证 + 未注册 service） | **403** | P0-3 成功侧路径 |
| POST `/cas/login`（已注册 service） | **302 + ST-…** | 正常路径不受影响 |
| `serviceValidate`（真 ST） | **200** | 7 属性 XML 同构生产抓包 |
| 同一 ST 二次校验 | **200 INVALID_TICKET** | ST 一次性（HTTP 200 是 CAS 协议方言，失败在响应体） |
| 5 次错误口令 + 第 6 次正确口令 | **拒绝** | P0-4 锁定生效 |
| 验证码开启 + 无/错 yzm | **302 ?error=验证码错误或已失效** | P0-4 验证码真实校验 |
| GET `/api/me`（无 token） | **401** | Bearer 入口 |
| GET `/api/me`（boot1 的 token @ boot2） | **200** | P0-5 跨重启验签 |
| GET `/actuator/metrics` | **401** | P1-6 |
| Set-Cookie（CASTGC） | `…; HttpOnly; SameSite=Lax` | P1-4 |

真实 ST 校验响应体（与 2026-11-27 生产抓包同构）：

```xml
<cas:serviceResponse xmlns:cas='http://www.yale.edu/tp/cas'><cas:authenticationSuccess><cas:user>legacy_user</cas:user><cas:attributes>
<cas:username>legacy_user</cas:username>
<cas:userId>2002</cas:userId>
<cas:realName>李四</cas:realName>
<cas:workFor>地质调查院</cas:workFor>
<cas:email>lisi@geodata.cn</cas:email>
<cas:mobile>13800000002</cas:mobile>
<cas:createdFrom>LOCAL</cas:createdFrom>
</cas:attributes></cas:authenticationSuccess></cas:serviceResponse>
```

## 4. 本轮发现并修复的真实缺陷（均有失败先证）

1. **`/oauth2/token` 500（复审未测到的一层）**：code 换 token 时 SAS 自带 Jackson 3 映射器解析 `CasUserPrincipal` 被
   `PolymorphicTypeValidator` 拒绝。失败先证：`code exchange failed: status 500`。修复：`AuthorizationServerConfig.authorizationService()`
   装自定义 `JsonMapper`（允许 `cn.geodata.sso.` / `java.util.` / `java.lang.` 子类型）。修后该步 200。
2. **`@Transactional` 回滚审计行（P0-4 的隐藏根因）**：`authenticate()` 抛 BadCredentials 时失败审计行一并回滚，阈值永远达不到，
   第 6 次正确口令照常登录。失败先证：HTTP 用例 `bruteForceLocksAccount` 第一次运行即失败。修复：移除注解、审计写入 `REQUIRES_NEW`。
3. **授权链 401 而非 302 到登录页**：SAS 链对 `/oauth2/**` 一律 Bearer 401，浏览器无法发起授权码流。修复：`/oauth2/authorize`
   单独配 `LoginUrlAuthenticationEntryPoint("/login")`。
4. **双前缀登录 POST 405（前一轮）**：`PathPatternRequestMatcher` 读缓存的 `PATH_ATTRIBUTE`，wrapper 不可见。修复：wrapper
   对该属性按规范 URI 重新解析。
5. **OIDC discovery 404（前一轮）**：未 `.oidc(withDefaults())`。

## 5. 未验证项（诚实边界）

> **2026-11-30 更新（部署前检查①：真实中间件联调）**
> 前两条已从「未验证」推进到「已实测」，结论是**实测不通过**，不是通过。详见
> `docs/deployment-checklist.md` 与 `deploy/preflight.sh`。
> 沙箱无 Docker（`docker: NOT FOUND`、`/var/run/docker.sock` 不存在），因此改用用户态二进制拉起
> 真实的 **PostgreSQL 16.16 / MySQL 8.0.36 / Redis 7.2.4**，把 compose 里两个 initdb 挂载的 DDL
> 原样灌入真实 PG，再以 `prod` profile 启动应用取证。

- **PostgreSQL / MySQL / Redis 真实连接**：**已实测，部分通过**。
  - PG16.16 / MySQL 8.0.36 / Redis 7.2.4 均实连成功，端口 5432 / 3306 / 6379 可达；
  - initdb 的两个 DDL 原样应用成功：9 张表全建（`cas_*`、`sso_*`、`oauth2_*`、`user_identity_binding`），
    `t_customer` 在 PG 中为 **0**（无假 legacy 表，P0-6 修复生效）；
  - `/actuator/health` 双向实测成立：Redis 在线 → `200 {"status":"UP"}`；
    指向无人监听端口 → `503 {"status":"DOWN"}`（`liveness`/`readiness` 仍 UP，探针语义需另议）；
  - **未通过**：`sso_signing_key` 落库为 **0**，写入报 `Connection is read-only` —— 根因是下面的双池缺陷。

- **生产部署实测（双池启动日志、只读账号拒绝写）**：**已实测，不通过（P0 缺陷）**。
  启动日志里**只有一个** Hikari 池 `legacy-readonly`，**没有任何主 PG 池**（无 `HikariPool-1`、无 `PgConnection`）。
  Boot `--debug` 条件评估报告给出机制：
  `DataSourceAutoConfiguration.PooledDataSourceConfiguration` 因
  `@ConditionalOnMissingBean(DataSource)` 发现已存在 `legacyDataSource` 而 **不创建主池**；
  `JdbcTemplateAutoConfiguration` 的 `@ConditionalOnSingleCandidate` 把 `legacyDataSource` 认成唯一候选。
  后果：7 处按类型注入（无 `@Qualifier`）的 `JdbcTemplate` 全部落到 MySQL 只读池，
  「自有表」实际写进了 legacy 只读库。交叉证据：`pg_stat_activity(datname=sso)` 连接数 **0**，
  `information_schema.processlist` 中 `readonly_user` 连接 **8** 条（正好等于 `maximum-pool-size=8`）。
  - 只读账号权限本身是对的：`GRANT SELECT ON geodata.*`，`INSERT` 实测报
    `1142 INSERT command denied to user 'readonly_user'@'localhost' for table 't_customer'`；
  - 但**应用侧只读拒绝未被真正触发**（写请求没走到预期路径），该项不得核销为通过。
  - 同一根因链上还有两个必须一起修的缺陷：主数据源驱动在 base `application.yml` 里硬编码
    `org.h2.Driver` 且 prod 未覆盖（主池一旦建起来就会 `Driver org.h2.Driver claims to not accept jdbcUrl`）；
    `deploy/Dockerfile` 不 COPY `application-prod.yml`、compose 也不挂载它（prod 配置实际未加载）。
  - **`docker compose up` 本体未能执行**（沙箱无 Docker），该项「三服务全绿」只能在部署机核销。
- **验证码图片 OCR 可读性**：`/cas/captcha.jpg` 渲染逻辑有单测参数（尺寸/长度），"人眼可读"未验证（无真实用户）。
- **第三方登录联邦**：仅建表（user_identity_binding），无 Provider 接入——一期范围外。
- T-15（user/CASold 第二张表）：按"两表并存、CASold 首次登录强制绑定"设计，未实现绑定流程（一期范围外，等业务确认）。

### 5.1 收口轮更新（2026-12-01）：D1/D2/D3 修复后，上节两条「未通过」已转 PASS

上节把「真实连接」与「生产部署实测」两条记为未通过，原因是 D1（主 PG 池未创建）+ D2（prod 未覆盖 H2 驱动）
+ D3（prod 配置未加载）。三个缺陷已按 `docs/deployment-checklist.md` §7 修复并逐条实测：

| 项 | 修复前（2026-11-30） | 修复后（2026-12-01 实测） |
|----|---------------------|--------------------------|
| 主 PG 池 | 无（`pg_stat_activity` 0） | `HikariPool-1` + `PgConnection`，PG 侧 10 条连接 |
| legacy 池 | `legacy-readonly`，MySQL 8 条 | 同上，且写入不再误落到它 |
| `sso_signing_key` | 0，写入报 `Connection is read-only` | **1**，`kid=iNDb6aFaj0GBnGWiIBEk6Q`，pkcs8 长 1624 / x509 长 392 |
| 只读拒写 | 仅 MySQL 侧 1142 | L1 1142 + L2 池 `isReadOnly()` + L3 `assertWritable` 抛异常 |
| prod 配置是否加载 | 未加载（`GEODATA5SSID` 未生效） | **加载**：`GEODATA5SSID=<...>; HttpOnly; SameSite=Lax` |
| prod 验证码 | 未校验 | 无 `yzm` / 错 `yzm` 均 302 `?error=验证码错误或已失效`，不发票 |
| prod CASTGC | 无 `Secure` | `CASTGC=TGT-...; Expires=...; Max-Age=28800; Path=/; **Secure**; HttpOnly; SameSite=Lax` |

D3 的「prod 是否真的生效」用真实 HTTP 收敛：`/cas/login` 页面渲染 `name="yzm"` + `captcha.jpg`；
POST 无验证码与错验证码都被 302 打回；会话 cookie 名为 `GEODATA5SSID`（不是 `JSESSIONID`）；
登录成功后 `CASTGC` 带 `Secure`。
**取证方式有一处保留**：为在沙箱里驱动到「登录成功」这一步，启动时用命令行参数单独把
`--sso.cas.login-page.captcha-required=false` 覆盖掉（命令行优先级最高），其余全部来自
`deploy/application-prod.yml`。因此上表中除「验证码被强制」一条来自验证码开启的那次运行外，
其余 prod 行为证据都来自这份 overlay 本身。

仍未核销：`docker compose up` 本体（沙箱无 Docker，B1），以及容器内 prod 行为——
两者都只能在部署机上执行，不得在本沙箱标为通过。

## 6. 双轨口令结论（架构 5.7 分歧点的裁决）

架构文档 5.7 未对"浏览器 MD5 摘要 + 服务端再 BCrypt"这一历史行为给出成文约定，按任务指示采用**双轨并存**：

- `BCRYPT` 轨 = `BCrypt(hex_md5(pw + "{username}"))` —— 覆盖 legacy JSP 摘要登录，主轨。
- `BCRYPT_PLAINTEXT` 轨 = `BCrypt(raw)` —— 仅当客户端**真的发明文**时写入并比对。
- 摘要是单向的：浏览器登录（发摘要）只可能落主轨；`legacy123` 原文不再直接可登（BCrypt 保护的是摘要而非原文——这是把
  不可逆摘要在服务端再加密的正确形态，旧实现曾"双摘要存储"导致摘要轨不可匹配，已修）。
- **影响面**：旧客户端（仍发 32 位十六进制摘要）与 POST 明文的新客户端均能登录并各自升级到对应 BCrypt 轨；
  两轨并存于 `sso_user_credential.alternate_*` 列，legacy 列 `varchar(50)` 物理上装不下 BCrypt(60) 故永不改写。


## 7. 复检（2026-11-30）4 条必修 + 建议项：逐条复现与修复后实测

复检任务评论 7713440057486494731 判定 main @ d91ab45 **不能作为基线**。本节逐条记录：
复现命令 → 修复前实测现象 → 修复后实测输出。所有「修复后」数据均为本轮在本机 `git clone` 后重新构建、
重新运行得到，未沿用任何历史记录。

每条必修都按同一口径自证：**把修复回退 → 跑对应用例 → 确认它确实失败 → 恢复 → 确认它转绿**。
只有这样才能证明用例不是恒真断言。下文的「回退验证」就是这条证据。

### 7.1 P0-新1 同源登录一律 403

**根因**：`CasLoginOriginValidationFilter.isSameOrigin()` 用 `Set.of(expected, std(requestScheme), std(scheme))`
比对本源端口。`Set.of` 遇重复元素抛 `IllegalArgumentException`，而重复是**必然**的：
直连 HTTP 时 `requestScheme` 与 `scheme` 都是 `http`（80 出现两次），代理终止 TLS 时都是 `https`（443 出现两次）。
该异常被方法末尾的 `catch (IllegalArgumentException ex) { return false; }` 吞掉，读作"非同源"——
于是**所有携带 Origin 的浏览器登录 POST**（浏览器一定会带）都被 403。

**复现命令**（单脚本内起服、探、杀；端口用实际随机端口）：

```
rm -rf target && mvn -B test -Dtest='BaselineReviewR2HttpTest#sameOriginPostWithOriginHeaderIssuesTicket'
```

**修复前实测**（回退 `isSameOrigin` 为 `Set.of(...)` 版本后原样运行）：

```
WARN CasLoginOriginValidationFilter : cross-origin login POST refused:
     Origin/Referer=http://localhost:37297 host=localhost path=/cas/login
AssertionFailedError: a same-origin browser login POST must not be refused:
     403 Cross-origin login submission refused ==> expected: <302> but was: <403>
Tests run: 1, Failures: 1
```

**修复**：显式去重，不再依赖会拒绝重复元素的集合工厂。

```java
Set<Integer> acceptablePorts = new java.util.HashSet<>();
acceptablePorts.add(expected);
acceptablePorts.add("https".equalsIgnoreCase(requestScheme) ? 443 : 80);
acceptablePorts.add("https".equalsIgnoreCase(scheme) ? 443 : 80);
```

**修复后实测**：

```
Tests run: 7, Failures: 0, Errors: 0 -- BaselineReviewR2HttpTest
  sameOriginPostWithOriginHeaderIssuesTicket  PASS  (Origin: http://localhost:<实际端口> -> 302 + ticket=ST-)
  sameOriginPostWithRefererIssuesTicket       PASS  (仅 Referer、无 Origin -> 302 + ticket=ST-)
  foreignHostStillRefused                     PASS  (Origin: localhost:<port+1> -> 403，门没被整体拆掉)
```

第三条是刻意加的对照组：证明修复只放行真同源，而不是把这道门删了。

### 7.2 P0-新2 提供者双注册，锁定阈值 3 次即触发

**根因**：`LegacyDualPasswordAuthenticationProvider` 同时有 `@Component`（进全局父 `AuthenticationManager`）
与 `SecurityConfig:218` 的显式 `.authenticationProvider(provider)`（进 CAS 链的局部 `ProviderManager`）。
失败时局部 manager 先跑一次、抛 `BadCredentialsException` 后委派父 manager 再跑一次：**每次失败写 2 行审计**，
配置的 `lock-threshold: 5` 在**第 3 次**尝试就被凑满。

**复现命令**：

```
rm -rf target && mvn -B test -Dtest='ProviderRegistrationTest,BaselineReviewR2HttpTest#lockThresholdIsFiveNotLower+fifthFailureLocksAndSixthIsRefused'
```

**修复前实测**（把 `@Component` 加回去后原样运行）：

```
Tests run: 3, Failures: 3 -- ProviderRegistrationTest
  providerIsNotABean          FAIL  expected: <null> but was: <LegacyDualPasswordAuthenticationProvider@94ba90a>
  noProviderBeanOfThatType    FAIL  found provider bean(s) [LegacyDualPasswordAuthenticationProvider]
  providerClassIsNotAnnotatedAsComponent  FAIL  expected: <false> but was: <true>

Tests run: 2, Failures: 1 -- BaselineReviewR2HttpTest
  lockThresholdIsFiveNotLower  FAIL  audit rows must be 1:1 with failed attempts, not 2:1
                                     ==> expected: <4> but was: <5>
```

注意 `expected: <4> but was: <5>`：4 次失败被记成 5 行——正是复检说的 2:1 审计。第 5 次尝试就锁了。

**修复**：二选一，去掉 bean 注册这条。类不再带 `@Component`（连 import 一并删除），
改由 `SecurityConfig.casChain(...)` 用 `new` 构造后交给它唯一需要的链，保留 `@Component` 会立刻被守卫判红。

**修复后实测**：

```
Tests run: 3, Failures: 0 -- ProviderRegistrationTest
Tests run: 7, Failures: 0 -- BaselineReviewR2HttpTest
  lockThresholdIsFiveNotLower        PASS  4 次失败 -> 审计恰好 4 行；第 5 次正确口令仍拿到 ST
  fifthFailureLocksAndSixthIsRefused PASS  5 次失败 -> 5 行 + 1 行 LOGIN_LOCKED；第 6 次正确口令被拒、无 CASTGC
```

### 7.3 P1-3 compose initdb 灌 MySQL 方言 DDL

**根因**：`docker-compose.yml:40` 把 `sql/sas`（含 `blob` / 裸 `timestamp`，文件头自己就写明 PG 需改）挂进
PostgreSQL 的 `docker-entrypoint-initdb.d`。PG 在第一个 `blob` 列即中断（`Unknown data type: "BLOB"`），
全新生产库起不来；同时同一批表存在两套方言，是漂移隐患。

**复现命令**（本机无 docker / 无 psql，改用静态守卫取证：直接对 compose 实际挂载的字节做断言）：

```
rm -rf target && mvn -B test -Dtest='DdlDialectTest'
```

**修复前实测**（把 `- ../sql/sas:/docker-entrypoint-initdb.d/01-sas:ro` 加回 volumes 后原样运行）：

```
AssertionFailedError: sql/sas/oauth2-authorization-schema.sql declares a blob column;
     PostgreSQL aborts initdb on it ==> expected: <false> but was: <true>
Tests run: 2, Failures: 1
```

**修复**：删掉 `sql/sas` 挂载，只挂应用自己的、本来就是 PG 类型的 `schema.sql` + `schema-cas.sql`；
`sql/sas/*` 保留为「上游参考、不部署」，文件头明确写死这一点。全库只有一套方言的 DDL。

**修复后实测**：

```
Tests run: 2, Failures: 0 -- DdlDialectTest
  mountedFilesArePostgresqlClean        PASS  compose 挂载的每个 .sql 无 blob、无裸 timestamp
  columnParityBetweenDeployedAndUpstream PASS  schema.sql 与 sql/sas/* 逐表逐列一致
```

**一处自查发现并修补的守卫缺口（值得记录）**：第一版 `DdlDialectTest` 只匹配 `*.sql:` 形式的挂载，
而缺陷的原始形态是**目录挂载**（`../sql/sas:/docker-entrypoint-initdb.d/01-sas:ro`）。
把缺陷原样加回去时该用例**仍然绿**——守卫有洞。已改为展开目录并逐个扫描其中的 `.sql`，
再重跑上面的「修复前实测」，才真正红。这正是复检要求的「同类缺陷不能再带绿灯上线」。

**未验证**：本机无 Docker、无 PostgreSQL，`docker compose up` 与真实 initdb 未能实跑。
上面的证据只到「挂载的 DDL 不含 PG 拒绝的类型」这一层；真实建库仍需部署侧补验（见 §5）。

### 7.4 P1-4 pom 缺 MySQL 驱动而 prod 指定 com.mysql.cj.jdbc.Driver

**根因**：`deploy/application-prod.yml` 的 legacy 数据源写死 `driver-class-name: com.mysql.cj.jdbc.Driver`，
`pom.xml` 却没有 MySQL 驱动（复检在构建产物上量到 `unzip -l | grep -ci mysql` = 0）。编译不报错、测试不受影响，
生产容器在启动时才会死于 `Failed to load driver class`。

**复现命令**：

```
rm -rf target && mvn -B test -Dtest='MySQLDriverPresenceTest'
```

**修复前实测**（把 `com.mysql:mysql-connector-j` 依赖从 pom 删除后原样运行）：

```
java.lang.ClassNotFoundException: com.mysql.cj.jdbc.Driver
Tests run: 2, Failures: 0, Errors: 1
  driverClassIsLoadable  FAIL  ClassNotFound com.mysql.cj.jdbc.Driver
```

**修复**：补 `com.mysql:mysql-connector-j`（`runtime` scope，由 Boot 4.1.3 的 BOM 管版本，即 26.10.0），
并用测试锁死：`Class.forName("com.mysql.cj.jdbc.Driver")` 必须可加载且实现 `java.sql.Driver`；
第二条用例再把守卫与 prod 配置里的 `driver-class-name` 对齐，防止"改了 prod 配置、守卫还在测别的类"。

**修复后实测**：

```
Tests run: 2, Failures: 0 -- MySQLDriverPresenceTest
  driverClassIsLoadable            PASS
  guardTracksTheProdProfileValue   PASS

打包产物实测（mvn -DskipTests package 后）：
unzip -l target/geodata5-sso.jar | grep -i mysql
  2618793  2026-10-05 15:53  BOOT-INF/lib/mysql-connector-j-26.10.0.jar
```

**未验证**：沙箱无 MySQL，真实连库未跑（见 §5）。

### 7.5 建议项同批修复

- **P1-5 STRICT 模式白名单只播种 localhost:8080**：`SsoProperties.Cas` 新增 `seed-service-patterns`，
  新增 `CasServiceRegistrySeeder`（`ApplicationRunner`，幂等 upsert、启动即校验正则可编译），
  按环境注入白名单：`sso.cas.seed-service-patterns` / 环境变量 `SSO_CAS_SERVICE_PATTERNS`。
  未配置时不播种，只在 STRICT 模式下打一行提示，不再静默只认 `localhost:8080`。
  **取证方式**：该条以配置能力 + 幂等播种实现，`mvn -B test` 中随上下文启动实际执行（`ApplicationContextTest` 上下文加载通过）。
  **未验证**：生产环境按环境注入后的真实白名单命中未在部署侧实跑。
- **P1-6 未知用户不入审计（ghost_rows 0）**：失败审计前移到用户解析之前，
  未知用户 / 禁用 / `created_from` 不匹配三条早退分支各自写一行审计。
  复检量到的 `ghost_rows = 0` 现在是 `2`（两次未知用户尝试 → 恰好两行）：
  `BaselineReviewR2HttpTest.unknownUserAttemptsAreAudited  PASS`。
- **P1-8 `TRUST_FORWARDED_FOR` 用 `Boolean.getBoolean` 读 JVM 属性**：改为
  `props.getLegacy().isTrustForwardedClientIp()`（Spring 配置 `sso.legacy.trust-forwarded-client-ip`），
  不再依赖 `-D` 属性；`currentClientIp()` 由 `static` 改为实例方法以读注入的配置。
  **取证方式**：代码路径变更，`mvn -B test` 全绿（锁定按 IP 计数用例依赖该值，实际执行通过）。
- **P2-1 JSESSIONID 缺 SameSite**：`application.yml` 增 `server.servlet.session.cookie.same-site: lax`，
  与 `CASTGC` 的 `SameSite=Lax` 一致。实测：
  `BaselineReviewR2HttpTest.sessionCookieHasSameSite  PASS`（断言 Set-Cookie 原文同时含 `samesite=lax` 与 `httponly`）。
- **P1-7 verification.md 虚报覆盖**：三处逐处纠正——§0 的 33 条与"各有对应用例"、§1 P0-1 的"脚本核对列集一致"、
  §2 的类归属错误。其中"服务身份客户端不注册 authorization_code"当时确无测试，本轮在
  `ApplicationContextTest.seededClients` 补了真断言（正向：`client_credentials` 存在；反向：`authorization_code` 不存在）。

### 7.6 本轮额外发现并修复的缺陷（复检未列）

`application.yml` 基础配置 `captcha-bypass-for-local-profile: true`，而 prod overlay 设了
`captcha-required: true` 却从未覆盖 bypass——**生产继承 bypass=true，验证码实际从不强制**。
与 P0-4 同源：控制看似存在、实则不生效。已改为基础默认 `false`，仅在 `local` profile 显式允许 bypass，
并补 `CaptchaEnforcementTest`（独立上下文把两项都按生产口径打开）：
无 `yzm` → 302 `error=验证码错误或已失效`；错 `yzm` → 同；两者均无 `ST`、无 `CASTGC`。
