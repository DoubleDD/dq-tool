#!/usr/bin/env python3
"""补充回归：全局白名单路径 + 活跃任务列表（RUNNING/PAUSED 状态）干净路径。

上一次主流程在 PAUSED 状态被 start 误操作（发现 B-01），E07 的 active 断言未能在
干净场景验证。这里用一条全新的手动任务（AI 全表精扫，耗时约十几秒），正常走
start → pause → active → resume → DONE，并在该任务上补测「全局白名单」。
"""
from __future__ import annotations

import copy
import json
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import run_api_regression as R  # noqa: E402

R.CASES[:] = json.loads(R.RESULT_FILE.read_text(encoding="utf-8"))["cases"]
R.FAILS = sum(1 for c in R.CASES if not c["ok"])
R.CTX.update(json.loads(R.STATE_FILE.read_text(encoding="utf-8")))


def main():
    try:
        base_cfg = R.api("GET", "/api/field-audit-profiles/1").json()["profile"]["config"]
        cfg = copy.deepcopy(base_cfg)
        r = R.api("POST", "/api/field-audit-profiles",
                  {"name": "回归-活跃任务与全局白名单-1224", "description": "补充回归", "config": cfg})
        R.hard("M01", "创建补充回归方案成功", r.status == 200 and r.json()["profile"]["id"] > 1,
               f"{r.status} {r.text[:200]}")
        pid = r.json()["profile"]["id"]

        r = R.api("POST", "/api/field-audits/manual", {
            "name": "字段规范检查回归-活跃任务与全局白名单", "profileId": pid, "scope": "TABLE",
            "tables": [{"datasourceId": 83, "db": None, "schema": "reservoir_vendor", "table": "t_reservoir_info"}],
        })
        R.hard("M02", "手动选表创建 t_reservoir_info 任务成功（21 列）",
               r.status == 200 and r.json()["job"]["totalTables"] == 1, f"{r.status} {r.text[:300]}")
        jid = r.json()["job"]["id"]

        r = R.api("POST", f"/api/field-audits/{jid}/start")
        R.hard("M03", "start → RUNNING", r.status == 200 and r.json().get("status") == "RUNNING",
               f"{r.status} {r.text[:200]}")
        r = R.api("POST", f"/api/field-audits/{jid}/pause")
        R.hard("M04", "pause → 200 PAUSED", r.status == 200 and R.detail(jid)["job"]["status"] == "PAUSED",
               f"{r.status} {r.text[:200]}")
        active = R.api("GET", "/api/field-audits/active").json()
        R.hard("M05", "active 列表包含 PAUSED 任务（id/status 正确）",
               any(a["id"] == jid and a["status"] == "PAUSED" for a in active), str(active)[:400])
        time.sleep(1.0)
        R.soft("M06", "1s 后仍为 PAUSED", R.detail(jid)["job"]["status"] == "PAUSED", "")
        r = R.api("POST", f"/api/field-audits/{jid}/resume")
        R.hard("M07", "resume → RUNNING", r.status == 200 and R.detail(jid)["job"]["status"] == "RUNNING",
               f"{r.status} {r.text[:200]}")
        active = R.api("GET", "/api/field-audits/active").json()
        R.soft("M08", "active 列表包含 RUNNING 任务", any(a["id"] == jid and a["status"] == "RUNNING" for a in active), str(active)[:200])
        d = R.wait_done(jid, timeout=600, label="extra")
        R.hard("M09", "任务 DONE", d and d["job"]["status"] == "DONE",
               d and f"{d['job']['status']} err={d['job'].get('errorMessage')}")
        active = R.api("GET", "/api/field-audits/active").json()
        R.soft("M10", "DONE 后 active 不再包含任务", all(a["id"] != jid for a in active), str(active)[:200])

        fv = R.field_page(jid, size=500)
        R.hard("M11", "手动任务 t_reservoir_info 21 字段", fv["total"] == 21, str(fv["total"]))
        wf = next((i for i in fv["items"] if i["severity"] in ("WARN", "ERROR")), None)
        R.hard("M12", "存在可供豁免的非合规字段", wf is not None, str([(i["columnName"], i["severity"]) for i in fv["items"]])[:400])
        before = R.detail(jid)["job"]
        r = R.api("PUT", f"/api/field-audits/{jid}/fields/{wf['id']}/review",
                  {"reviewStatus": "EXEMPTED", "remark": "补充回归：豁免并沉淀全局白名单",
                   "addToWhitelist": True, "whitelistGlobal": True})
        R.hard("M13", "全局白名单豁免成功", r.status == 200 and r.json().get("complianceStatus") == "EXEMPT",
               f"{r.status} {r.text[:200]}")
        pd = R.api("GET", f"/api/field-audit-profiles/{pid}").json()
        gl = pd["profile"]["config"]["dicts"]["whitelistedFields"]
        R.hard("M14", "字段名写入方案 dicts.whitelistedFields（小写）",
               wf["columnName"].lower() in [x.lower() for x in gl], str(gl)[:300])
        after = R.detail(jid)["job"]
        R.soft("M15", "全局豁免后 exemptFields +1", after["exemptFields"] == before["exemptFields"] + 1,
               f"{before['exemptFields']}→{after['exemptFields']}")

        r = R.api("POST", f"/api/field-audits/{jid}/reevaluate?profileId={pid}", timeout=120)
        R.hard("M16", "按该方案重评 200 DONE", r.status == 200 and r.json()["job"]["status"] == "DONE",
               f"{r.status} {r.text[:200]}")
        fv2 = R.field_page(jid, size=500)
        wname = wf["columnName"].lower()
        wf2 = next((i for i in fv2["items"] if i["columnName"].lower() == wname), None)
        R.soft("M17", "重评后全局白名单字段自动豁免（无 AI 字段来源）",
               wf2 is not None and wf2["complianceStatus"] == "EXEMPT"
               and all(i["detectSource"] not in ("AI", "RULE_AI") for i in fv2["items"]),
               str(wf2)[:300] if wf2 else "missing")

        # 清理
        rr = R.api("POST", "/api/field-audits-delete", {"ids": [jid]})
        R.soft("M18", "删除补充回归任务", rr.status == 200 and rr.json().get("deleted") == [jid], f"{rr.status} {rr.text[:200]}")
        rr = R.api("DELETE", f"/api/field-audit-profiles/{pid}")
        R.soft("M19", "删除补充回归方案", rr.status == 200, f"{rr.status} {rr.text[:200]}")
        r = R.api("GET", "/api/field-audit-profiles")
        R.soft("M20", "无残留 回归- 方案", all(not p["name"].startswith("回归-") for p in r.json()), "")
    except SystemExit as e:
        print("ABORT:", e, flush=True)
    except Exception:
        import traceback
        traceback.print_exc()
        R.rec("X98", "补充回归异常中断", False, traceback.format_exc()[-1000:])
    finally:
        R.save_result()
        print("\n===== SUMMARY =====", flush=True)
        print(f"total={len(R.CASES)} passed={sum(1 for c in R.CASES if c['ok'])} failed={R.FAILS}", flush=True)
        for c in R.CASES:
            if not c["ok"]:
                print("FAILED:", c["id"], c["title"], "::", c["detail"][:200], flush=True)


if __name__ == "__main__":
    main()
