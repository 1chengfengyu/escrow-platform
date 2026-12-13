# 浏览器验收（三条主流程）

这里只有三条用例，选的标准是**不需要预置业务数据**：换一台机器、连一个空库也能跑完。
覆盖的是路由守卫、失败提示、注册落库三件事，不是完整回归。

## 怎么跑

需要两样东西同时在线：

1. 后端能访问（默认 `http://localhost:8080`，可用 `E2E_BASE_URL` 覆盖）
2. 前端服务在跑（`npm run dev`，5173；`vite.config.ts` 把 `/api` 与 `/actuator` 反代到后端）

```bash
npm ci
npm run e2e:install      # 只在第一次需要：下载 Chromium
npm run e2e
```

如果后端在别的机器上，先做端口转发再跑：

```bash
ssh -N -L 8080:127.0.0.1:8080 <user>@<host>
```

## 两种前端形态都跑过

| 形态 | 命令 | 结果 |
|---|---|---|
| dev（vite 5173） | `npm run dev` + `npm run e2e` | 3 passed (4.9s) |
| preview（生产构建 4173） | `npm run build && npm run preview` + `E2E_BASE_URL=http://localhost:4173 npm run e2e` | 3 passed (4.7s) |

dev 与 preview 的路由/代理是两套配置（`server.proxy` 与 `preview.proxy`），所以两种都要过一遍，
不能只验 dev。

## 三条用例分别钉什么

| 用例 | 判据 |
|---|---|
| 访客访问 `/worker` | 跳 `/login` 且 `redirect=/worker`，登录页的账号输入框可见 |
| 登录失败 | `.notice__title` 文案是「账号或口令不正确」，错误码是 `UNAUTHENTICATED`（不区分「账号不存在」与「口令错」） |
| 注册劳动者 | 提交后出现「手机号 …。请用该账号登录。」与「去登录」链接 |

第三条每轮用随机手机号，避免重复注册；第二条同理，避免 5 次失败把账号锁 15 分钟。

## 为什么不进 CI

跑这三条要先起前端 dev server、再连一个真实后端（要 MySQL + Redis + Flyway 迁移完成），
CI 里等于把 `integration` job 的全部前置再来一遍，还要多下 ~150 MB 浏览器。
现在的分工是：CI 保证接口与契约（`test` + `integration` 两个 job），浏览器层留在本地验收。

真要进 CI，做法是把这三条塞进 `integration` job 的尾部，用 `npx vite preview` 起 4173、
`--reporter=line` 跑，代价是那个 job 再延长约 1 分钟。
