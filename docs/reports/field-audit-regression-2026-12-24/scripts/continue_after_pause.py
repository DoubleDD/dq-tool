#!/usr/bin/env python3
"""接续 run_api_regression.py 在 E05/E07/E08 中断后的回归。

背景：在 PAUSED 状态调用 start 返回 200（发现 B-01），触发了重复 worker，导致原定
pause→resume 场景被打断。主任务最终仍到 DONE 且统计自洽；本脚本：
  1. 对主任务做 DONE 后的统计自洽校验（E10~E22）；
  2. 用 default_job 单独补一条干净的 pause → resume 验证（E30~E36）；
  3. 继续执行 phase6 ~ phase12（筛选/导出/分类复核/字段复核/规则中心/手动选表/白名单/收尾）。
"""
from __future__ import annotations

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


def post_main_done_checks():
    jid = R.CTX["main_job"]
    d = R.detail(jid)
    j = d["job"]
    R.hard("E10", "被 PAUSED→start 误操作打断后，主任务最终到达 DONE",
           j["status"] == "DONE", f"{j['status']} err={j.get('errorMessage')}")
    R.hard("E11", "分类复核结果：准 1 / 不准 1 / 异常 0",
           j["catAccurateCount"] == 1 and j["catInaccurateCount"] == 1 and j["catErrorCount"] == 0,
           json.dumps({k: j[k] for k in ["catAccurateCount", "catInaccurateCount", "catErrorCount"]}))
    full_now = R.field_page(jid, size=500)["items"]
    comp_now = sum(1 for i in full_now if i["complianceStatus"] == "COMPLIANT")
    R.hard("E12", f"字段统计自洽：16 字段、{comp_now} 规范、{j['warnFields']} 建议、0 必改、0 豁免",
           j["totalFields"] == 16 and comp_now == j["compliantFields"] and j["errorFields"] == 0
           and j["exemptFields"] == 0 and j["compliantFields"] + j["warnFields"] == 16,
           json.dumps(j)[:500])
    exp_base = round((16 - j["errorFields"]) * 1000.0 / (16 - j["exemptFields"])) / 10.0
    exp_full = round(j["compliantFields"] * 1000.0 / (16 - j["exemptFields"])) / 10.0
    R.hard("E13", "合规率按当前统计口径计算一致",
           abs(j["baselineComplianceRate"] - exp_base) < 0.05 and abs(j["fullComplianceRate"] - exp_full) < 0.05,
           f"{j['baselineComplianceRate']}/{j['fullComplianceRate']} vs {exp_base}/{exp_full}")
    R.hard("E14", "分类准确率 50.0%", abs(j["categoryAccuracyRate"] - 50.0) < 0.05, str(j["categoryAccuracyRate"]))
    R.hard("E15", "全部表完成 doneTables=2、stage=全部审查完成",
           j["doneTables"] == 2 and j["stage"] == "全部审查完成", f"{j['doneTables']} {j['stage']}")

    tabs = R.api("GET", f"/api/field-audits/{jid}/tables").json()
    base = next(t for t in tabs if t["tableEnName"] == "reservoir_base_info")
    vend = next(t for t in tabs if t["tableEnName"] == "t_reservoir_info")
    R.hard("E16", "reservoir_base_info：ACCURATE + naming DONE + 16 字段",
           base["categoryResult"] == "ACCURATE" and base["namingStatus"] == "DONE"
           and base["fieldTotal"] == 16 and base["fieldCompliant"] == comp_now
           and base["fieldWarn"] == j["warnFields"], json.dumps(base)[:500])
    R.hard("E17", "t_reservoir_info：INACCURATE + SKIPPED_CAT + 0 字段 + 建议分类 A",
           vend["categoryResult"] == "INACCURATE" and vend["namingStatus"] == "SKIPPED_CAT"
           and vend["fieldTotal"] == 0 and vend["suggestedCategory"] == "A"
           and (vend.get("categoryReason") or "").strip() != "",
           json.dumps(vend)[:500])
    R.hard("E18", "ruleTopStats 非空（规则命中 Top）", len(d.get("ruleTopStats") or []) > 0,
           str(d.get("ruleTopStats"))[:200])
    R.soft("E19", "startedAt 与 finishedAt 均非空",
           bool(j.get("startedAt")) and bool(j.get("finishedAt")),
           f"{j.get('startedAt')} {j.get('finishedAt')}")

    rr = R.api("POST", f"/api/field-audits/{jid}/pause")
    R.soft("E21", "DONE 后 pause → 409", rr.status == 409, f"{rr.status} {rr.text[:200]}")
    rr = R.api("GET", "/api/field-audits/active")
    R.soft("E22", "DONE 后 active 列表不再包含该任务",
           rr.status == 200 and all(a["id"] != jid for a in rr.json()), str(rr.text[:200]))


def phase5b_default_pause_resume():
    """在 default_job 上补一条干净的 pause → resume 正常路径（不调用 PAUSED 下的 start）。"""
    jid = R.CTX["default_job"]
    d = R.detail(jid)
    R.hard("E30", "default_job 就绪（READY）可启动", d["job"]["status"] == "READY",
           str(d["job"].get("status")))
    r = R.api("POST", f"/api/field-audits/{jid}/start")
    R.hard("E31", "default_job start → RUNNING",
           r.status == 200 and r.json().get("status") == "RUNNING", f"{r.status} {r.text[:200]}")
    r = R.api("POST", f"/api/field-audits/{jid}/pause")
    R.hard("E32", "立即 pause → 200，状态 PAUSED",
           r.status == 200 and R.detail(jid)["job"]["status"] == "PAUSED", f"{r.status} {r.text[:200]}")
    time.sleep(1.0)
    R.soft("E33", "暂停后保持 PAUSED", R.detail(jid)["job"]["status"] == "PAUSED", "")
    r = R.api("POST", f"/api/field-audits/{jid}/resume")
    R.hard("E34", "resume → 200 且回到 RUNNING（正常恢复路径）",
           r.status == 200 and R.detail(jid)["job"]["status"] == "RUNNING", f"{r.status} {r.text[:200]}")
    d = R.wait_done(jid, timeout=600, label="default")
    R.hard("E35", "default_job 暂停恢复后最终 DONE",
           d and d["job"]["status"] == "DONE", d and f"{d['job']['status']} err={d['job'].get('errorMessage')}")
    j = d["job"]
    R.soft("E36", "default_job DONE 结果：doneTables=2、无分类异常、有字段结果",
           j["doneTables"] == 2 and j["catErrorCount"] == 0 and j["totalFields"] > 0,
           json.dumps({k: j[k] for k in ["doneTables", "catErrorCount", "totalFields", "catAccurateCount", "catInaccurateCount"]}))

    # 按最新规则重评（不传 profileId → 用任务原方案）
    before = d
    r = R.api("POST", f"/api/field-audits/{jid}/reevaluate", timeout=180)
    R.hard("E37", "reevaluate 200 且 DONE", r.status == 200 and r.json()["job"]["status"] == "DONE",
           f"{r.status} {r.text[:200]}")
    after = R.detail(jid)
    R.soft("E38", "重评后字段快照数不变（不重新连库）",
           after["job"]["totalFields"] == before["job"]["totalFields"],
           f"{before['job']['totalFields']}→{after['job']['totalFields']}")
    fv = R.field_page(jid, size=500)["items"]
    leftovers = [i for i in fv if i.get("detectSource") in ("AI", "RULE_AI")]
    R.soft("E39", "重评走纯确定性规则：不再保留 AI 检测来源",
           len(leftovers) == 0, str(len(leftovers)))
    # 重评后已完成，不重复恢复默认状态（主任务不受影响）
    R.CTX["default_reevaluated"] = True
    R.save_state()


def main():
    try:
        post_main_done_checks()
        phase5b_default_pause_resume()
        R.phase6_queries()
        R.phase7_exports()
        R.phase8_category_review()
        R.phase9_field_review()
        R.phase10_profiles()
        R.phase11_manual_whitelist_reevaluate()
        R.phase12_final()
    except SystemExit as e:
        print("ABORT:", e, flush=True)
    except Exception:
        import traceback
        traceback.print_exc()
        R.rec("X99", "接续回归脚本异常中断", False, traceback.format_exc()[-1000:])
    finally:
        R.save_result()
        print("\n===== SUMMARY =====", flush=True)
        print(f"total={len(R.CASES)} passed={sum(1 for c in R.CASES if c['ok'])} failed={R.FAILS}", flush=True)
        for c in R.CASES:
            if not c["ok"]:
                print("FAILED:", c["id"], c["title"], "::", c["detail"][:300], flush=True)


if __name__ == "__main__":
    main()
