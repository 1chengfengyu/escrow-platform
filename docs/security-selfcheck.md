# 安全自查清单

这份文件是**自测记录**，不是第三方评估，也不是渗透报告。它只回答一个问题：这个仓库里有哪些防护、我怎么确认它在、哪些地方明知没防。

判据分三种，写清楚免得混淆：**代码**指能在指定坐标读到；**用例**指有自动化测试断言；**实测**指在某次运行里看到过回显。三种都没有的项，一律记「未做」，不写成「有防护」。

## 一、注入

| 项 | 现状 | 判据 |
|---|---|---|
| SQL 拼接 | 4 个 Mapper XML，45 处 `#{}`，**0 处 `${}`** | 代码：`src/main/resources/mapper/**/*.xml` |
| 模糊匹配 | `LIKE CONCAT('%', #{c.keyword}, '%')`，关键字作为绑定参数传入 | 代码：`TaskMapper.xml:28-29`、`:47` |
| 查询条件对象 | 用 `<if test="...">` 拼结构、不改值，值一律走占位符 | 代码：`TaskMapper.xml` 全篇 |
| 动态排序 / 表名 | 不接收外部排序字段，排序写死在语句里 | 代码：无 `ORDER BY ${` 出现 |

结论：**没有可注入的字符串拼接面**。这不等于「已验证抗注入」——只是没有这个入口。

## 二、跨站脚本

| 项 | 现状 | 判据 |
|---|---|---|
| 前端渲染 | Vue 3 模板默认转义，全仓 **0 处 `v-html`** | 代码：`grep -rn v-html frontend/src` 无命中 |
| 响应类型 | 接口统一 `application/json`，浏览器不把 JSON 当 HTML 解析 | 代码：`ApiResponse` + `@RestControllerAdvice` |
| CSP | **没有** `Content-Security-Policy` 头；`X-Frame-Options: DENY`、`X-Content-Type-Options: nosniff`、`X-XSS-Protection: 0` 由 Spring Security 默认头给出 | 实测：`curl -D -` 响应头 |
| 富文本输入 | 交付物说明、争议陈述是纯文本字段，没有编辑器组件 | 代码：`frontend/src/components` 无富文本 |

结论：存储型 XSS 的入口只有纯文本字段且前端默认转义；**没有 CSP 兜底**，一旦将来引入 `v-html` 就没有第二道防线。

## 三、跨站请求伪造

这一项是**明知有缺口**，写清楚比写「已防护」重要。

- `SecurityConfig.java:71` 明确 `.csrf(AbstractHttpConfigurer::disable)`，注释给的理由是「演示环境没有浏览器表单」。
- 但前端已经存在（`frontend/src/api/http.ts:57` `withCredentials: true`），会话走 Cookie（`application.yml:48-50`，Redis 会话，24 小时）。
- `server.servlet.session.cookie.*` **一行都没配**（全仓 0 处）。实测登录响应的 Cookie：

  ```
  Set-Cookie: SESSION=***; Path=/; HttpOnly; SameSite=Lax
  ```

  也就是 `HttpOnly` 与 `SameSite=Lax` 由 Spring Session 的默认序列化器写入（不是靠浏览器兜），
  `Secure` 缺席（没有 TLS）。

结论：**部分防护**。`SameSite=Lax` 能挡住跨站表单 POST 与跨站 fetch 带 Cookie 的绝大多数场景，但挡不住同站子域发起的请求（`Lax` 只对跨站生效）；没有 CSRF token，也没有 `Origin`/`Referer` 校验。生产化必须先做的一件：加 token，或至少把来源校验补上。

## 四、认证与会话

| 项 | 现状 | 判据 |
|---|---|---|
| 口令哈希 | BCrypt，`$2A`，cost 10 | 代码：`SecurityConfig.java:31`、`:102` |
| 会话存储 | Redis，超时 24h | 配置：`application.yml:47-50` |
| 默认拒绝 | 白名单外 `anyRequest().authenticated()` | 代码：`SecurityConfig.java:81-83` |
| 放行清单 | 仅 6 条：`/api/ping/**`、注册、登录、`/actuator/health`、`/actuator/info`、`/error` | 代码：`SecurityConfig.java:40-50` |
| 登录限流 | IP 30 次/分钟、账号 10 次/分钟 | 代码：`LoginService.java:48-50`、`:96-97` |
| 失败锁定 | 5 次失败锁 15 分钟 | 代码：`LoginService.java:53-54`、`:165`；实测：重复失败后 `POST /api/identity/login` 返回 **423** |
| 异常提示 | 账号不存在与口令错误返回同一句「账号或口令不正确」 | 实测：`{"code":"UNAUTHENTICATED","message":"账号或口令不正确"}` |

结论：口令存储与暴力破解防护是有的，限流与锁定都有密码学之外的兜底（锁定状态在 Redis，重启不清零）。

## 五、越权

| 项 | 现状 | 判据 |
|---|---|---|
| 水平越权 | 草稿/非当事人访问详情返回 **404**，不返回 403，不暴露存在性 | 代码：`TaskQueryService.java:126`、`:132` |
| 管理端 | 会话登录时按当前身份生成 `ROLE_xxx`（`SessionAuthenticator.java:43`），脱敏放行只认 `ROLE_ADMIN`（`DesensitizeSerializer.java:80-86`）；接口不依赖前端隐藏按钮 | 代码：同左 |
| 脱敏放行 | 只有持有 `ROLE_ADMIN` 才跳脱敏，未认证一律按普通用户 | 代码：同上 `:60`、`:79` |
| 自动化覆盖 | Web 层契约测试覆盖「劳动者访问管理端 → 403」 | 用例：`@WebMvcTest` 系列 |

结论：**接口层靠默认拒绝 + 业务层 404，没有集中式策略引擎**。这种写法的风险是「新增接口忘了判当事人」——目前靠评审，没有机制强制。

## 六、敏感数据

- 日志脱敏认 7 个键名（`cardNo` / `card_no` / `bankCard` / `bank_card` / `acctNo` / `acct_no` / `card`），带键名的分组卡号会打码；**不带键名裸打印的卡号不会被打码**，靠约定拦住。雪花 ID 与订单号保持原样，便于对库。
- 响应体脱敏与日志脱敏是两套：前者按 `ROLE_ADMIN` 放行，后者无条件打码。
- 口令、会话 ID 不进日志；`SecurityLog` 只记动作、主体、结果。

## 七、传输与部署

- **没有 TLS**：`docker-compose.prod.yml` 里应用直接监听 8080，没有反向代理与证书。`Secure` Cookie 因此无从谈起。
- 中间件不映射宿主端口（`PortBindings={}`），只在 compose 网络内可见。
- 容器以 `USER app`（`Dockerfile:30`，uid 1001）非 root 运行。
- 管理端口与业务端口共用，没有单独的 admin 面。
- 实际响应头（实测 `curl -D - http://.../api/ping`）：`X-Content-Type-Options: nosniff`、`X-Frame-Options: DENY`、`X-XSS-Protection: 0`、`Cache-Control: no-cache, no-store`，另有自加的 `X-Trace-Id`。缺 `Content-Security-Policy` 与 `Strict-Transport-Security`。

## 八、没有做的

按「会被问到」的顺序排：

1. **依赖漏洞扫描**：没有跑 `mvn dependency-check` 或 Dependabot 告警，Spring Boot 3.5.16 / MyBatis-Plus 3.5.18 的 CVE 情况未核。
2. **CSP 与 HSTS**：`Content-Security-Policy` 与 `Strict-Transport-Security` 都没有（后者要先有 TLS）。其余安全头是 Spring Security 的默认值，不是显式配置的。
3. **CSRF token**：见第三节。
4. **越权的系统化用例**：只有抽样（劳动者访问管理端），没有「每个带 `{id}` 的接口 × 三个身份 × 两种归属」的矩阵。
5. **文件上传**：没有上传入口（交付物只存元数据与外部地址），所以上传类漏洞不适用；反过来也意味着**没有做过上传校验**，将来加就得从头做。
6. **渗透测试**：没有第三方报告，这份清单自己也不构成渗透。

## 九、复现方式

```bash
# 注入面
grep -rho '\${' $(find src/main/resources/mapper -name '*.xml') | wc -l   # 期望 0
grep -rho '#{'  $(find src/main/resources/mapper -name '*.xml') | wc -l   # 期望 45

# 前端注入面
grep -rn 'v-html' frontend/src | wc -l                                    # 期望 0

# CSRF 与 Cookie
grep -n 'csrf' src/main/java/com/escrow/platform/common/security/SecurityConfig.java
grep -rn 'servlet.session.cookie' src/main/resources/*.yml                # 期望无输出

# 限流与锁定
grep -n 'IP_LIMIT\|ACCOUNT_LIMIT\|MAX_FAILURES\|LOCK_TTL' \
  src/main/java/com/escrow/platform/identity/application/LoginService.java
```
