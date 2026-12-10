#!/usr/bin/env python3
"""把 k6 --out json 的逐请求点按档位切窗，算出每档的计数、错误率与分位。

为什么不用 k6 自带的 summary：summary 是全程聚合，七档混成一个均值，
拐点会被抹平。分档只能靠时间窗切。

窗口口径（与脚本里的 stages 一一对应）：
    第 i 档从 t0 + i*70 秒开始，持续 60 秒；其中前 5 秒是爬坡，不计。
    所以取 [t0 + i*70 + 5, t0 + i*70 + 60)。

用法：
    python summarize.py result.json 1,8,16,24,32,48,64
"""

import json
import sys
from datetime import datetime

TIER_SECONDS = 60
GAP_SECONDS = 10
RAMP_SECONDS = 5


def parse_ts(text):
    # k6 输出的时间形如 2026-12-10T17:34:02.322123+08:00
    return datetime.fromisoformat(text.replace("Z", "+00:00")).timestamp()


def load_points(path):
    durations = []   # (ts, ms)
    failures = []    # (ts, 0/1)
    t0 = None
    with open(path, "r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            if row.get("type") != "Point":
                continue
            metric = row.get("metric")
            data = row.get("data", {})
            ts = parse_ts(data["time"])
            if t0 is None:
                t0 = ts
            if metric == "http_req_duration":
                durations.append((ts, float(data["value"])))
            elif metric == "http_reqs":
                failures.append((ts, 0))
    return durations, t0


def percentile(sorted_vals, q):
    if not sorted_vals:
        return 0.0
    idx = min(len(sorted_vals) - 1, int(len(sorted_vals) * q))
    return sorted_vals[idx]


def main():
    path = sys.argv[1]
    tiers = [int(x) for x in sys.argv[2].split(",")]
    durations, t0 = load_points(path)
    if t0 is None or not durations:
        print("没有读到任何 http_req_duration 点")
        return

    print(f"{'档位':>4} {'样本':>7} {'吞吐rps':>9} {'平均ms':>8} {'P50':>8} {'P95':>8} {'P99':>8} {'max':>8}")
    for i, vu in enumerate(tiers):
        start = t0 + i * (TIER_SECONDS + GAP_SECONDS) + RAMP_SECONDS
        end = start + (TIER_SECONDS - RAMP_SECONDS)
        vals = [ms for ts, ms in durations if start <= ts < end]
        vals.sort()
        if not vals:
            print(f"{vu:>4} {'-':>7} 该窗无数据")
            continue
        span = end - start
        print(f"{vu:>4} {len(vals):>7} {len(vals)/span:>9.1f} "
              f"{sum(vals)/len(vals):>8.1f} {percentile(vals,0.5):>8.1f} "
              f"{percentile(vals,0.95):>8.1f} {percentile(vals,0.99):>8.1f} {vals[-1]:>8.1f}")


if __name__ == "__main__":
    main()
