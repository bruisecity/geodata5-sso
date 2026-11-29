# 验证记录（真实命令与结果）

本文件只记录**实际运行过**的命令与输出。凡未验证的项，显式标注「未验证」与原因。
构建环境：沙箱（2C/4G），Temurin JDK 21，Maven 3.9.16，依赖经镜像拉取。

质量复审（2026-11-29，任务评论 7713262299527515403）判定的 6 条 P0 + 5 条 P1 已全部修复并逐条复验如下。
每条都附「修复内容 + 实际执行的复验命令 + 实际输出」。

## 0. 总口径：`mvn -B test`（2026-11-29 实测）

```
rm -rf target && mvn -B test
```

```
Tests run: 5,  Failures: 0, Errors: 0, Skipped: 0 -- ApplicationContextTest
Tests run: 9,  Failures: 0, Errors: 0, Skipped: 0 -- CasResponseDialectTest
Tests run: 19, Failures: 0, Errors: 0, Skipped: 0 -- EndpointRegressionTest
Tests run: 33, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

`EndpointRegressionTest` 为本轮新增的 **HTTP 级回归**（真实端口 + JDK HttpClient + cookie jar，非 MockMvc），
每条用例的 `@DisplayName` 都钉死它复验的是哪条 P0（P0-1~P0-4、P1-1/P1-3/P1-4/P1-6 各有对应用例）。
冒烟（§3）与单测各自独立取证；两处结论一致。

## 1. P0 逐条修复与复验（2026-11-29 实测）

### P0-1 授权表缺列 / 授权码流 500
**修复**：`db/schema.sql` 的 `oauth2_authorization` 补齐 `user_code_*` 与 `device_code_*` 共 8 列并删掉多余的 `user_info`，与 `sql/sas/oauth2-authorization-schema.sql` 官方 DDL 列集对齐（已用脚本核对列名集合一致）。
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

- **P1-1 幻影测试**：已从本文档删除；对应行为由真实单测覆盖（登录页字段名模板断言、enabled=0 拒绝、服务身份客户端不注册 authorization_code——`ApplicationContextTest`）。
- **P1-2 ≥6 条 HTTP 测试**：`EndpointRegressionTest` 19 条（清单见 §0），覆盖授权码全流程、client_credentials、PKCE 强制、未注册 service 三路径 403、/api/me 无 token 401、ST 一次性等。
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

- **PostgreSQL / MySQL / Redis 真实连接**：未验证。沙箱无 PG/MySQL/Redis；生产联调用 `application-prod.yml` +
  docker-compose（含只读 MySQL 账号、双数据源），schema 均为标准 DDL。`/actuator/health` 在无 Redis 时按预期 DOWN。
- **生产部署实测（双池启动日志、只读账号拒绝写）**：未在真实 PG+MySQL 环境跑过。代码路径有单测与启动告警/拒绝逻辑，
  但"两个 Hikari 池出现在生产启动日志里"这一复验项需要部署侧联调时补验。
- **验证码图片 OCR 可读性**：`/cas/captcha.jpg` 渲染逻辑有单测参数（尺寸/长度），"人眼可读"未验证（无真实用户）。
- **第三方登录联邦**：仅建表（user_identity_binding），无 Provider 接入——一期范围外。
- T-15（user/CASold 第二张表）：按"两表并存、CASold 首次登录强制绑定"设计，未实现绑定流程（一期范围外，等业务确认）。

## 6. 双轨口令结论（架构 5.7 分歧点的裁决）

架构文档 5.7 未对"浏览器 MD5 摘要 + 服务端再 BCrypt"这一历史行为给出成文约定，按任务指示采用**双轨并存**：

- `BCRYPT` 轨 = `BCrypt(hex_md5(pw + "{username}"))` —— 覆盖 legacy JSP 摘要登录，主轨。
- `BCRYPT_PLAINTEXT` 轨 = `BCrypt(raw)` —— 仅当客户端**真的发明文**时写入并比对。
- 摘要是单向的：浏览器登录（发摘要）只可能落主轨；`legacy123` 原文不再直接可登（BCrypt 保护的是摘要而非原文——这是把
  不可逆摘要在服务端再加密的正确形态，旧实现曾"双摘要存储"导致摘要轨不可匹配，已修）。
- **影响面**：旧客户端（仍发 32 位十六进制摘要）与 POST 明文的新客户端均能登录并各自升级到对应 BCrypt 轨；
  两轨并存于 `sso_user_credential.alternate_*` 列，legacy 列 `varchar(50)` 物理上装不下 BCrypt(60) 故永不改写。
