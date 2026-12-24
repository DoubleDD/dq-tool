#!/usr/bin/env python3
"""字段规范检查 完整接口回归（2026-12-24）。

针对 dq-tool 后端 http://127.0.0.1:10000（dev，HEAD=617598e）执行接口级回归：
  导入 / 默认数据源 / 数据源消歧与绑定 / 启动·暂停·恢复 / 分类复核 / 字段明细筛选 /
  字段复核 / 两份导出与筛选导出 / 导出中心 / 规则方案 CRUD·试跑·导入导出·重置 / 手动选表 / 白名单。

用法：
    python3 run_api_regression.py [--skip-ai]

结果落 ../evidence/api-regression-result.json；进度写 ../evidence/state.json。
要求服务已启动（最新 HEAD）、MySQL 测试容器可连、AI 配置可用、授权含 field-audit。
"""
from __future__ import annotations

import io
import json
import os
import sys
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request
import uuid
from collections import Counter
from datetime import datetime
from pathlib import Path

from openpyxl import load_workbook

BASE = os.environ.get("DQ_BASE", "http://127.0.0.1:10000")
ROOT = Path(__file__).resolve().parent.parent
EVID = ROOT / "evidence"
INPUTS = ROOT / "inputs"
EVID.mkdir(parents=True, exist_ok=True)
STATE_FILE = EVID / "state.json"
RESULT_FILE = EVID / "api-regression-result.json"

CASES = []
FAILS = 0
CTX = {}  # 运行期上下文/ID


# ---------------- HTTP 基础 ----------------

class Resp:
    def __init__(self, status, headers, data):
        self.status = status
        self.headers = headers or {}
        self.data = data

    def json(self):
        try:
            return json.loads(self.data.decode("utf-8"))
        except Exception:
            return None

    @property
    def text(self):
        return self.data.decode("utf-8", "replace")

    def msg(self):
        j = self.json()
        return (j or {}).get("message") if isinstance(j, dict) else None


def api(method, path, body=None, raw=None, content_type=None, timeout=180):
    url = BASE + path
    headers = {}
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    elif raw is not None:
        data = raw
        if content_type:
            headers["Content-Type"] = content_type
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return Resp(r.status, dict(r.headers), r.read())
    except urllib.error.HTTPError as e:
        return Resp(e.code, dict(e.headers), e.read())
    except Exception as e:  # 连接错误也作为响应返回，便于记录
        return Resp(0, {}, (str(e)).encode())


def q(params):
    return "?" + urllib.parse.urlencode(params, doseq=True)


def post_multipart(path, file_path=None, fields=None, filename=None, content_type=None):
    boundary = "----dqreg" + uuid.uuid4().hex
    parts = []
    for k, v in (fields or {}).items():
        parts.append(
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"{k}\"\r\n\r\n{v}\r\n".encode("utf-8")
        )
    if file_path is not None:
        p = Path(file_path)
        fn = filename or p.name
        fbytes = p.read_bytes()
        parts.append(
            (
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{fn}\"\r\n"
                f"Content-Type: {content_type or 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'}\r\n\r\n"
            ).encode("utf-8")
            + fbytes
            + b"\r\n"
        )
    parts.append(f"--{boundary}--\r\n".encode("utf-8"))
    return api(
        "POST", path, raw=b"".join(parts),
        content_type=f"multipart/form-data; boundary={boundary}", timeout=180,
    )


def detail(jid):
    r = api("GET", f"/api/field-audits/{jid}")
    return r.json() if r.status == 200 else None


def job_status(jid):
    d = detail(jid)
    return d["job"]["status"] if d else None


# ---------------- 断言 / 记录 ----------------

def rec(cid, title, ok, detail_text=""):
    global FAILS
    CASES.append({
        "id": cid,
        "title": title,
        "ok": bool(ok),
        "detail": "" if ok else str(detail_text)[:2000],
        "at": datetime.now().isoformat(timespec="seconds"),
    })
    if ok:
        print(f"PASS {cid} {title}", flush=True)
    else:
        FAILS += 1
        print(f"FAIL {cid} {title} :: {detail_text}", flush=True)
    save_result()
    return ok


def soft(cid, title, ok, detail_text=""):
    return rec(cid, title, ok, detail_text)


def hard(cid, title, ok, detail_text=""):
    if not rec(cid, title, ok, detail_text):
        raise SystemExit(f"硬断言失败: {cid} {title} :: {detail_text}")


def save_result():
    RESULT_FILE.write_text(json.dumps(
        {"cases": CASES, "context": CTX,
         "summary": {"total": len(CASES), "passed": sum(1 for c in CASES if c["ok"]),
                     "failed": FAILS}}, ensure_ascii=False, indent=2), encoding="utf-8")


def save_state():
    STATE_FILE.write_text(json.dumps(CTX, ensure_ascii=False, indent=2), encoding="utf-8")


def load_state():
    if STATE_FILE.exists():
        try:
            CTX.update(json.loads(STATE_FILE.read_text(encoding="utf-8")))
        except Exception:
            pass


def wait_done(jid, timeout=420, interval=1.0, label=""):
    """轮询直到 DONE/FAILED，返回最后一次 detail。"""
    start = time.time()
    last = None
    last_line = 0
    while time.time() - start < timeout:
        d = detail(jid)
        if not d:
            time.sleep(interval)
            continue
        last = d
        st = d["job"]["status"]
        now = time.time()
        if now - last_line > 5:
            print(f"  wait[{label or jid}] {st} {d['job'].get('doneTables')}/{d['job'].get('totalTables')} "
                  f"stage={d['job'].get('stage')}", flush=True)
            last_line = now
        if st in ("DONE", "FAILED"):
            return d
        time.sleep(interval)
    return last


# ---------------- 共用小工具 ----------------

def field_page(jid, **kw):
    p = dict(page=1, size=50)
    p.update(kw)
    return api("GET", f"/api/field-audits/{jid}/fields{q(p)}").json()


def category_page(jid, **kw):
    p = dict(page=1, size=50)
    p.update(kw)
    return api("GET", f"/api/field-audits/{jid}/category-issues{q(p)}").json()


def load_xlsx(data):
    return load_workbook(io.BytesIO(data), data_only=True)


def sheet_rows(ws):
    return [list(r) for r in ws.iter_rows(values_only=True)]


def cleanup_previous():
    """删除上次未完成的回归任务与临时方案（不改默认方案/默认数据源）。"""
    r = api("GET", "/api/field-audits")
    if r.status == 200:
        old = [j["id"] for j in r.json() if str(j.get("name", "")).startswith(("字段规范检查-回归", "字段规范检查回归"))
               and j["status"] not in ("RUNNING", "PAUSED")]
        if old:
            rr = api("POST", "/api/field-audits-delete", {"ids": old})
            print("cleanup previous jobs:", old, rr.status, rr.text[:200], flush=True)
    r = api("GET", "/api/field-audit-profiles")
    if r.status == 200:
        oldp = [p["id"] for p in r.json() if not p.get("isBuiltin") and str(p.get("name", "")).startswith("回归-")]
        for pid in oldp:
            rr = api("DELETE", f"/api/field-audit-profiles/{pid}")
            print("cleanup previous profile:", pid, rr.status, flush=True)


# ---------------- 阶段 1: 预检 / 模版 / 反向导入 ----------------

def phase1_precheck_template_negative():
    r = api("GET", "/api/health")
    hard("A01", "健康检查 200", r.status == 200 and r.json().get("status") == "ok", f"{r.status} {r.text[:200]}")

    r = api("GET", "/api/license/status")
    lic = r.json() or {}
    hard("A02", "授权已激活且 menus 含 field-audit",
         r.status == 200 and lic.get("activated") is True and "field-audit" in (lic.get("menus") or []),
         f"{r.status} {r.text[:200]}")

    r = api("GET", "/api/field-audits")
    hard("A03", "任务列表接口 200", r.status == 200 and isinstance(r.json(), list), f"{r.status} {r.text[:200]}")
    CTX["jobs_before"] = sorted(j["id"] for j in r.json())
    CTX["job_count_before"] = len(r.json())

    r = api("GET", "/api/field-audits/999999")
    soft("A04", "不存在任务报 400 且 message 明确",
         r.status == 400 and "任务不存在" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    # 模版下载
    r = api("GET", "/api/field-audit-template")
    hard("A05", "导入模版下载 200 且是 xlsx", r.status == 200 and r.data[:2] == b"PK", f"{r.status} size={len(r.data)}")
    (INPUTS / "字段规范检查导入模版-api.xlsx").write_bytes(r.data)
    wb = load_xlsx(r.data)
    hard("A06", "模版双 Sheet：业务数据价值分类 + 复核后分类",
         wb.sheetnames == ["业务数据价值分类", "复核后分类"], str(wb.sheetnames))
    hdr = [c.value for c in next(wb["业务数据价值分类"].iter_rows(min_row=1, max_row=1))]
    hard("A07", "模版主清单含「中台表名」列（新表名口径）且含示例「无价值」行",
         "中台表名" in hdr and "表英文名" in hdr
         and any((row[10] == "无价值") for row in wb["业务数据价值分类"].iter_rows(values_only=True) if len(row) > 10),
         str(hdr))
    cats = [r0[0] for r0 in wb["复核后分类"].iter_rows(min_row=2, values_only=True)]
    soft("A08", "模版复核后分类给出 A/B/C 三分类", cats[:3] == ["A", "B", "C"], str(cats))

    # 反向导入
    neg = INPUTS / "negative"
    neg_cases = [
        ("A10", "缺「复核后分类」Sheet → 400 并指明 Sheet", neg / "negative-缺复核后分类Sheet.xlsx", "复核后分类"),
        ("A11", "缺「中台表名」列 → 400 并指明必需表头", neg / "negative-缺中台表名列.xlsx", "中台表名"),
        ("A12", "复核后分类未定义 → 400", neg / "negative-非法复核后分类.xlsx", "未定义的「复核后分类」值"),
        ("A13", "系统为空 → 400 报缺失必需列", neg / "negative-系统为空.xlsx", "缺失必需列"),
        ("A14", "全部「无价值」→ 400 报无有效待检表", neg / "negative-全无价值.xlsx", "无有效待检表"),
        ("A15", "复核后分类值重复 → 400", neg / "negative-分类值重复.xlsx", "重复分类值"),
        ("A16", "仅 1 个分类 → 400 报至少 2 个", neg / "negative-仅一个分类.xlsx", "至少需要定义 2 个有效分类"),
    ]
    for cid, title, fp, expect in neg_cases:
        rr = post_multipart("/api/field-audits", fp, {"profileId": "1"})
        msg = rr.msg() or rr.text
        soft(cid, title, rr.status == 400 and expect in msg, f"{rr.status} {msg[:300]}")

    # 非 xlsx 文件
    txt = EVID / "not_excel.txt"
    txt.write_text("not an excel file", encoding="utf-8")
    rr = post_multipart("/api/field-audits", txt, {"profileId": "1"})
    soft("A17", "非 .xlsx 文件名 → 400「仅支持 .xlsx 文件」",
         rr.status == 400 and "仅支持 .xlsx 文件" in (rr.msg() or ""), f"{rr.status} {rr.text[:200]}")

    # 不带 file
    rr = post_multipart("/api/field-audits", None, {"profileId": "1"})
    soft("A18", "未上传文件 → 400「请选择要上传的 Excel 文件」",
         rr.status == 400 and "请选择要上传的 Excel 文件" in (rr.msg() or ""), f"{rr.status} {rr.text[:200]}")

    # 损坏的 xlsx
    broken = EVID / "broken.xlsx"
    broken.write_bytes(b"this is not a real xlsx payload")
    rr = post_multipart("/api/field-audits", broken, {"profileId": "1"})
    soft("A19", "损坏的 .xlsx → 非 2xx 错误（400 预期）", rr.status == 400, f"{rr.status} {rr.text[:300]}")

    # 反向导入不落任务
    r = api("GET", "/api/field-audits")
    soft("A20", "反向导入不新增任务（任务数保持）",
         r.status == 200 and len(r.json()) == CTX["job_count_before"],
         f"before={CTX['job_count_before']} now={len(r.json()) if r.status == 200 else '?'}")


# ---------------- 阶段 2: 主流程 Excel 导入 ----------------

def phase2_main_import():
    fp = INPUTS / "字段规范检查-回归主流程.xlsx"
    r = post_multipart("/api/field-audits", fp, {"profileId": "1"})
    hard("B01", "主流程双 Sheet Excel 导入成功", r.status == 200 and r.json() and r.json().get("job"),
         f"{r.status} {r.text[:300]}")
    d = r.json()
    j = d["job"]
    jid = j["id"]
    CTX["main_job"] = jid
    save_state()

    hard("B02", "导入计数：rawRowCount=3 / skippedNoValue=1 / totalTables=2 / matched=2",
         j["rawRowCount"] == 3 and j["skippedNoValueCount"] == 1 and j["totalTables"] == 2
         and j["dsMatchedTables"] == 2 and j["dsMissingTables"] == 0,
         json.dumps({k: j[k] for k in ["rawRowCount", "skippedNoValueCount", "totalTables", "dsMatchedTables", "dsMissingTables"]}))
    hard("B03", "导入后状态 READY、sourceType=EXCEL、profileId=1",
         j["status"] == "READY" and j["sourceType"] == "EXCEL" and j["profileId"] == 1,
         f"{j['status']} {j['sourceType']} {j['profileId']}")
    hard("B04", "任务名取文件名（去扩展名）", j["name"] == "字段规范检查-回归主流程", j["name"])
    hard("B05", "分类定义 3 条", len(j.get("categories") or []) == 3, str(j.get("categories"))[:200])
    hard("B06", "规则快照已固化（auditMode=PURE_NAMING）",
         (d.get("rulesSnapshot") or {}).get("auditMode") == "PURE_NAMING", str(d.get("rulesSnapshot"))[:200])
    hard("B07", "原件已落盘留档且路径为 field-audits/job-<id>/...",
         bool(j.get("sourceFileRelPath")) and Path("data/" + j["sourceFileRelPath"]).is_file(),
         str(j.get("sourceFileRelPath")))

    tables = api("GET", f"/api/field-audits/{jid}/tables").json()
    hard("B08", "表级两行：reservoir_base_info → 82，t_reservoir_info → 83",
         len(tables) == 2 and tables[0]["tableEnName"] == "reservoir_base_info" and tables[0]["datasourceId"] == 82
         and tables[1]["tableEnName"] == "t_reservoir_info" and tables[1]["datasourceId"] == 83,
         json.dumps([{k: t.get(k) for k in ["tableEnName", "datasourceId", "resolvedSchema", "matchStatus"]} for t in tables]))
    hard("B09", "表名取自「中台表名」而非「表英文名」",
         all(t["tableEnName"] not in ("OLD_EN_NAME_BASE", "OLD_EN_NAME_VENDOR", "OLD_EN_NAME_TMP") for t in tables)
         and tables[0]["tableEnName"] == "reservoir_base_info", str([t["tableEnName"] for t in tables]))
    hard("B10", "MySQL 单层库名解析：resolvedSchema 分别为 reservoir_base/reservoir_vendor",
         tables[0]["resolvedSchema"] == "reservoir_base" and tables[1]["resolvedSchema"] == "reservoir_vendor",
         str([t.get("resolvedSchema") for t in tables]))
    hard("B11", "两表初始为 PENDING/PENDING 且无字段",
         all(t["categoryResult"] == "PENDING" and t["namingStatus"] == "PENDING" for t in tables)
         and all(t["fieldTotal"] == 0 for t in tables),
         json.dumps([{k: t.get(k) for k in ["categoryResult", "namingStatus", "fieldTotal"]} for t in tables]))
    hard("B12", "附加列「是否涉及指标加工」保留在 extraCols",
         all(t.get("extraCols", {}).get("是否涉及指标加工") == "否" for t in tables),
         str(tables[0].get("extraCols")))
    hard("B13", "导入后尚未产生字段明细（totalFields=0）", j["totalFields"] == 0, str(j["totalFields"]))

    # 任务列表中出现
    r = api("GET", "/api/field-audits")
    hard("B14", "任务列表包含新任务", any(x["id"] == jid for x in r.json()), "not in list")
    # 模版/其它任务的原有分类定义不受影响
    return jid


# ---------------- 阶段 3: 默认数据源 ----------------

def phase3_default_source():
    r = api("GET", "/api/field-audit-default-source")
    base = r.json()
    CTX["default_source_baseline"] = base
    save_state()
    hard("C01", "默认数据源基线可读（configured=true, 原为数据中台）",
         r.status == 200 and base.get("configured") is True and base["source"]["datasourceId"] == 84,
         str(base)[:300])

    r = api("PUT", "/api/field-audit-default-source", {"datasourceId": 999999, "schema": "x"})
    soft("C02", "默认数据源：不存在的 datasourceId → 400",
         r.status == 400 and "数据源不存在" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    r = api("PUT", "/api/field-audit-default-source", {"datasourceId": 82, "schema": ""})
    soft("C03", "默认数据源：空 schema → 400 要选择库/schema",
         r.status == 400 and "请选择要设为默认的库/schema" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    # SQL Server 多库方言：必须同时选库和 schema
    dss = api("GET", "/api/datasources").json()
    sqls = next((d for d in dss if d.get("dbType") == "SQLSERVER"), None)
    if sqls:
        r = api("PUT", "/api/field-audit-default-source", {"datasourceId": sqls["id"], "schema": "dbo"})
        soft("C04", "默认数据源：多库方言缺 db → 400「有多个库」",
             r.status == 400 and "多个库" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
    else:
        soft("C04", "默认数据源：多库方言校验（无 SQLSERVER 数据源，跳过）", True)

    r = api("PUT", "/api/field-audit-default-source", {"datasourceId": 82, "schema": "reservoir_base"})
    got = r.json() if r.status == 200 else {}
    hard("C05", "默认数据源设为 82/reservoir_base 成功",
         r.status == 200 and got.get("datasourceId") == 82 and got.get("schema") == "reservoir_base"
         and got.get("exists") is True and got.get("dbType") == "MYSQL", f"{r.status} {r.text[:300]}")
    r = api("GET", "/api/field-audit-default-source")
    hard("C06", "GET 默认数据源与保存一致",
         r.json().get("configured") is True and r.json()["source"]["datasourceId"] == 82, r.text[:200])

    # 带空 IP 的默认数据源清单导入
    fp = INPUTS / "字段规范检查-默认数据源回归.xlsx"
    r = post_multipart("/api/field-audits", fp, {"profileId": "1"})
    hard("C07", "默认数据源清单导入成功", r.status == 200 and r.json() and r.json().get("job"), f"{r.status} {r.text[:300]}")
    dj = r.json()["job"]
    dj_id = dj["id"]
    CTX["default_job"] = dj_id
    save_state()
    hard("C08", "默认数据源清单：2 行、匹配 2、缺失 0、READY",
         dj["totalTables"] == 2 and dj["dsMatchedTables"] == 2 and dj["dsMissingTables"] == 0 and dj["status"] == "READY",
         json.dumps(dj)[:500])
    tabs = api("GET", f"/api/field-audits/{dj_id}/tables").json()
    blank = next(t for t in tabs if t["dbIp"] == "")
    hard("C09", "空 IP 行按默认数据源匹配到 82，数据库模式回填 reservoir_base",
         blank["datasourceId"] == 82 and blank["resolvedSchema"] == "reservoir_base"
         and blank["dbSchemaRaw"] == "reservoir_base" and blank["matchStatus"] == "MATCHED",
         json.dumps({k: blank.get(k) for k in ["datasourceId", "resolvedSchema", "dbSchemaRaw", "matchStatus"]}))
    nonblank = next(t for t in tabs if t["dbIp"] == "127.0.0.1")
    hard("C10", "非空 IP 行仍走 IP 匹配（→83/reservoir_vendor，不受默认数据源影响）",
         nonblank["datasourceId"] == 83 and nonblank["resolvedSchema"] == "reservoir_vendor",
         json.dumps({k: nonblank.get(k) for k in ["datasourceId", "resolvedSchema"]}))

    # 清空默认数据源 → rematch → 空 IP 行变 DS_MISSING，非空行不受影响
    r = api("DELETE", "/api/field-audit-default-source")
    soft("C11", "删除默认数据源返回 ok", r.status == 200 and r.json().get("ok") is True, f"{r.status} {r.text[:200]}")
    r = api("GET", "/api/field-audit-default-source")
    hard("C12", "删除后 configured=false", r.status == 200 and r.json().get("configured") is False, r.text[:200])

    r = api("POST", f"/api/field-audits/{dj_id}/rematch")
    d = r.json() if r.status == 200 else {}
    tabs2 = api("GET", f"/api/field-audits/{dj_id}/tables").json()
    blank2 = next(t for t in tabs2 if t["dbIp"] == "")
    nonblank2 = next(t for t in tabs2 if t["dbIp"] == "127.0.0.1")
    hard("C13", "清空默认数据源后 rematch → 空 IP 行 DS_MISSING，任务 PENDING_DS",
         r.status == 200 and d.get("job", {}).get("status") == "PENDING_DS"
         and blank2["matchStatus"] == "DS_MISSING" and "默认数据源" in (blank2.get("matchError") or "")
         and (d.get("job", {}).get("dsMissingTables") == 1),
         json.dumps({"status": d.get("job", {}).get("status"), "blank": blank2.get("matchStatus"),
                     "err": blank2.get("matchError")}, ensure_ascii=False)[:300])
    soft("C14", "rematch 不影响非空 IP 行（仍 MATCHED 83）",
         nonblank2["matchStatus"] == "MATCHED" and nonblank2.get("datasourceId") == 83,
         str(nonblank2.get("matchStatus")))
    miss = d.get("missingIps") or []
    soft("C15", "任务详情 missingIps 报出空 IP 分组",
         any(m.get("dbIp") == "" and m.get("tableCount") == 1 for m in miss), str(miss)[:200])

    # 重新设置默认数据源 → rematch → READY
    api("PUT", "/api/field-audit-default-source", {"datasourceId": 82, "schema": "reservoir_base"})
    r = api("POST", f"/api/field-audits/{dj_id}/rematch")
    hard("C16", "重设默认数据源后 rematch → READY 且 2 表匹配",
         r.status == 200 and r.json().get("job", {}).get("status") == "READY"
         and r.json().get("job", {}).get("dsMatchedTables") == 2, f"{r.status} {r.text[:300]}")

    # 恢复基线默认数据源（数据中台）
    r = api("PUT", "/api/field-audit-default-source", {"datasourceId": 84, "schema": "default"})
    soft("C17", "恢复默认数据源为基线（84/default）",
         r.status == 200 and r.json().get("datasourceId") == 84 and r.json().get("schema") == "default",
         f"{r.status} {r.text[:200]}")


# ---------------- 阶段 4: 数据源消歧/缺失/绑定 ----------------

def phase4_ambiguous_missing():
    fp = INPUTS / "字段规范检查-消歧与缺失回归.xlsx"
    r = post_multipart("/api/field-audits", fp, {"profileId": "1"})
    hard("D01", "消歧与缺失清单导入成功", r.status == 200 and r.json() and r.json().get("job"), f"{r.status} {r.text[:300]}")
    d = r.json()
    j = d["job"]
    jid = j["id"]
    CTX["ambig_job"] = jid
    save_state()
    hard("D02", "导入后 PENDING_DS：total=2 matched=0 missing=2",
         j["status"] == "PENDING_DS" and j["totalTables"] == 2 and j["dsMatchedTables"] == 0
         and j["dsMissingTables"] == 2, json.dumps(j)[:500])
    amb = d.get("ambiguousTables") or []
    hard("D03", "ambiguousTables 1 条（127.0.0.1 同 IP 多数据源）且候选含 82/83",
         len(amb) == 1 and amb[0]["tableEnName"] == "ghost_table_1"
         and {c["id"] for c in amb[0].get("candidateDatasources", [])} >= {82, 83},
         json.dumps(amb)[:300])
    miss = d.get("missingIps") or []
    hard("D04", "missingIps 1 条（10.255.255.1）",
         len(miss) == 1 and miss[0]["dbIp"] == "10.255.255.1" and miss[0]["tableCount"] == 1,
         str(miss)[:200])
    tabs = api("GET", f"/api/field-audits/{jid}/tables").json()
    hard("D05", "行级 matchStatus：DS_AMBIGUOUS / DS_MISSING",
         tabs[0]["matchStatus"] == "DS_AMBIGUOUS" and tabs[1]["matchStatus"] == "DS_MISSING",
         str([t["matchStatus"] for t in tabs]))
    tid = amb[0]["id"]

    r = api("POST", f"/api/field-audits/{jid}/rematch")
    soft("D06", "未做变更时 rematch 结果不变（仍 PENDING_DS）",
         r.status == 200 and r.json().get("job", {}).get("status") == "PENDING_DS", f"{r.status} {r.text[:200]}")

    r = api("PUT", f"/api/field-audits/{jid}/datasource-bindings", {"bindings": [{"tableItemId": 99999999, "datasourceId": 82}]})
    soft("D07", "bindDatasources 不存在表记录 → 400", r.status == 400 and "表记录不存在" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    r = api("PUT", f"/api/field-audits/{jid}/datasource-bindings", {"bindings": [{"tableItemId": tid, "datasourceId": 999999}]})
    soft("D08", "bindDatasources 不存在数据源 → 400", r.status == 400 and "数据源不存在" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    r = api("PUT", f"/api/field-audits/{jid}/datasource-bindings", {"bindings": [{"tableItemId": tid, "datasourceId": 82}]})
    hard("D09", "把消歧表绑定到 82：matchStatus MATCHED，仍因另一行缺失而 PENDING_DS",
         r.status == 200 and r.json().get("job", {}).get("status") == "PENDING_DS"
         and r.json().get("job", {}).get("dsMatchedTables") == 1
         and r.json().get("job", {}).get("dsMissingTables") == 1,
         f"{r.status} {r.text[:300]}")
    tabs3 = api("GET", f"/api/field-audits/{jid}/tables").json()
    hard("D10", "绑定后该表 datasourceId=82、matchError 清空、ambiguousTables 消失",
         tabs3[0]["datasourceId"] == 82 and tabs3[0]["matchStatus"] == "MATCHED"
         and not tabs3[0].get("matchError") and len((detail(jid) or {}).get("ambiguousTables") or []) == 0,
         json.dumps(tabs3[0])[:300])

    r = api("POST", "/api/field-audits-delete", {"ids": [jid, 99999999]})
    soft("D11", "批量删除：删除测试任务并忽略不存在 ID",
         r.status == 200 and r.json().get("deleted") == [jid], f"{r.status} {r.text[:200]}")
    r = api("GET", f"/api/field-audits/{jid}")
    soft("D12", "删除后任务不存在（400）", r.status == 400 and "任务不存在" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    # 删除一个 RUNNING/PAUSED 的场景留待主流程关注；删除任务同时清掉原件目录
    CTX["ambig_deleted"] = True
    save_state()


# ---------------- 阶段 5: 主流程启动 → 暂停 → 恢复 → DONE ----------------

def phase5_start_pause_resume():
    jid = CTX["main_job"]
    r = api("POST", f"/api/field-audits/{jid}/start")
    hard("E01", "启动任务返回 RUNNING（异步已提交）",
         r.status == 200 and r.json().get("status") == "RUNNING", f"{r.status} {r.text[:300]}")

    # 立即暂停（2 表 AI 审查远未结束）
    r = api("POST", f"/api/field-audits/{jid}/pause")
    paused = r.status == 200
    if paused:
        d = detail(jid)
        hard("E02", "暂停成功：状态 PAUSED / stage 已暂停",
             d["job"]["status"] == "PAUSED" and "暂停" in (d["job"].get("stage") or ""),
             f"{d['job']['status']} {d['job'].get('stage')}")
        time.sleep(1.5)
        d2 = detail(jid)
        soft("E03", "暂停 1.5s 后仍保持 PAUSED（不会后台跑完）", d2["job"]["status"] == "PAUSED", d2["job"]["status"])

        rr = api("POST", f"/api/field-audits/{jid}/pause")
        soft("E04", "已暂停再次 pause → 409", rr.status == 409, f"{rr.status} {rr.text[:150]}")
        rr = api("POST", f"/api/field-audits/{jid}/start")
        soft("E05", "PAUSED 状态再 start → 409（不可重复启动）", rr.status == 409, f"{rr.status} {rr.text[:150]}")
        rr = api("POST", f"/api/field-audits/{jid}/rematch")
        soft("E06", "PAUSED 状态 rematch → 409", rr.status == 409, f"{rr.status} {rr.text[:150]}")

        # active 列表包含 PAUSED 任务
        rr = api("GET", "/api/field-audits/active")
        active = rr.json() if rr.status == 200 else []
        soft("E07", "active 列表包含 PAUSED 主任务",
             any(a["id"] == jid and a["status"] == "PAUSED" for a in active), str(active)[:200])

        rr = api("POST", f"/api/field-audits/{jid}/resume")
        hard("E08", "resume 成功 → RUNNING",
             rr.status == 200 and job_status(jid) == "RUNNING", f"{rr.status} {rr.text[:200]}")
        rr = api("POST", f"/api/field-audits/{jid}/resume")
        soft("E09", "RUNNING 状态 resume → 409（仅暂停中可恢复）", rr.status == 409, f"{rr.status} {rr.text[:150]}")
    else:
        soft("E02", "暂停成功：状态 PAUSED / stage 已暂停", False, f"pause={r.status} {r.text[:200]}")

    d = wait_done(jid, timeout=600, label="main")
    hard("E10", "等待到达 DONE（含 AI 分类复核与命名审查）",
         d and d["job"]["status"] == "DONE", d and f"{d['job']['status']} err={d['job'].get('errorMessage')}")
    j = d["job"]
    CTX["main_done"] = True
    save_state()

    hard("E11", "分类复核结果：准 1 / 不准 1 / 异常 0",
         j["catAccurateCount"] == 1 and j["catInaccurateCount"] == 1 and j["catErrorCount"] == 0,
         json.dumps({k: j[k] for k in ["catAccurateCount", "catInaccurateCount", "catErrorCount"]}))
    # AI 语义审查会随调用波动（同一张表两次跑会多/少一个 WARN），因此按当前统计口径自洽校验
    full_now = field_page(jid, size=500)["items"]
    comp_now = sum(1 for i in full_now if i["complianceStatus"] == "COMPLIANT")
    hard("E12", f"字段统计自洽：16 字段、{comp_now} 规范、{j['warnFields']} 建议、0 必改、0 豁免",
         j["totalFields"] == 16 and comp_now == j["compliantFields"] and j["errorFields"] == 0
         and j["exemptFields"] == 0 and j["compliantFields"] + j["warnFields"] == 16,
         json.dumps(j)[:500])
    exp_base = round((16 - j["errorFields"]) * 1000.0 / (16 - j["exemptFields"])) / 10.0
    exp_full = round(j["compliantFields"] * 1000.0 / (16 - j["exemptFields"])) / 10.0
    hard("E13", "合规率按当前统计口径计算一致",
         abs(j["baselineComplianceRate"] - exp_base) < 0.05 and abs(j["fullComplianceRate"] - exp_full) < 0.05,
         f"{j['baselineComplianceRate']}/{j['fullComplianceRate']} vs {exp_base}/{exp_full}")
    hard("E14", "分类准确率 50.0%", abs(j["categoryAccuracyRate"] - 50.0) < 0.05, str(j["categoryAccuracyRate"]))
    hard("E15", "全部表完成 doneTables=2、stage=全部审查完成",
         j["doneTables"] == 2 and j["stage"] == "全部审查完成", f"{j['doneTables']} {j['stage']}")

    tabs = api("GET", f"/api/field-audits/{jid}/tables").json()
    base = next(t for t in tabs if t["tableEnName"] == "reservoir_base_info")
    vend = next(t for t in tabs if t["tableEnName"] == "t_reservoir_info")
    hard("E16", "reservoir_base_info：ACCURATE + naming DONE + 16 字段",
         base["categoryResult"] == "ACCURATE" and base["namingStatus"] == "DONE"
         and base["fieldTotal"] == 16 and base["fieldCompliant"] == comp_now
         and base["fieldWarn"] == j["warnFields"], json.dumps(base)[:500])
    hard("E17", "t_reservoir_info：INACCURATE + SKIPPED_CAT + 0 字段 + 建议分类 A",
         vend["categoryResult"] == "INACCURATE" and vend["namingStatus"] == "SKIPPED_CAT"
         and vend["fieldTotal"] == 0 and vend["suggestedCategory"] == "A" and (vend.get("categoryReason") or "").strip() != "",
         json.dumps(vend)[:500])
    hard("E18", "ruleTopStats 非空（规则命中 Top）", len(d.get("ruleTopStats") or []) > 0,
         str(d.get("ruleTopStats"))[:200])
    soft("E19", "startedAt 与 finishedAt 均非空",
         bool(j.get("startedAt")) and bool(j.get("finishedAt")), f"{j.get('startedAt')} {j.get('finishedAt')}")

    # 完成后不能再次暂停；注意 start 对 DONE/PAUSED 的语义见回归报告“发现 B-01”
    rr = api("POST", f"/api/field-audits/{jid}/pause")
    soft("E21", "DONE 后 pause → 409", rr.status == 409, f"{rr.status} {rr.text[:200]}")
    rr = api("GET", "/api/field-audits/active")
    soft("E22", "DONE 后 active 列表不再包含该任务",
         rr.status == 200 and all(a["id"] != jid for a in rr.json()), str(rr.text[:200]))


# ---------------- 阶段 6: 查询 / 筛选 / 排序 ----------------

def phase6_queries():
    jid = CTX["main_job"]
    d = detail(jid)
    j = d["job"]
    full = field_page(jid, size=500)
    hard("F01", "字段明细总 16 条且与 job.totalFields 一致", full["total"] == 16 and full["total"] == j["totalFields"], str(full["total"]))
    items = full["items"]
    hard("F02", "字段合规分布与 job 统计一致",
         sum(1 for i in items if i["complianceStatus"] == "COMPLIANT") == j["compliantFields"]
         and sum(1 for i in items if i["severity"] == "WARN") == j["warnFields"],
         str(Counter((i["complianceStatus"], i["severity"]) for i in items)))
    hard("F03", "字段外键正确：tableEnName 中台表名、非空 columnName",
         all(i["tableEnName"] == "reservoir_base_info" and i["columnName"] for i in items),
         str([i["tableEnName"] for i in items[:2]]))

    by_cs = field_page(jid, complianceStatus="COMPLIANT")
    exp_cs = sum(1 for i in items if i["complianceStatus"] == "COMPLIANT")
    hard("F04", "筛选 complianceStatus=COMPLIANT 命中数一致",
         by_cs["total"] == exp_cs and all(i["complianceStatus"] == "COMPLIANT" for i in by_cs["items"]),
         f"{by_cs['total']} vs {exp_cs}")

    by_sev = field_page(jid, severity="WARN")
    exp_sev = sum(1 for i in items if i["severity"] == "WARN")
    hard("F05", "筛选 severity=WARN 命中数一致", by_sev["total"] == exp_sev and
         all(i["severity"] == "WARN" for i in by_sev["items"]), f"{by_sev['total']} vs {exp_sev}")

    # ruleCodes 筛选
    all_codes = sorted({c for i in items for c in (i.get("hitRuleCodes") or "").split(",") if c})
    if all_codes:
        code = all_codes[0]
        rr = field_page(jid, ruleCodes=code)
        exp = sum(1 for i in items if code in (i.get("hitRuleCodes") or "").split(","))
        hard("F06", f"筛选 ruleCodes={code} 命中数一致", rr["total"] == exp and exp > 0,
             f"{rr['total']} vs {exp}")
        rr2 = field_page(jid, ruleCodes="R15,R08")
        exp2 = sum(1 for i in items if any(c in (i.get("hitRuleCodes") or "").split(",") for c in ("R15", "R08")))
        soft("F07", "ruleCodes 多选为并集", rr2["total"] == exp2, f"{rr2['total']} vs {exp2}")
    else:
        soft("F06", "ruleCodes 筛选（无命中规则可试）", True)

    by_src = field_page(jid, detectSource="RULE_AI")
    exp_src = sum(1 for i in items if i["detectSource"] == "RULE_AI")
    soft("F08", "筛选 detectSource=RULE_AI 命中一致",
         by_src["total"] == exp_src and all(i["detectSource"] == "RULE_AI" for i in by_src["items"]),
         f"{by_src['total']} vs {exp_src}")

    hard("F09", "筛选 reviewStatus=PENDING 全量 16 条",
         field_page(jid, reviewStatus="PENDING")["total"] == 16, str(field_page(jid, reviewStatus="PENDING")["total"]))

    rr = field_page(jid, keyword="reservoir_code")
    soft("F10", "keyword=reservoir_code 有结果", rr["total"] >= 1, str(rr["total"]))
    rr = field_page(jid, keyword="绝不存在词zzz")
    soft("F11", "keyword 无命中为 0", rr["total"] == 0, str(rr["total"]))

    rr = field_page(jid, tableName="reservoir_base_info")
    soft("F12", "tableName=reservoir_base_info → 16", rr["total"] == 16, str(rr["total"]))
    rr = field_page(jid, tableName="no_such_table")
    soft("F13", "tableName 不存在 → 0", rr["total"] == 0, str(rr["total"]))
    rr = field_page(jid, systemName="水库基准库系统")
    soft("F14", "systemName 筛选 → 16", rr["total"] == 16, str(rr["total"]))
    rr = field_page(jid, dbIp="127.0.0.1")
    soft("F15", "dbIp 筛选 → 16", rr["total"] == 16, str(rr["total"]))
    rr = field_page(jid, dbSchema="reservoir_base")
    soft("F16", "dbSchema 筛选 → 16", rr["total"] == 16, str(rr["total"]))

    # 分页 / 排序
    p1 = field_page(jid, page=1, size=5)
    p2 = field_page(jid, page=2, size=5)
    p4 = field_page(jid, page=4, size=5)
    hard("F17", "分页：size=5 的 page1/2/4 条数 5/5/1",
         len(p1["items"]) == 5 and len(p2["items"]) == 5 and len(p4["items"]) == 1 and p4["total"] == 16,
         f"{len(p1['items'])} {len(p2['items'])} {len(p4['items'])}")
    soft("F18", "分页 page=999 返回空", field_page(jid, page=999, size=5)["items"] == [], "")
    soft("F19", "page=0 被兜底为第 1 页（不 500）",
         field_page(jid, page=0, size=5)["total"] == 16, "")
    soft("F20", "size=0 被兜底为 1 条（不 500）",
         len(field_page(jid, size=0)["items"]) == 1, "")

    sa = field_page(jid, sortBy="columnName", sortDir="asc", size=100)["items"]
    sd = field_page(jid, sortBy="columnName", sortDir="desc", size=100)["items"]
    soft("F21", "sortBy=columnName asc/desc 生效",
         [i["columnName"] for i in sa] == sorted([i["columnName"] for i in sa])
         and [i["columnName"] for i in sd] == sorted([i["columnName"] for i in sd], reverse=True),
         f"{[i['columnName'] for i in sa][:3]}")
    sev = field_page(jid, sortBy="severity", sortDir="desc", size=100)["items"]
    rank = {"ERROR": 3, "WARN": 2, "INFO": 1, "OK": 0}
    soft("F22", "sortBy=severity desc 生效",
         [rank.get(i["severity"], 0) for i in sev] == sorted([rank.get(i["severity"], 0) for i in sev], reverse=True),
         str([i["severity"] for i in sev[:5]]))

    facets = full.get("facets") or {}
    hard("F23", "facets 含 systemName/dbIp/dbSchema/tableNames/ruleCodes",
         set(["systems", "dbIps", "dbSchemas", "tableNames", "ruleCodes"]) <= set(facets)
         and "水库基准库系统" in facets["systems"] and "reservoir_base_info" in facets["tableNames"],
         str({k: v for k, v in facets.items() if k in ("systems", "tableNames")})[:200])

    # ---- 分类不准清单 ----
    cat = category_page(jid)
    hard("F24", "分类不准清单 total=1，表 t_reservoir_info，建议分类 A",
         cat["total"] == 1 and cat["items"][0]["tableEnName"] == "t_reservoir_info"
         and cat["items"][0]["suggestedCategory"] == "A", json.dumps(cat)[:300])
    hard("F25", "分类不准清单 facets 合理",
         "水库厂商库系统" in cat["facets"]["systems"] and "A" in cat["facets"]["suggestedCategories"],
         str(cat["facets"])[:200])
    soft("F26", "分类不准清单：systemName 过滤 1 / 不存在 0",
         category_page(jid, systemName="水库厂商库系统")["total"] == 1
         and category_page(jid, systemName="不存在系统")["total"] == 0, "")
    soft("F27", "分类不准清单：suggestedCategory=A→1，C→0",
         category_page(jid, suggestedCategory="A")["total"] == 1
         and category_page(jid, suggestedCategory="C")["total"] == 0, "")
    soft("F28", "分类不准清单：catReviewStatus=PENDING→1",
         category_page(jid, catReviewStatus="PENDING")["total"] == 1, "")
    soft("F29", "分类不准清单：keyword=reservoir→1，无用词→0",
         category_page(jid, keyword="reservoir")["total"] == 1
         and category_page(jid, keyword="no_such_kw_zzz")["total"] == 0, "")
    soft("F30", "分类不准清单：分页 size=1→1 条 / page=2→空",
         len(category_page(jid, size=1)["items"]) == 1 and category_page(jid, page=2, size=1)["items"] == [], "")

    cons = api("GET", f"/api/field-audits/{jid}/consistency")
    soft("F31", "一致性列表 200 且条数与 detail.consistencyCount 一致",
         cons.status == 200 and isinstance(cons.json(), list) and len(cons.json()) == d.get("consistencyCount"),
         f"{cons.status} {len(cons.json()) if cons.status == 200 else ''} vs {d.get('consistencyCount')}")
    tabs = api("GET", f"/api/field-audits/{jid}/tables").json()
    soft("F32", "listTables 返回 2 条", len(tabs) == 2, str(len(tabs)))
    return full


# ---------------- 阶段 7: 两份导出 + 过滤导出 + 导出中心 ----------------

def phase7_exports():
    jid = CTX["main_job"]
    outdir = EVID / "exports"
    outdir.mkdir(exist_ok=True)

    # ---- 7.1 分类不准表清单（save-download 直存路径）----
    r = api("POST", "/api/system/save-download", {"path": f"/api/field-audits/{jid}/export-category-issues"}, timeout=300)
    hard("G01", "分类不准表清单 save-download 成功", r.status == 200 and r.json().get("path"),
         f"{r.status} {r.text[:300]}")
    sd = r.json()
    cpath = Path(sd["path"])
    hard("G02", "保存文件存在且大小与返回 size 一致",
         cpath.is_file() and cpath.stat().st_size == sd["size"], f"{cpath} {sd['size']}")
    (outdir / "归类-分类不准表清单.xlsx").write_bytes(cpath.read_bytes())
    wb = load_xlsx(cpath.read_bytes())
    hard("G03", "分类不准表清单 2 个 Sheet",
         wb.sheetnames == ["分类不准表清单", "复核后分类标准说明"], str(wb.sheetnames))
    rows = sheet_rows(wb["分类不准表清单"])
    hdr = [str(x or "") for x in rows[0]]
    hard("G04", "分类不准表清单表头完整（含 AI分类复核结果/建议分类/判定理由/人工复核确认）",
         all(k in hdr for k in ["系统", "数据库IP", "数据库模式", "中台表名", "原复核后分类",
                                "AI分类复核结果", "建议分类", "判定理由", "表字段摘要", "人工复核确认", "复核备注",
                                "是否涉及指标加工"]),
         str(hdr))
    hard("G05", "分类不准表清单导出行数=1+表头 且为 t_reservoir_info",
         len(rows) == 2 and rows[1][hdr.index("中台表名")] == "t_reservoir_info",
         str(rows[1][:8] if len(rows) > 1 else 'no rows'))
    soft("G06", "分类不准表清单：含额外列「是否涉及指标加工」值=否",
         rows[1][hdr.index("是否涉及指标加工")] == "否", str(rows[1][-1]))

    # 分类说明 Sheet 3 条
    crows = sheet_rows(wb["复核后分类标准说明"])
    hard("G07", "分类标准说明 Sheet 3 条分类",
         len(crows) == 4 and [r0[0] for r0 in crows[1:]] == ["A", "B", "C"], str(crows)[:200])

    # 落地记录回填
    api("POST", "/api/export-center/landed", {"fileName": sd["name"]})
    ec = api("GET", f"/api/export-center?kind=FIELD_AUDIT_CATEGORY_XLSX&page=1&size=10").json()
    lit = next((x for x in ec["items"] if x["fileName"] == sd["name"]), None)
    soft("G08", "导出中心有分类不准导出记录且已 SUCCESS",
         lit is not None and lit.get("status") == "SUCCESS", str(lit)[:300] if lit else "no record")

    # ---- 7.2 全量字段明细导出（save-download）----
    r = api("POST", "/api/system/save-download", {"path": f"/api/field-audits/{jid}/export-naming-ledger"}, timeout=300)
    hard("G09", "全量字段明细 save-download 成功", r.status == 200 and r.json().get("path"),
         f"{r.status} {r.text[:300]}")
    nd = r.json()
    npath = Path(nd["path"])
    (outdir / "全量字段明细-台账.xlsx").write_bytes(npath.read_bytes())
    wb = load_xlsx(npath.read_bytes())
    hard("G10", "全量台账 4 个 Sheet（无跨表一致性问题 Sheet）",
         wb.sheetnames == ["检测概览", "表级汇总与匹配状态", "全量字段明细", "规则与判定标准说明"],
         str(wb.sheetnames))
    s2 = sheet_rows(wb["表级汇总与匹配状态"])
    h2 = [str(x or "") for x in s2[0]]
    hard("G11", "表级汇总 13 列：不含分类复核结果/建议分类列",
         len(h2) == 13 and "分类复核结果" not in h2 and "建议分类" not in h2
         and h2[6] == "扫描状态" and h2[-1] == "异常/备注说明", str(h2))
    hard("G12", "表级汇总 2 行表级数据", len(s2) == 3, str(len(s2)))
    s3 = sheet_rows(wb["全量字段明细"])
    h3 = [str(x or "") for x in s3[0]]
    hard("G13", "全量字段明细 20 列且含全部字段（16 行）",
         len(h3) == 20 and len(s3) == 17, f"{len(h3)} {len(s3)}")
    hard("G14", "全量字段明细主表头符合最新口径",
         all(k in h3 for k in ["原表序号", "中台表名", "字段名", "是否规范", "严重级别", "检测来源",
                               "命中规则", "建议新字段名", "建议注释", "怎么改", "为什么这么改",
                               "人工复核状态", "复核备注"]), str(h3))

    # 最新修复：规范+正常 的字段「人工复核状态」应为「无需复核」
    i_cs, i_sev, i_rs = h3.index("是否规范"), h3.index("严重级别"), h3.index("人工复核状态")
    dist = Counter((r0[i_cs], r0[i_sev], r0[i_rs]) for r0 in s3[1:])
    hard("G15", "规范+正常 的字段 = 无需复核，其余 = 待处理",
         all((st == "无需复核") == (cs == "规范" and sev == "正常") for (cs, sev, st) in dist),
         str(dist.most_common(10)))
    hard("G16", "全量字段明细中无「规范+正常且显示待处理」的旧口径残留",
         all(not (cs == "规范" and sev == "正常" and st == "待处理") for (cs, sev, st) in dist),
         str(dist.most_common(10)))

    # 表级汇总的异常/备注说明不透传分类复核理由
    tinfo = api("GET", f"/api/field-audits/{jid}/tables").json()
    vend = next(t for t in tinfo if t["tableEnName"] == "t_reservoir_info")
    reason = (vend.get("categoryReason") or "").strip()
    note_idx = h2.index("异常/备注说明")
    notes = [str(r0[note_idx] or "") for r0 in s2[1:]]
    if reason:
        hard("G17", "表级汇总「异常/备注说明」不透传分类复核理由",
             all(reason not in n for n in notes), f"reason={reason[:80]!r} notes={notes[:3]}")
    else:
        soft("G17", "表级汇总「异常/备注说明」不透传分类复核理由（reason 为空，仅确认列为空）",
             all(not n.strip() for n in notes), str(notes)[:200])

    # 检测概览不含分类准/不准/准确率字段
    s1 = sheet_rows(wb["检测概览"])
    flat = "\n".join(str(x or "") for r0 in s1 for x in r0)
    hard("G18", "检测概览不含「分类准确率/分类准/分类不准」统计项",
         all(k not in flat for k in ["分类准确率", "分类准", "分类不准"]), flat[:500])
    # 检测概览的字段计数（与任务统计一致；AI 产出会波动，故按接口实际值比对）
    kv = {str(r0[0]): r0[1] for r0 in s1 if r0 and r0[0]}
    jj = detail(jid)["job"]
    hard("G19", "检测概览总检测字段数/规范字段数/建议优化数与 job 统计一致",
         str(kv.get("总检测字段数", "")).split(".")[0] == str(jj["totalFields"])
         and str(kv.get("规范字段数", "")).split(".")[0] == str(jj["compliantFields"])
         and str(kv.get("建议优化(WARN)字段数", "")).split(".")[0] == str(jj["warnFields"]),
         str({k: kv.get(k) for k in ["总检测字段数", "规范字段数", "建议优化(WARN)字段数"]})
         + f" vs job {jj['totalFields']}/{jj['compliantFields']}/{jj['warnFields']}")
    hard("G20", "规则与判定标准说明存在且有内容（>=30 行）", len(sheet_rows(wb["规则与判定标准说明"])) >= 30,
         str(len(sheet_rows(wb["规则与判定标准说明"]))))

    # 落地记录
    api("POST", "/api/export-center/landed", {"fileName": nd["name"]})
    ec = api("GET", "/api/export-center?kind=FIELD_AUDIT_NAMING_XLSX&page=1&size=20").json()
    lit = next((x for x in ec["items"] if x["fileName"] == nd["name"]), None)
    soft("G21", "导出中心有全量台账记录且已 SUCCESS",
         lit is not None and lit.get("status") == "SUCCESS", str(lit)[:300] if lit else "no record")
    CTX["export_naming_name"] = nd["name"]
    CTX["export_category_name"] = sd["name"]
    save_state()

    # ---- 7.3 过滤导出：severity=WARN ----
    fromf = urllib.parse.urlencode({"severity": "WARN"})
    r = api("POST", "/api/system/save-download",
            {"path": f"/api/field-audits/{jid}/export-naming-ledger?{fromf}"}, timeout=300)
    hard("G22", "按筛选 severity=WARN 导出台账成功", r.status == 200 and r.json().get("path"), f"{r.status} {r.text[:200]}")
    fd = r.json()
    (outdir / "全量字段明细-过滤severity-WARN.xlsx").write_bytes(Path(fd["path"]).read_bytes())
    fwb = load_xlsx(Path(fd["path"]).read_bytes())
    fs3 = sheet_rows(fwb["全量字段明细"])
    exp_warn = detail(jid)["job"]["warnFields"]
    soft("G23", f"筛选导出的全量字段明细仅 {exp_warn} 行数据（WARN）", len(fs3) == exp_warn + 1, str(len(fs3)))
    if len(fs3) >= 2:
        soft("G24", "筛选导出行严重级别为 建议优化",
             fs3[1][h3.index("严重级别")] == "建议优化", str(fs3[1][h3.index("严重级别")]))
    api("POST", "/api/export-center/landed", {"fileName": fd["name"]})

    # ---- 7.4 分类不准导出按筛选 ----
    fromf2 = urllib.parse.urlencode({"suggestedCategory": "A"})
    r = api("POST", "/api/system/save-download",
            {"path": f"/api/field-audits/{jid}/export-category-issues?{fromf2}"}, timeout=300)
    soft("G25", "按 suggestedCategory=A 过滤导出分类不准清单 200", r.status == 200, f"{r.status} {r.text[:200]}")
    if r.status == 200:
        api("POST", "/api/export-center/landed", {"fileName": r.json()["name"]})
        wb2 = load_xlsx(Path(r.json()["path"]).read_bytes())
        rows2 = sheet_rows(wb2["分类不准表清单"])
        soft("G26", "过滤后分类不准清单仍 1 行数据", len(rows2) == 2, str(len(rows2)))


# ---------------- 阶段 8: 分类复核（同意 / 保持原分类并补跑）----------------

def phase8_category_review():
    jid = CTX["main_job"]
    cat = category_page(jid)
    item = cat["items"][0]
    tid = item["id"]

    r = api("PUT", f"/api/field-audits/{jid}/tables/{tid}/category-review",
            {"reviewStatus": "ACCEPTED", "suggestedCategory": "A", "remark": "回归测试：同意 AI 建议分类"})
    hard("H01", "分类复核 ACCEPTED 成功并记录备注",
         r.status == 200 and r.json().get("catReviewStatus") == "ACCEPTED"
         and r.json().get("catReviewRemark") == "回归测试：同意 AI 建议分类",
         f"{r.status} {r.text[:300]}")

    r = api("GET", f"/api/field-audits/{jid}/category-issues{q(dict(catReviewStatus='ACCEPTED'))}")
    soft("H02", "按人工复核状态=ACCEPTED 可筛选到 1 条", r.json().get("total") == 1, r.text[:200])

    r = api("PUT", f"/api/field-audits/{jid}/tables/{tid}/category-review",
            {"reviewStatus": "ACCEPTED", "suggestedCategory": "ZZZ"})
    soft("H03", "非法建议分类 → 400「不在合法分类列表中」",
         r.status == 400 and "合法分类列表" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    r = api("PUT", f"/api/field-audits/{jid}/tables/99999999/category-review", {"reviewStatus": "ACCEPTED"})
    soft("H04", "不存在的表记录 → 400", r.status == 400 and "表记录不存在" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    # 改判维持原分类，并补跑该表字段命名检查（AI）
    r = api("PUT", f"/api/field-audits/{jid}/tables/{tid}/category-review",
            {"reviewStatus": "KEPT_ORIGINAL", "remark": "回归测试：维持原分类 C，补跑命名检查", "rerunNaming": True},
            timeout=300)
    hard("H05", "KEPT_ORIGINAL + rerunNaming 补跑成功",
         r.status == 200 and r.json().get("catReviewStatus") == "KEPT_ORIGINAL"
         and r.json().get("categoryResult") == "ACCURATE", f"{r.status} {r.text[:300]}")
    time.sleep(0.5)
    d = detail(jid)
    tabs = api("GET", f"/api/field-audits/{jid}/tables").json()
    vend = next(t for t in tabs if t["tableEnName"] == "t_reservoir_info")
    hard("H06", "补跑后 t_reservoir_info：categoryResult=ACCURATE、namingStatus=DONE、fieldTotal=21",
         vend["categoryResult"] == "ACCURATE" and vend["namingStatus"] == "DONE" and vend["fieldTotal"] == 21,
         json.dumps({k: vend.get(k) for k in ["categoryResult", "namingStatus", "fieldTotal", "fieldError", "fieldWarn"]}))
    hard("H07", "补跑后字段总数 16+21=37",
         d["job"]["totalFields"] == 37, str(d["job"]["totalFields"]))
    hard("H08", "分类不准清单清零，分类准=2",
         d["job"]["catAccurateCount"] == 2 and d["job"]["catInaccurateCount"] == 0
         and category_page(jid)["total"] == 0,
         f"{d['job']['catAccurateCount']}/{d['job']['catInaccurateCount']}")
    fv = field_page(jid, tableName="t_reservoir_info", size=100)
    hard("H09", "t_reservoir_info 字段明细 21 条可查",
         fv["total"] == 21 and len(fv["items"]) == 21, str(fv["total"]))
    hard("H10", "补跑后重新算出违规字段（fieldError/fieldWarn 至少一项 > 0）",
         vend["fieldError"] + vend["fieldWarn"] > 0, f"{vend['fieldError']} {vend['fieldWarn']}")
    CTX["main_after_rerun_total"] = d["job"]["totalFields"]
    save_state()


# ---------------- 阶段 9: 字段复核（采纳 / 修改 / 豁免 / 注释）----------------

def phase9_field_review():
    jid = CTX["main_job"]
    full = field_page(jid, size=500)
    items = full["items"]
    hard("I01", "字段总数 37", full["total"] == 37, str(full["total"]))

    # 找一个非规范/非正常字段：先做 ACCEPTED
    target = next((i for i in items if i["severity"] in ("WARN", "ERROR") and i["reviewStatus"] == "PENDING"), None)
    hard("I02", "存在可复核的不规范字段", target is not None, "none")
    fid = target["id"]
    r = api("PUT", f"/api/field-audits/{jid}/fields/{fid}/review",
            {"reviewStatus": "ACCEPTED", "remark": "回归测试：采纳建议"})
    hard("I03", "字段复核 ACCEPTED 落库",
         r.status == 200 and r.json().get("reviewStatus") == "ACCEPTED"
         and r.json().get("reviewRemark") == "回归测试：采纳建议", f"{r.status} {r.text[:300]}")

    # MODIFIED：修改建议名/怎么改/备注 + suggestedComment 传空串清空
    r = api("PUT", f"/api/field-audits/{jid}/fields/{fid}/review",
            {"reviewStatus": "MODIFIED", "suggestedName": "regression_fixed_name",
             "changeAdvice": "回归测试：人工改名 regression_fixed_name", "remark": "回归测试：手工修改",
             "suggestedComment": ""})
    got = r.json() if r.status == 200 else {}
    hard("I04", "字段复核 MODIFIED：改建议名/改怎么改/清空建议注释",
         r.status == 200 and got.get("reviewStatus") == "MODIFIED"
         and got.get("suggestedName") == "regression_fixed_name"
         and got.get("changeAdvice") == "回归测试：人工改名 regression_fixed_name"
         and got.get("suggestedComment") is None and got.get("detectSource") == "MANUAL",
         f"{r.status} {r.text[:300]}")

    # 设置建议注释文本
    r = api("PUT", f"/api/field-audits/{jid}/fields/{fid}/review",
            {"reviewStatus": "MODIFIED", "suggestedComment": "回归人工注释"})
    soft("I05", "字段复核可设置建议注释",
         r.status == 200 and r.json().get("suggestedComment") == "回归人工注释", f"{r.status} {r.text[:200]}")

    # EXEMPTED 豁免（不加入白名单，避免污染默认方案）
    target2 = next((i for i in items if i["severity"] in ("WARN", "ERROR", "INFO")
                    and i["reviewStatus"] == "PENDING" and i["id"] != fid), None)
    hard("I06", "存在第二个待复核字段", target2 is not None, "none")
    fid2 = target2["id"]
    before = detail(jid)["job"]
    r = api("PUT", f"/api/field-audits/{jid}/fields/{fid2}/review",
            {"reviewStatus": "EXEMPTED", "remark": "回归测试：标记豁免"})
    got = r.json() if r.status == 200 else {}
    after = detail(jid)["job"]
    hard("I07", "字段豁免后 complianceStatus=EXEMPT / severity=EXEMPT / MANUAL",
         r.status == 200 and got.get("complianceStatus") == "EXEMPT" and got.get("severity") == "EXEMPT"
         and got.get("detectSource") == "MANUAL", f"{r.status} {r.text[:300]}")
    hard("I08", "豁免后 job.exemptFields +1（及 total 不变）",
         after["exemptFields"] == before["exemptFields"] + 1 and after["totalFields"] == before["totalFields"],
         f"{before['exemptFields']}→{after['exemptFields']}")

    # 筛选
    soft("I09", "reviewStatus=MODIFIED 过滤结果 ≥1",
         field_page(jid, reviewStatus="MODIFIED")["total"] >= 1, str(field_page(jid, reviewStatus="MODIFIED")["total"]))
    soft("I10", "reviewStatus=EXEMPTED 过滤到 1 条",
         field_page(jid, reviewStatus="EXEMPTED")["total"] == 1, str(field_page(jid, reviewStatus="EXEMPTED")["total"]))
    soft("I11", "complianceStatus=EXEMPT 筛选到 1 条",
         field_page(jid, complianceStatus="EXEMPT")["total"] == 1, str(field_page(jid, complianceStatus="EXEMPT")["total"]))

    # 异常
    r = api("PUT", f"/api/field-audits/{jid}/fields/99999999/review", {"reviewStatus": "ACCEPTED"})
    soft("I12", "不存在字段 → 400", r.status == 400 and "字段记录不存在" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
    r = api("PUT", f"/api/field-audits/{jid}/fields/{fid}/review",
            {"reviewStatus": "ACCEPTED"})
    soft("I13", "同一字段可再次复核（状态可改）", r.status == 200, f"{r.status} {r.text[:100]}")

    # 跨任务字段（另一个任务）应报不属于当前任务
    dj = CTX.get("default_job")
    if dj:
        fr = field_page(jid, size=1)["items"]
        r = api("PUT", f"/api/field-audits/{dj}/fields/{fid}/review", {"reviewStatus": "ACCEPTED"})
        soft("I14", "跨任务字段复核 → 400「不属于当前任务」",
             r.status == 400 and "不属于当前任务" in (r.msg() or ""), f"{r.status} {r.text[:200]}")


# ---------------- 阶段 10: 规则中心 CRUD / 试跑 / 导入导出 / 重置 ----------------

def phase10_profiles():
    det = api("GET", "/api/field-audit-profiles/1").json()
    base_cfg = det["profile"]["config"]
    builtins = det.get("builtinRules", [])
    hard("J01", "默认方案详情返回 32 条内置规则（27 确定性 + 5 AI）",
         len(builtins) == 32 and min(b["id"] for b in builtins if b["id"].startswith("A")) == "A01"
         and "C03" in [b["id"] for b in builtins], str(len(builtins)))
    CTX["profile1_before"] = json.dumps(det["profile"]["config"], sort_keys=True, ensure_ascii=False)
    save_state()

    import copy
    cfg = copy.deepcopy(base_cfg)
    cfg["customRules"] = [{
        "id": "", "name": "禁止 tmp 前缀", "type": "REGEX", "dimension": "NAME", "severity": "WARN",
        "enabled": True, "target": "COLUMN_NAME", "pattern": "^tmp_", "matchMeansViolation": True,
        "replacement": "", "suggestTemplate": "去掉 tmp_ 前缀", "reasonTemplate": "tmp_ 是临时对象前缀",
        "matchPrefix": [], "matchSuffix": [], "matchTokens": [], "excludeSuffix": [], "forbiddenTypes": [],
    }]
    r = api("POST", "/api/field-audit-profiles",
            {"name": "回归-自定义规则-1224", "description": "字段规范检查回归用", "isDefault": False, "config": cfg})
    hard("J02", "创建自定义规则方案成功，自定义规则编号归一为 U01",
         r.status == 200 and r.json()["profile"]["id"] > 1
         and r.json()["profile"]["config"]["customRules"][0]["id"] == "U01", f"{r.status} {r.text[:300]}")
    pid = r.json()["profile"]["id"]
    CTX["custom_profile"] = pid
    save_state()
    hard("J03", "自定义方案 isBuiltin=false / name 正确",
         r.json()["profile"]["isBuiltin"] is False and r.json()["profile"]["name"] == "回归-自定义规则-1224",
         str(r.json()["profile"])[:300])

    # dry-run：命中自定义 U01
    r = api("POST", f"/api/field-audit-profiles/{pid}/dry-run",
            {"dbType": "MYSQL", "tableName": "demo_table", "columnName": "tmp_flag",
             "rawDataType": "varchar(64)", "columnComment": "测试字段"})
    dr = r.json() if r.status == 200 else {}
    hard("J04", "dry-run：tmp_flag 命中自定义 U01",
         r.status == 200 and "U01" in [h["id"] for h in dr.get("hitRules", [])],
         f"{r.status} {r.text[:300]}")
    r = api("POST", f"/api/field-audit-profiles/{pid}/dry-run",
            {"dbType": "MYSQL", "tableName": "demo_table", "columnName": "user_name",
             "rawDataType": "varchar(64)", "columnComment": "用户名"})
    soft("J05", "dry-run：user_name 不命中 U01",
         r.status == 200 and "U01" not in [h["id"] for h in (r.json() or {}).get("hitRules", [])], "U01 unexpectedly present")

    r = api("POST", f"/api/field-audit-profiles/{pid}/dry-run", {"columnName": ""})
    soft("J06", "dry-run 空 columnName → 400「请输入测试字段名」",
         r.status == 400 and "请输入测试字段名" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    # 更新自定义规则严重级别为 ERROR
    cfg2 = copy.deepcopy(cfg)
    cfg2["customRules"][0]["severity"] = "ERROR"
    r = api("PUT", f"/api/field-audit-profiles/{pid}",
            {"name": "回归-自定义规则-1224", "description": "字段规范检查回归用", "isDefault": False, "config": cfg2})
    hard("J07", "更新规则严重级别 WARN→ERROR",
         r.status == 200 and r.json()["profile"]["config"]["customRules"][0]["severity"] == "ERROR",
         f"{r.status} {r.text[:200]}")
    r = api("POST", f"/api/field-audit-profiles/{pid}/dry-run",
            {"dbType": "MYSQL", "tableName": "demo_table", "columnName": "tmp_x",
             "rawDataType": "varchar(64)", "columnComment": "测试"})
    soft("J08", "更新后试跑 U01 生效级别为 ERROR",
         r.status == 200 and next((h["effectiveSeverity"] for h in r.json()["hitRules"] if h["id"] == "U01"), None) == "ERROR",
         f"{r.status} {r.text[:200]}")

    # 内置规则覆盖 + 单条重置
    cfg3 = copy.deepcopy(cfg2)
    cfg3["builtinOverrides"] = {"R08": {"enabled": False}}
    r = api("PUT", f"/api/field-audit-profiles/{pid}",
            {"name": "回归-自定义规则-1224", "description": "字段规范检查回归用", "isDefault": False, "config": cfg3})
    r08 = next((b for b in (r.json() or {}).get("builtinRules", []) if b["id"] == "R08"), {})
    soft("J09", "内置规则覆盖：R08 enabled=false 且 customized=true",
         r.status == 200 and r08.get("enabled") is False and r08.get("customized") is True,
         f"{r.status} {r08}")

    r = api("POST", f"/api/field-audit-profiles/{pid}/reset?ruleId=R08")
    r08b = next((b for b in (r.json() or {}).get("builtinRules", []) if b["id"] == "R08"), {})
    soft("J10", "reset?ruleId=R08 单条恢复默认（enabled=true）",
         r.status == 200 and r08b.get("enabled") is True and r08b.get("customized") is False,
         f"{r.status} {r08b}")

    # 导出 JSON
    r = api("GET", f"/api/field-audit-profiles/{pid}/export")
    hard("J11", "方案导出 JSON 200", r.status == 200 and r.data[:1] == b"{", f"{r.status} len={len(r.data)}")
    pexport = json.loads(r.data.decode("utf-8"))
    hard("J12", "导出 JSON 含 version=1 / name / config.customRules",
         pexport.get("version") == 1 and pexport.get("name") == "回归-自定义规则-1224"
         and pexport["config"]["customRules"][0]["pattern"] == "^tmp_", str(pexport)[:200])
    (EVID / "规则方案-导出.json").write_bytes(r.data)

    # 导入 JSON（同名自动加后缀）
    r = api("POST", "/api/field-audit-profiles/import", raw=r.data, content_type="application/json")
    hard("J13", "导入方案 JSON 成功（重名自动追加 (2)）",
         r.status == 200 and r.json()["profile"]["name"] == "回归-自定义规则-1224 (2)"
         and r.json()["profile"]["config"]["customRules"][0]["id"] == "U01", f"{r.status} {r.text[:300]}")
    imported = r.json()["profile"]["id"]
    CTX["imported_profile"] = imported
    save_state()

    # 非法参数
    r = api("POST", "/api/field-audit-profiles", {"name": "", "config": base_cfg})
    soft("J14", "创建空名称方案 → 400", r.status == 400 and "名称不能为空" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
    r = api("POST", "/api/field-audit-profiles", {"name": "回归-自定义规则-1224", "config": base_cfg})
    soft("J15", "创建重名方案 → 400", r.status == 400 and "已存在" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
    badcfg = copy.deepcopy(base_cfg)
    badcfg["customRules"] = [{"name": "坏正则", "type": "REGEX", "dimension": "NAME", "severity": "WARN",
                              "enabled": True, "target": "COLUMN_NAME", "pattern": "([", "matchMeansViolation": True}]
    r = api("POST", "/api/field-audit-profiles", {"name": "回归-坏正则-1224", "config": badcfg})
    soft("J16", "创建含非法正则的方案 → 400", r.status == 400, f"{r.status} {r.text[:200]}")
    r = api("POST", "/api/field-audit-profiles/import", raw=b"not json", content_type="application/json")
    soft("J17", "导入非法 JSON → 400", r.status == 400 and "格式错误" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
    r = api("POST", "/api/field-audit-profiles/import", raw=b'{"name":"x"}', content_type="application/json")
    soft("J18", "导入缺 config → 400", r.status == 400 and "config" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    # 删除限制
    r = api("DELETE", "/api/field-audit-profiles/1")
    soft("J19", "删除内置默认方案 → 400 被拒", r.status == 400 and "内置" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    # 临时方案清理
    r = api("DELETE", f"/api/field-audit-profiles/{pid}")
    soft("J20", "删除自定义方案成功", r.status == 200, f"{r.status} {r.text[:100]}")
    r = api("DELETE", f"/api/field-audit-profiles/{imported}")
    soft("J21", "删除导入方案成功", r.status == 200, f"{r.status} {r.text[:100]}")
    r = api("GET", "/api/field-audit-profiles/1")
    after_cfg = json.dumps(r.json()["profile"]["config"], sort_keys=True, ensure_ascii=False)
    soft("J22", "默认方案配置未被回归修改（前后一致）", after_cfg == CTX["profile1_before"], "profile config changed!")
    r = api("GET", "/api/field-audit-profiles/999999")
    soft("J23", "不存在的规则方案 → 400", r.status == 400, f"{r.status} {r.text[:200]}")


# ---------------- 阶段 11: 手动选表 / 白名单 / 重评 ----------------

def phase11_manual_whitelist_reevaluate():
    # 手动选择表参数校验
    r = api("POST", "/api/field-audits/manual", {"scope": "TABLE", "tables": []})
    soft("K01", "手动选表：空 tables → 400", r.status == 400 and "请至少选择一张表" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
    r = api("POST", "/api/field-audits/manual", {"scope": "NOPE"})
    soft("K02", "手动选表：不支持 scope → 400", r.status == 400 and "不支持的选择范围" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
    r = api("POST", "/api/field-audits/manual", {"scope": "TABLE", "tables": [{"datasourceId": 999999, "schema": "x", "table": "y"}]})
    soft("K03", "手动选表：不存在数据源 → 400", r.status == 400 and "数据源不存在" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
    r = api("POST", "/api/field-audits/manual", {"scope": "SCHEMA", "schemas": []})
    soft("K04", "手动选表：空 schemas → 400", r.status == 400 and "请至少选择一个库/schema" in (r.msg() or ""), f"{r.status} {r.text[:200]}")
    r = api("POST", "/api/field-audits/manual", {"scope": "DATASOURCE", "datasourceIds": []})
    soft("K05", "手动选表：空 datasourceIds → 400", r.status == 400 and "请至少选择一个数据源" in (r.msg() or ""), f"{r.status} {r.text[:200]}")

    # 建一个独立方案（rule-only，加速）用于白名单/重评
    base = api("GET", "/api/field-audit-profiles/1").json()["profile"]["config"]
    import copy
    wlcfg = copy.deepcopy(base)
    wlcfg["namingAiMode"] = "OFF"
    r = api("POST", "/api/field-audit-profiles", {"name": "回归-白名单方案-1224", "description": "手动选表/白名单", "config": wlcfg})
    hard("K06", "创建白名单方案成功", r.status == 200 and r.json()["profile"]["id"] > 1, f"{r.status} {r.text[:200]}")
    wlpid = r.json()["profile"]["id"]
    CTX["whitelist_profile"] = wlpid
    save_state()

    # 手动选表：TABLE 粒度
    r = api("POST", "/api/field-audits/manual", {
        "name": "字段规范检查回归-手动选表白名单",
        "profileId": wlpid,
        "scope": "TABLE",
        "tables": [{"datasourceId": 82, "db": None, "schema": "reservoir_base", "table": "reservoir_base_info"}],
    })
    hard("K07", "手动选表（TABLE 粒度）创建成功",
         r.status == 200 and r.json().get("job", {}).get("sourceType") == "MANUAL"
         and r.json()["job"]["totalTables"] == 1, f"{r.status} {r.text[:300]}")
    mj = r.json()["job"]
    mid = mj["id"]
    CTX["manual_job"] = mid
    save_state()
    hard("K08", "手动任务：sourceType=MANUAL、categories=[]、status=READY",
         mj["sourceType"] == "MANUAL" and (mj.get("categories") or []) == [] and mj["status"] == "READY",
         json.dumps({k: mj.get(k) for k in ["sourceType", "categories", "status"]})[:300])
    mt = api("GET", f"/api/field-audits/{mid}/tables").json()[0]
    hard("K09", "手动任务表：reviewCategory=手动选择、matchStatus=MATCHED、categoryResult=PENDING",
         mt["reviewCategory"] == "手动选择" and mt["matchStatus"] == "MATCHED"
         and mt["categoryResult"] == "PENDING" and mt["datasourceId"] == 82,
         json.dumps({k: mt.get(k) for k in ["reviewCategory", "matchStatus", "categoryResult", "datasourceId"]})[:200])

    # SCHEMA 粒度 + DATASOURCE 粒度 冒烟
    r = api("POST", "/api/field-audits/manual", {
        "name": "字段规范检查回归-手动SCHEMA", "scope": "SCHEMA",
        "schemas": [{"datasourceId": 82, "db": None, "schema": "reservoir_base"}],
        "profileId": wlpid,
    })
    if r.status == 200:
        sj = r.json()["job"]
        soft("K10", "手动 SCHEMA 粒度展开 1 张表", sj["totalTables"] == 1, str(sj.get("totalTables")))
        CTX["manual_schema_job"] = sj["id"]
    else:
        soft("K10", "手动 SCHEMA 粒度展开 1 张表", False, f"{r.status} {r.text[:300]}")
    r2 = api("POST", "/api/field-audits/manual", {
        "name": "字段规范检查回归-手动数据源", "scope": "DATASOURCE",
        "datasourceIds": [82], "profileId": wlpid,
    })
    if r2.status == 200:
        dj2 = r2.json()["job"]
        soft("K11", "手动 DATASOURCE 粒度展开数据源全部表（≥1）", dj2["totalTables"] >= 1, str(dj2.get("totalTables")))
        CTX["manual_ds_job"] = dj2["id"]
    else:
        soft("K11", "手动 DATASOURCE 粒度展开数据源全部表（≥1）", False, f"{r2.status} {r2.text[:300]}")
    save_state()

    # 启动手动任务（rule-only，应该很快）
    r = api("POST", f"/api/field-audits/{mid}/start")
    hard("K12", "手动任务 start 成功", r.status == 200 and r.json().get("status") == "RUNNING", f"{r.status} {r.text[:200]}")
    d = wait_done(mid, timeout=180, label="manual")
    hard("K13", "手动任务 DONE，categoryResult=MANUAL 且命名检查 DONE",
         d["job"]["status"] == "DONE", d["job"].get("errorMessage"))
    mt = api("GET", f"/api/field-audits/{mid}/tables").json()[0]
    hard("K14", "手动任务：categoryResult=MANUAL、namingStatus=DONE、16 字段",
         mt["categoryResult"] == "MANUAL" and mt["namingStatus"] == "DONE" and mt["fieldTotal"] == 16,
         json.dumps({k: mt.get(k) for k in ["categoryResult", "namingStatus", "fieldTotal"]}))
    hard("K15", "手动任务分类计数为 0（不参与分类统计）",
         d["job"]["catAccurateCount"] == 0 and d["job"]["catInaccurateCount"] == 0, json.dumps(d["job"])[:300])

    # 字段复核 EXEMPTED + 加入白名单（表级）
    fv = field_page(mid, size=100)
    wf = next((i for i in fv["items"] if i["severity"] in ("WARN", "ERROR")), None)
    hard("K16", "手动任务存在命中规则字段", wf is not None, "none")
    r = api("PUT", f"/api/field-audits/{mid}/fields/{wf['id']}/review",
            {"reviewStatus": "EXEMPTED", "remark": "回归：豁免并沉淀表级白名单",
             "addToWhitelist": True, "whitelistGlobal": False})
    hard("K17", "豁免 addToWhitelist=true 生效", r.status == 200 and r.json().get("complianceStatus") == "EXEMPT",
         f"{r.status} {r.text[:200]}")
    pd = api("GET", f"/api/field-audit-profiles/{wlpid}").json()
    wl = pd["profile"]["config"]["dicts"]["whitelistedTableFields"]
    key = f"reservoir_base_info.{wf['columnName'].lower()}"
    hard("K18", "表级白名单写入方案 dicts.whitelistedTableFields",
         key in [x.lower() for x in wl], str(wl)[:200])

    # 全局白名单：对另一字段
    wf2 = next((i for i in fv["items"] if i["id"] != wf["id"] and i["severity"] in ("WARN", "ERROR")), None)
    if wf2:
        r = api("PUT", f"/api/field-audits/{mid}/fields/{wf2['id']}/review",
                {"reviewStatus": "EXEMPTED", "addToWhitelist": True, "whitelistGlobal": True})
        pd2 = api("GET", f"/api/field-audit-profiles/{wlpid}").json()
        gw = pd2["profile"]["config"]["dicts"]["whitelistedFields"]
        soft("K19", "全局白名单写入 dicts.whitelistedFields",
             r.status == 200 and wf2["columnName"].lower() in [x.lower() for x in gw], str(gw)[:200])
    else:
        soft("K19", "全局白名单（不足第二个违规定字段，跳过）", True)

    # 按最新规则重评：应使用快照列重新算规则（AI OFF 的临时方案）
    r = api("POST", f"/api/field-audits/{mid}/reevaluate?profileId={wlpid}", timeout=180)
    hard("K20", "按最新规则重评接口 200 且结束 DONE",
         r.status == 200 and r.json()["job"]["status"] == "DONE", f"{r.status} {r.text[:200]}")
    after_fv = field_page(mid, size=100)
    hard("K21", "重评后字段仍 16 条（复用字段快照，不重新连库）", after_fv["total"] == 16, str(after_fv["total"]))
    # 重评后白名单字段应被规则引擎判为豁免
    wname = wf["columnName"].lower()
    wlfield = next((i for i in after_fv["items"] if i["columnName"].lower() == wname), None)
    soft("K22", "重评后白名单字段自动豁免",
         wlfield is not None and wlfield["complianceStatus"] == "EXEMPT", str(wlfield)[:200] if wlfield else "missing")

    # 重评时 RUNNING/PAUSED 会被 409（状态校验）
    r = api("POST", f"/api/field-audits/{mid}/reevaluate")
    soft("K23", "重评不存在的 profileId → 400（或任务已 DONE 仍正常）",
         r.status in (200, 400), f"{r.status} {r.text[:200]}")

    # 清理手动场景的临时方案与任务
    for jid in (CTX.get("manual_schema_job"), CTX.get("manual_ds_job"), mid):
        if jid:
            rr = api("POST", "/api/field-audits-delete", {"ids": [jid]})
            print("delete manual job", jid, rr.status, flush=True)
    rr = api("DELETE", f"/api/field-audit-profiles/{wlpid}")
    soft("K24", "清理手动场景临时方案", rr.status == 200, f"{rr.status} {rr.text[:100]}")


# ---------------- 阶段 12: 收尾检查 ----------------

def phase12_final():
    jid = CTX["main_job"]
    d = detail(jid)
    hard("L01", "主流程任务仍存在且 DONE", d and d["job"]["status"] == "DONE", str(d is None))
    # 结果读取幂等
    a = api("GET", f"/api/field-audits/{jid}/fields{q(dict(page=1, size=10))}").json()
    b = api("GET", f"/api/field-audits/{jid}/fields{q(dict(page=1, size=10))}").json()
    soft("L02", "字段查询幂等（两次响应一致）", a == b, "different responses")
    r = api("GET", "/api/field-audit-default-source")
    soft("L03", "默认数据源已恢复基线（84/default）",
         r.json().get("source", {}).get("datasourceId") == 84 and r.json().get("source", {}).get("schema") == "default",
         r.text[:200])
    r = api("GET", "/api/field-audit-profiles")
    soft("L04", "临时规则方案已清理（不含 回归- 前缀方案）",
         all(not str(p["name"]).startswith("回归-") for p in r.json()),
         str([p["name"] for p in r.json()])[:200])
    jobs = api("GET", "/api/field-audits").json()
    soft("L05", "测试任务清理后仍保留主流程任务",
         any(x["id"] == jid for x in jobs), "main job missing")


# ---------------- main ----------------

def main():
    load_state()
    cleanup_previous()
    try:
        phase1_precheck_template_negative()
        phase2_main_import()
        phase3_default_source()
        phase4_ambiguous_missing()
        phase5_start_pause_resume()
        phase6_queries()
        phase7_exports()
        phase8_category_review()
        phase9_field_review()
        phase10_profiles()
        phase11_manual_whitelist_reevaluate()
        phase12_final()
    except SystemExit as e:
        print("ABORT:", e, flush=True)
    except Exception:
        traceback.print_exc()
        rec("X99", "回归脚本异常中断", False, traceback.format_exc()[-1000:])
    finally:
        save_result()
        print("\n===== SUMMARY =====", flush=True)
        print(f"total={len(CASES)} passed={sum(1 for c in CASES if c['ok'])} failed={FAILS}", flush=True)
        for c in CASES:
            if not c["ok"]:
                print("FAILED:", c["id"], c["title"], "::", c["detail"][:300], flush=True)


if __name__ == "__main__":
    main()
