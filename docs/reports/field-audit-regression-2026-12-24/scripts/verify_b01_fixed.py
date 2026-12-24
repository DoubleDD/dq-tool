#!/usr/bin/env python3
"""B-01 修复后的真实 HTTP 复测：PAUSED 任务再次 start 必须 409，resume 仍可恢复。"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import run_api_regression as R  # noqa: E402


def main():
    out = {"at": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "checks": []}

    def check(name, ok, detail=""):
        out["checks"].append({"name": name, "ok": bool(ok), "detail": str(detail)[:500]})
        print(("PASS " if ok else "FAIL ") + name + ("" if ok else " :: " + str(detail)[:300]), flush=True)

    r = R.api("POST", "/api/field-audits/manual", {
        "name": "字段规范检查回归-B01修复复测", "profileId": 1, "scope": "TABLE",
        "tables": [{"datasourceId": 83, "db": None, "schema": "reservoir_vendor", "table": "t_reservoir_info"}],
    })
    check("创建临时手动任务（t_reservoir_info，21 列）", r.status == 200, f"{r.status} {r.text[:200]}")
    jid = r.json()["job"]["id"]
    out["jobId"] = jid
    try:
        r = R.api("POST", f"/api/field-audits/{jid}/start")
        check("start → RUNNING", r.status == 200 and r.json().get("status") == "RUNNING", f"{r.status} {r.text[:200]}")

        r = R.api("POST", f"/api/field-audits/{jid}/pause")
        check("pause → 200 PAUSED", r.status == 200 and R.detail(jid)["job"]["status"] == "PAUSED",
              f"{r.status} {r.text[:200]}")

        r = R.api("POST", f"/api/field-audits/{jid}/start")
        check("PAUSED 再 start → 409 且消息含「不可启动」",
              r.status == 409 and "不可启动" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
        d = R.detail(jid)["job"]
        check("被拒后任务仍为 PAUSED", d["status"] == "PAUSED", d["status"])
        active = R.api("GET", "/api/field-audits/active").json()
        check("active 列表中任务仍为 PAUSED", any(a["id"] == jid and a["status"] == "PAUSED" for a in active),
              str(active)[:300])
        time.sleep(1.0)
        check("1s 后仍保持 PAUSED（未偷偷启动）", R.detail(jid)["job"]["status"] == "PAUSED", R.detail(jid)["job"]["status"])

        r = R.api("POST", f"/api/field-audits/{jid}/resume")
        check("resume → 200 且 RUNNING", r.status == 200 and R.detail(jid)["job"]["status"] == "RUNNING",
              f"{r.status} {r.text[:200]}")
        d = R.wait_done(jid, timeout=600, label="b01fix")
        check("恢复后任务最终 DONE 且有字段结果", d is not None and d["job"]["status"] == "DONE"
              and d["job"]["totalFields"] > 0,
              d and f"{d['job']['status']} fields={d['job'].get('totalFields')} err={d['job'].get('errorMessage')}")
        out["final"] = {k: (d or {}).get("job", {}).get(k) for k in
                        ["id", "status", "totalTables", "doneTables", "totalFields", "catInaccurateCount"]}
    finally:
        r = R.api("POST", "/api/field-audits-delete", {"ids": [jid]})
        print("cleanup job", jid, r.status, r.text[:120], flush=True)

    (R.EVID / "b01-fix-verification.json").write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print("failed:", sum(1 for c in out["checks"] if not c["ok"]), flush=True)


if __name__ == "__main__":
    main()
