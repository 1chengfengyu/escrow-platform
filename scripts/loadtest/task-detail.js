// ============================================================================
// 阶梯加压脚本 · 任务详情 GET /api/tasks/{id}
//
// 【这是找拐点用的，不是报 QPS 用的。】
//   - 目标是看「哪一档开始撑不住」：错误率抬头、p95/p99 拐上去、连接池开始排队。
//     单看 k6 summary 里的平均 QPS 会把 1 VU 与 64 VU 摊进同一个均值，拐点被抹平。
//   - k6 的 summary 是全程聚合，七档混在一起，看不出分档差异。真实每档数字用
//     `--out json` 导出后按时间窗切分（时间窗口径见文件末尾注释）。
//   - thresholds 只做兜底红线（防止跑完才发现全程都在错），判定的是全程聚合值，
//     不用它判拐点——聚合阈值过了，不代表没有某一档已经崩了。
//
// 阶梯：1 / 8 / 16 / 24 / 32 / 48 / 64，每档 60 秒（5 秒爬坡 + 55 秒保持），
//       档间降到 0 并静置 10 秒，让上一档在连接池上的排队排空，
//       否则上一档的残留等待会算进下一档的延迟。
//
// 会话：20 个账号各登录一次，VU 按编号取模分配。第一版是所有 VU 共用一个 Cookie，
//       等于 64 个并发打同一个 Redis 键，量到的是单键热点而不是系统容量。
//       登录集中放在 setup，避免 N 个 VU 同时登录把按 IP 的限流打满（429）。
//
// 账号：本地压测库的演示账号，来自 scripts/seed-benchmark.sql（口令统一 bench123）。
//       只在本机压测库上有效，不是任何真实环境的凭证。
// ============================================================================

import http from 'k6/http';
import { check } from 'k6';

// ---- 压测库演示账号：199000000001 ~ 199000000012，口令统一 bench123 ----------
// 取 12 个而不是 20 个：登录接口按客户端 IP 限 30 次/分钟（LoginService:48），
// setup 里串行登录会吃掉这份配额，留 18 次余量给复跑和手工排查。
// 12 个会话对 64 个 VU 意味着每个会话约 5 个 VU 共用，已经足以把单键热点摊开。
const ACCOUNT_PREFIX = '1990000000';
const ACCOUNT_COUNT = 12;
const PASSWORD = 'bench123';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:8080';

// 压测数据固定 ID 段：930000000000000000 + n，n = 1..1000（1000 个已发布任务）。
// 不用 Number 拼接：这些 ID 是 18 位雪花号，超过 2^53，Number 会丢精度，
// 拼出来的 ID 落到库里查不到，会变成「全是 404」的假失败。
const TASK_ID_PREFIX = '93000000000000'; // 14 位，后接 4 位序号
const TASK_ID_COUNT = 1000;

function taskIdOf(n) {
  return TASK_ID_PREFIX + String(n).padStart(4, '0');
}

function accountOf(i) {
  return ACCOUNT_PREFIX + String(i).padStart(2, '0');
}

export const options = {
  // 单场景 ramping-vus 跑七档；降档用 target:0 的 10 秒段实现档间静置。
  // 16 与 32 之间插了 24，32 与 64 之间插了 48：上一轮的拐点落在这两段里被跨过去了。
  scenarios: {
    ladder: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { target: 1, duration: '5s' }, { target: 1, duration: '55s' },
        { target: 0, duration: '10s' },
        { target: 8, duration: '5s' }, { target: 8, duration: '55s' },
        { target: 0, duration: '10s' },
        { target: 16, duration: '5s' }, { target: 16, duration: '55s' },
        { target: 0, duration: '10s' },
        { target: 24, duration: '5s' }, { target: 24, duration: '55s' },
        { target: 0, duration: '10s' },
        { target: 32, duration: '5s' }, { target: 32, duration: '55s' },
        { target: 0, duration: '10s' },
        { target: 48, duration: '5s' }, { target: 48, duration: '55s' },
        { target: 0, duration: '10s' },
        { target: 64, duration: '5s' }, { target: 64, duration: '55s' },
        { target: 0, duration: '10s' },
      ],
      gracefulRampDown: '5s',
    },
  },
  // 兜底红线，不是判据。数值取「明显异常」的量级，避免阈值本身变成结论。
  thresholds: {
    http_req_failed: ['rate<0.05'],
    http_req_duration: ['p(95)<1000', 'p(99)<3000'],
  },
  // 响应体不参与计算，丢掉省内存；本脚本只看状态码与耗时。
  discardResponseBodies: true,
  summaryTrendStats: ['min', 'avg', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

/**
 * 登录 20 个账号，返回 Cookie 列表与验证用的任务 ID。
 *
 * <p>放在 setup 而不是每个 VU 里登录：登录接口按客户端 IP 限流，所有 VU 都从同一台机器
 * 打过来，N 个 VU 各自登录会先把限流打满（429），压测就变成了压登录闸门。</p>
 *
 * @returns {{cookies: string[], taskId: string}} 会话 Cookie 头数组与探测用的任务 ID
 */
export function setup() {
  const cookies = [];

  for (let i = 1; i <= ACCOUNT_COUNT; i++) {
    const jar = http.cookieJar();
    const res = http.post(
      `${BASE_URL}/api/identity/login`,
      JSON.stringify({ account: accountOf(i), password: PASSWORD }),
      {
        headers: { 'Content-Type': 'application/json' },
        // 每次登录换一个空 jar：k6 默认在 setup 内共用一个 jar，第二次登录会把第一次的
        // 会话一起带上，服务端认出已有会话就不再下发新 Cookie——「20 个账号各一个会话」
        // 会退化成「一个会话」，而且表现为 200 但没有 Cookie。
        jar,
        tags: { name: 'setup-login' },
      },
    );
    if (res.status !== 200) {
      throw new Error(`第 ${i} 个账号登录失败：status=${res.status} body=${String(res.body).slice(0, 200)}`);
    }
    // 从 jar 里取，不用 res.cookies：指定了自定义 jar 之后，Set-Cookie 落在 jar 上。
    const stored = jar.cookiesForURL(BASE_URL) || {};
    const parts = [];
    Object.keys(stored).forEach((name) => {
      stored[name].forEach((c) => parts.push(`${name}=${c}`));
    });
    if (parts.length === 0) {
      throw new Error(`第 ${i} 个账号登录返回 200 但没有下发 Cookie，无法维持会话`);
    }
    cookies.push(parts.join('; '));
  }

  // 前置自检：确认会话可用、任务 ID 段对得上。不做这步，压测可能全程在打 401/404，
  // 而分档数据看起来「很稳定」。
  const probeId = taskIdOf(1);
  const probe = http.get(`${BASE_URL}/api/tasks/${probeId}`, {
    headers: { Cookie: cookies[0] },
    tags: { name: 'setup-probe' },
  });
  if (probe.status !== 200) {
    throw new Error(`前置探测失败：GET /api/tasks/${probeId} -> ${probe.status}`);
  }

  return { cookies, taskId: probeId };
}

export default function (data) {
  // 按 VU 编号取模分配会话：同一个 VU 全程用同一个账号，跨 VU 分散到 20 个键。
  const idx = (__VU - 1) % data.cookies.length;
  const n = 1 + Math.floor(Math.random() * TASK_ID_COUNT);
  const res = http.get(`${BASE_URL}/api/tasks/${taskIdOf(n)}`, {
    headers: { Cookie: data.cookies[idx] },
    tags: { name: 'task-detail' },
  });

  // check 只统计成功/失败计数，不改请求行为；真正的错误率看 http_req_failed。
  check(res, { status: (r) => r.status === 200 });
}

// ---------------------------------------------------------------------------
// 每档数字怎么取（summary 只给全程聚合，必须切时间窗）：
//
//   k6 run --out json=result.json scripts/loadtest/task-detail.js
//
// 时间窗口径：第 i 档（i 从 0 起）从 t0 + i*70s 开始，持续 60s；
// 之后的 10s 是档间静置，不计入任何一档。
// 取保持窗 [t0 + i*70 + 5, t0 + i*70 + 60) 可排除 5 秒爬坡。
// t0 以 result.json 首个 http_reqs point 为准。
// ---------------------------------------------------------------------------
