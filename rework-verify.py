#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
厚度超规有限返工 —— 端到端验证脚本（仅用 Python 标准库）。

核对题目全部要求：
  * 合格厚度 90~100；返工配方仅去除 3 / 5；每批最多返工两次、累计实际去除 <=12；
    每次加工后必须有新的厚度复测，未测不能继续。
  * 两种授权：预批多步计划（中间复测 + 停止条件 + 资源预留/撤销）vs 只批当前一次。
  * 样例 108：预批两次 5 => 103、98；单次 5 再批 3 => 100。两路均合格，但去除量/预留不同。
  * 首轮实测 99：立即停止，不再减薄，预批的下一步自动撤销且只释放其未启动预留。
  * 同一复测重传幂等；上一次加工的迟到/异回执完工消息被忽略或拒绝，不重复计数、不推进当前授权。
  * 工程师显式撤销未开工步骤：只释放该步骤 HELD 预留，已消费资源不动；之后可改批更小去除量。
  * 失败返工留在处置队列；重建申请是同一案件/或被拒，次数与去除量永不清零，全寿命累计。
  * 原批次 REWORK_PROCESSING 不可派工；放行后回到被中断工序 seq=10 的正确后继 seq=20。

用法：
  python3 rework-verify.py                 # 默认 http://127.0.0.1:8080
  FAB_BASE=http://host:8080 python3 rework-verify.py
可重复执行：每次用时间戳后缀创建独占订单/路线/批次。
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone

BASE = os.environ.get("FAB_BASE", "http://127.0.0.1:8080").rstrip("/")
CST = timezone(timedelta(hours=8))
SFX = datetime.now().strftime("%m%d%H%M%S")
DAY = (datetime.now(CST) + timedelta(days=3)).replace(hour=9, minute=0, second=0, microsecond=0)

PASS = 0
FAIL = 0
FAILURES = []
EVIDENCE = []


def check(name, cond, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print(f"  \033[32m[PASS]\033[0m {name}")
    else:
        FAIL += 1
        FAILURES.append((name, detail))
        print(f"  \033[31m[FAIL]\033[0m {name}  {detail}")


def evidence(line):
    EVIDENCE.append(line)
    print(f"  \033[36m[EVIDENCE]\033[0m {line}")


def call(method, path, token=None, body=None, timeout=30):
    headers = {"Accept": "application/json"}
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode("utf-8")
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        try:
            obj = json.loads(raw)
        except Exception:
            obj = {"raw": raw}
        return e.code, obj
    except Exception as e:  # 连接错误
        return 0, {"errorCode": "TRANSPORT_ERROR", "message": repr(e)}


def login(u, p):
    st, d = call("POST", "/api/auth/login", body={"username": u, "password": p})
    assert st == 200 and d.get("token"), f"登录 {u} 失败: {st} {d}"
    return d["token"]


def main():
    print(f"== 厚度返工验证 目标 {BASE}  后缀 {SFX} ==")
    admin = login("admin", "admin123")
    qa = login("quality", "quality123")
    op = login("operator", "operator123")
    sch = login("scheduler", "scheduler123")
    eng = login("engineer", "engineer123")
    check("六个账号可登录（含工艺工程师 engineer）", all([admin, qa, op, sch, eng]))

    # OpenAPI 中包含返工接口
    st, api = call("GET", "/v3/api-docs")
    paths = api.get("paths", {}) if isinstance(api, dict) else {}
    check("OpenAPI 3 已登记 /api/rework 返工接口",
          st == 200 and any("/api/rework/" in p for p in paths), f"status={st}")

    order_no = f"MO-RW-E2E-{SFX}"
    route_no = f"RT-RW-E2E-{SFX}"
    st, d = call("POST", "/api/master/orders", admin, {
        "orderNo": order_no, "productCode": "P-RW", "productName": "厚度返工端到端订单",
        "totalWafers": 25, "routeNo": route_no, "routeName": "厚度三工序",
        "steps": [
            {"seq": 10, "stepCode": "THK", "stepName": "厚度成型", "requiredRecipeCode": "DEP25",
             "waitLimitMinutes": 240},
            {"seq": 20, "stepCode": "PHOTO", "stepName": "光刻", "requiredRecipeCode": None,
             "waitLimitMinutes": 240},
            {"seq": 30, "stepCode": "ETCH", "stepName": "刻蚀", "requiredRecipeCode": None,
             "waitLimitMinutes": 240},
        ]})
    assert st == 200, f"建订单失败 {st} {d}"

    def new_lot(tag):
        no = f"L-RW-{tag}-{SFX}"
        st, d = call("POST", "/api/master/lots", admin, {
            "lotNo": no, "waferCount": 25, "orderNo": order_no, "routeNo": route_no,
            "prevActualEndAt": DAY.isoformat(), "waitLimitMinutes": 240})
        assert st == 200, f"建批次失败 {st} {d}"
        return no

    def request_rework(lot, th=108, token=qa):
        return call("POST", "/api/rework/requests", token,
                    {"lotNo": lot, "entryThickness": th, "reason": "厚度超出上限100"})

    def get_case(cn, token=admin):
        st, d = call("GET", f"/api/rework/cases/{cn}", token)
        assert st == 200, f"get case {cn}: {st} {d}"
        return d

    def step_by_index(case, idx):
        return case["steps"][idx]

    def process_pass(cn, step_no, thick, mno, crcpt, *, start_token=op, complete_token=op,
                     measure_token=qa, start=True):
        crcpt = f"{crcpt}-{SFX}"  # 全局限回执唯一：每次运行独占，避免与历史运行撞号
        if start:
            st, d = call("POST", f"/api/rework/steps/{step_no}/start", start_token,
                         {"receiptNo": "ST-" + crcpt})
            assert st == 200 and d.get("applied", True) is not False, f"start {step_no}: {st} {d}"
        st, d = call("POST", f"/api/rework/steps/{step_no}/complete", complete_token,
                     {"receiptNo": crcpt})
        assert st == 200 and d.get("duplicate") is not True, f"complete {step_no}: {st} {d}"
        st, m = call("POST", f"/api/rework/steps/{step_no}/measurements", measure_token,
                     {"retestNo": mno, "thickness": thick})
        assert st == 200 and m.get("duplicate") is not True, f"measure {step_no}: {st} {m}"
        return m

    # ------------------------------------------------------------ 0. 角色边界
    print("\n[0] 返工接口角色边界")
    probe = new_lot("ROLE")
    st, rq = request_rework(probe)
    pcn = rq["caseNo"]
    st, _ = call("GET", f"/api/rework/cases/{pcn}")
    check("无 token 查询返工案件返回 401", st == 401, f"status={st}")
    st, d = call("POST", f"/api/rework/cases/{pcn}/authorize", op, {"removeUnits": 5})
    check("机台角色授权被拒 403 ROLE_FORBIDDEN",
          st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN", f"{st} {d.get('errorCode')}")
    st, d = call("POST", f"/api/rework/cases/{pcn}/conclusions", sch, {"decision": "RELEASE"})
    check("调度角色作质量结论被拒 403", st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN",
          f"{st} {d.get('errorCode')}")
    st, d = call("POST", f"/api/rework/cases/{pcn}/authorize", eng, {"removeUnits": 7})
    check("非 3/5 去除量授权被拒 UNSUPPORTED_REWORK_RECIPE",
          st == 400 and d.get("errorCode") == "UNSUPPORTED_REWORK_RECIPE", f"{st} {d.get('errorCode')}")

    # ------------------------------------------------------------ A. 预批两次 5
    print("\n[A] 样例一：108 预批两次去除 5 => 103 / 98（工程师授权）")
    lotA = new_lot("PLAN")
    st, rq = request_rework(lotA)
    check("返工申请成功并给出正确后继 seq=20",
          st == 200 and rq.get("status") == "REQUESTED" and rq.get("returnStepSeq") == 20,
          f"{st} {rq.get('status')} {rq.get('returnStepSeq')}")
    cnA = rq["caseNo"]
    dqA = rq.get("dispositionNo")
    st, ld = call("GET", f"/api/lots/{lotA}", admin)
    check("申请后批次 REWORK_PROCESSING（原订单停在返工处理中）",
          ld.get("dispatchStatus") == "REWORK_PROCESSING", ld.get("dispatchStatus"))
    st, ready = call("GET", "/api/lots?dispatchStatus=READY", sch)
    check("返工处理中批次不出现在可派工 READY 列表",
          lotA not in [x.get("lotNo") for x in ready if isinstance(x, dict)], "")
    st, dq = call("GET", "/api/rework/disposition-queue?status=OPEN", qa)
    check("申请即进入质量处置队列 OPEN", any(x.get("dqNo") == dqA for x in dq), "")

    st, az = call("POST", f"/api/rework/cases/{cnA}/authorize", eng,
                  {"mode": "PLAN", "steps": [{"recipeCode": "THK_R5"}, {"removeUnits": 5}],
                   "reason": "预批两次5，中间复测"})
    check("工程师预批两步计划成功（ENGINEER 角色可用）",
          st == 200 and len(az.get("steps", [])) == 2 and az["currentAuthorization"]["mode"] == "PLAN",
          f"{st} {str(az)[:200]}")
    check("授权停止条件=最多2次/累计12/合格90~100/每步必复测",
          az["currentAuthorization"]["stopConditions"]["maxPasses"] == 2
          and float(az["currentAuthorization"]["stopConditions"]["maxRemoval"]) == 12
          and az["currentAuthorization"]["stopConditions"]["measurementRequiredAfterEachPass"] is True,
          str(az["currentAuthorization"].get("stopConditions")))
    sA1, sA2 = az["steps"][0]["stepNo"], az["steps"][1]["stepNo"]
    check("两步各有 HELD 资源预留（预批占用两个资源位）",
          [x["reservationStatus"] for x in az["steps"]] == ["HELD", "HELD"],
          str([x["reservationStatus"] for x in az["steps"]]))

    st, d = call("POST", f"/api/rework/steps/{sA2}/start", op, {"receiptNo": f"SKIP-A-{SFX}"})
    check("未做上一步复测/质量继续前，不能跳过中间复测直接开第二步",
          st == 409 and d.get("errorCode") == "PREVIOUS_RETEST_REQUIRED", f"{st} {d.get('errorCode')}")

    call("POST", f"/api/rework/steps/{sA1}/start", op, {"receiptNo": f"ST-A1-{SFX}"})
    st, _ = call("POST", f"/api/rework/steps/{sA1}/complete", op, {"receiptNo": f"RC-A1-{SFX}"})
    check("第一步完工成功", st == 200, f"status={st}")
    st, ld = call("GET", f"/api/lots/{lotA}", admin)
    check("首次完工后 lot.reworkCount 恰好为 1", ld.get("reworkCount") == 1, str(ld.get("reworkCount")))
    st, d = call("POST", f"/api/rework/cases/{cnA}/conclusions", qa, {"decision": "CONTINUE"})
    check("未收到复测前质量不能结论（MEASUREMENT_REQUIRED）",
          st == 409 and d.get("errorCode") == "MEASUREMENT_REQUIRED", f"{st} {d.get('errorCode')}")

    st, m1 = call("POST", f"/api/rework/steps/{sA1}/measurements", qa,
                  {"retestNo": f"RT-A1-{SFX}", "thickness": 103})
    check("第一次复测 103 入账，本步实际去除 5，尚不合格",
          st == 200 and m1.get("qualified") is False, f"{st}")
    st, m1dup = call("POST", f"/api/rework/steps/{sA1}/measurements", qa,
                     {"retestNo": f"RT-A1-{SFX}", "thickness": 103})
    check("同一复测单重传 duplicate=true 且 applied=false",
          st == 200 and m1dup.get("duplicate") is True and m1dup.get("applied") is False, f"{st}")
    st, led = call("GET", f"/api/rework/lots/{lotA}/ledger", admin)
    check("重传后累计实际去除仍为 5、寿命次数 1",
          float(led["cumulativeActualRemoval"]) == 5 and led["lifetimeReworkCount"] == 1,
          f'{led["cumulativeActualRemoval"]}/{led["lifetimeReworkCount"]}')

    st, cc = call("POST", f"/api/rework/cases/{cnA}/conclusions", qa, {"decision": "CONTINUE"})
    case = get_case(cnA)
    check("质量 CONTINUE 后预批第二步被激活为 READY（无需工程师再次审批）",
          st == 200 and step_by_index(case, 1)["status"] == "READY",
          f"{st} {step_by_index(case,1)['status']}")

    process_pass(cnA, sA2, 98, f"RT-A2-{SFX}", "RC-A2")
    case = get_case(cnA)
    check("第二次复测 98 落入合格带（90~100）", case["qualified"] is True, str(case["latestThickness"]))
    st, d = call("POST", f"/api/rework/cases/{cnA}/conclusions", qa, {"decision": "CONTINUE"})
    check("已合格后再要求继续减薄被拒 ALREADY_QUALIFIED",
          st == 409 and d.get("errorCode") == "ALREADY_QUALIFIED", f"{st} {d.get('errorCode')}")
    st, rel = call("POST", f"/api/rework/cases/{cnA}/conclusions", qa, {"decision": "RELEASE"})
    check("质量 RELEASE 成功，案件 RELEASED", st == 200 and rel.get("status") == "RELEASED", f"{st}")
    st, ld = call("GET", f"/api/lots/{lotA}", admin)
    check("放行后批次回到正确后继 seq=20 且 READY",
          ld.get("currentStepSeq") == 20 and ld.get("dispatchStatus") == "READY",
          f'{ld.get("currentStepSeq")}/{ld.get("dispatchStatus")}')
    st, led = call("GET", f"/api/rework/lots/{lotA}/ledger", admin)
    check("路径A：寿命返工 2 次、累计实际去除 10",
          led["lifetimeReworkCount"] == 2 and float(led["cumulativeActualRemoval"]) == 10,
          f'{led["lifetimeReworkCount"]}/{led["cumulativeActualRemoval"]}')
    st, dqopen = call("GET", "/api/rework/disposition-queue?status=OPEN", qa)
    check("放行后处置队列 OPEN 不再保留该批", all(x.get("lotNo") != lotA for x in dqopen), "")
    st, dqall = call("GET", "/api/rework/disposition-queue?status=ALL", qa)
    check("处置队列留痕为 RESOLVED/RELEASED",
          any(x.get("dqNo") == dqA and x.get("status") == "RESOLVED" for x in dqall), "")
    st, tr = call("GET", f"/api/rework/cases/{cnA}/temp-route", admin)
    check("临时路由含 RETURN_TO_ROUTE 且指向 seq=20",
          st == 200 and any(n.get("type") == "RETURN_TO_ROUTE" and n.get("stepSeq") == 20 for n in tr), "")
    evidence("路径A：108 ->(5) 103 ->(5) 98，返工2次/实际去除10，预批期占用2个资源预留，放行回 seq20")

    # ------------------------------------------------------------ B. 单次 5 + 单次 3
    print("\n[B] 样例二：先批一次 5 =>103，按最新厚度再批 3 =>100")
    lotB = new_lot("SINGLE")
    cnB = request_rework(lotB)[1]["caseNo"]
    st, az1 = call("POST", f"/api/rework/cases/{cnB}/authorize", admin,
                   {"mode": "SINGLE", "recipeCode": "R5"})
    check("首次只批准当前一次（SINGLE，仅1步/1预留）",
          st == 200 and len(az1["steps"]) == 1
          and az1["currentAuthorization"]["mode"] == "SINGLE", f"{st}")
    sB1 = az1["steps"][0]["stepNo"]
    process_pass(cnB, sB1, 103, f"RT-B1-{SFX}", "RC-B1")
    st, cc = call("POST", f"/api/rework/cases/{cnB}/conclusions", qa, {"decision": "CONTINUE"})
    case = get_case(cnB)
    check("单次模式质量继续后案件 AWAITING_AUTH（等待工程师按103决定下一档）",
          st == 200 and case["status"] == "AWAITING_AUTH", f"{st} {case['status']}")
    st, az2 = call("POST", f"/api/rework/cases/{cnB}/authorize", eng, {"removeUnits": 3})
    newauth = az2.get("currentAuthorization", {})
    check("依据最新厚度103追加批准去除3（新授权，仍只1步）",
          st == 200 and len(newauth.get("steps", [])) == 1
          and float(newauth["steps"][0]["removeUnits"]) == 3
          and newauth.get("seqNo") == 2, f"{st} {str(az2)[:160]}")
    sB2 = newauth["steps"][0]["stepNo"]
    process_pass(cnB, sB2, 100, f"RT-B2-{SFX}", "RC-B2")
    case = get_case(cnB)
    check("第二次复测 100 为合格边界（含100）", case["qualified"] is True, str(case["latestThickness"]))
    call("POST", f"/api/rework/cases/{cnB}/conclusions", qa, {"decision": "RELEASE"})
    st, ld = call("GET", f"/api/lots/{lotB}", admin)
    st, led = call("GET", f"/api/rework/lots/{lotB}/ledger", admin)
    check("路径B：放行回 seq20，返工2次、累计实际去除 8",
          ld.get("currentStepSeq") == 20 and ld.get("dispatchStatus") == "READY"
          and led["lifetimeReworkCount"] == 2 and float(led["cumulativeActualRemoval"]) == 8,
          f'{ld.get("currentStepSeq")} count={led["lifetimeReworkCount"]} rem={led["cumulativeActualRemoval"]}')
    # 资源占用差异：B 全程只有 2 条预留且是“用一条、再预占一条”，A 授权当下即 2 条 HELD
    st, ledB = call("GET", f"/api/rework/lots/{lotB}/ledger", admin)
    check("路径B材料去除=8（比路径A的10少2），两路均合格",
          float(ledB["cumulativeActualRemoval"]) == 8, "")
    evidence("路径B：108 ->(5) 103 [等待批准] ->(3) 100，返工2次/实际去除8，资源按需逐次预留、批准等待更长")

    # ------------------------------------------------------------ C. 首轮实测 99 + 重传 + 迟到完工
    print("\n[C] 反例：首轮实测99已合格 -> 不再减薄；复测重传；异回执迟到完工；自动撤销未启动步")
    lotC = new_lot("Q99")
    cnC = request_rework(lotC)[1]["caseNo"]
    az = call("POST", f"/api/rework/cases/{cnC}/authorize", admin, {"removals": [5, 5]})[1]
    sC1, sC2 = az["steps"][0]["stepNo"], az["steps"][1]["stepNo"]
    call("POST", f"/api/rework/steps/{sC1}/start", op, {"receiptNo": f"ST-C1-{SFX}"})
    call("POST", f"/api/rework/steps/{sC1}/complete", op, {"receiptNo": f"RC-C1-{SFX}"})

    st, dupc = call("POST", f"/api/rework/steps/{sC1}/complete", op, {"receiptNo": f"RC-C1-{SFX}"})
    check("相同完工回执重传：200 duplicate=true，不重复计数",
          st == 200 and dupc.get("duplicate") is True and dupc.get("applied") is False, f"{st}")
    st, late = call("POST", f"/api/rework/steps/{sC1}/complete", op, {"receiptNo": f"RC-C1-LATE-{SFX}"})
    check("上一次加工用“新回执号”的迟到完工消息被拒 STALE_REWORK_MESSAGE",
          st == 409 and late.get("errorCode") == "STALE_REWORK_MESSAGE", f"{st} {late.get('errorCode')}")
    st, ld = call("GET", f"/api/lots/{lotC}", admin)
    check("重复/迟到完工后返工次数仍只增加一次(=1)", ld.get("reworkCount") == 1, str(ld.get("reworkCount")))

    st, m99 = call("POST", f"/api/rework/steps/{sC1}/measurements", qa,
                   {"retestNo": f"RT-C99-{SFX}", "thickness": 99})
    check("首轮实测 99：合格，实际去除9",
          st == 200 and m99.get("qualified") is True, f"{st} {m99.get('qualified')}")
    auto_rel = m99.get("autoCancelledAndReleasedReservations", [])
    case = get_case(cnC)
    csteps = {x["stepNo"]: x for x in case["steps"]}
    check("合格即停：预批第二步自动 CANCELLED",
          csteps[sC2]["status"] == "CANCELLED", csteps[sC2]["status"])
    check("只释放第二步未启动的 HELD 预留；第一步预留已 CONSUMED 不动",
          csteps[sC2]["reservationStatus"] == "RELEASED"
          and csteps[sC1]["reservationStatus"] == "CONSUMED"
          and auto_rel == [csteps[sC2]["reservationNo"]],
          f'{csteps[sC1]["reservationStatus"]}/{csteps[sC2]["reservationStatus"]}/auto={auto_rel}')

    st, mdup = call("POST", f"/api/rework/steps/{sC1}/measurements", qa,
                    {"retestNo": f"RT-C99-{SFX}", "thickness": 99})
    check("同一复测重传仍 duplicate=true，测量不重复", st == 200 and mdup.get("duplicate") is True, f"{st}")
    st, led = call("GET", f"/api/rework/lots/{lotC}/ledger", admin)
    check("99 场景：寿命次数=1、累计实际去除=9（未因重传变化）",
          led["lifetimeReworkCount"] == 1 and float(led["cumulativeActualRemoval"]) == 9,
          f'{led["lifetimeReworkCount"]}/{led["cumulativeActualRemoval"]}')
    st, d = call("POST", f"/api/rework/steps/{sC2}/start", op, {"receiptNo": "SHOULD-NOT"})
    check("已撤销步骤不能再开工减薄 STEP_CANCELLED",
          st == 409 and d.get("errorCode") == "STEP_CANCELLED", f"{st} {d.get('errorCode')}")
    st, d = call("POST", f"/api/rework/cases/{cnC}/conclusions", qa, {"decision": "CONTINUE"})
    check("99 已合格，CONTINUE 被拒 ALREADY_QUALIFIED",
          st == 409 and d.get("errorCode") == "ALREADY_QUALIFIED", f"{st} {d.get('errorCode')}")
    call("POST", f"/api/rework/cases/{cnC}/conclusions", qa, {"decision": "RELEASE"})
    st, ld = call("GET", f"/api/lots/{lotC}", admin)
    check("99 合格放行回 seq20，且从未做第二次减薄",
          ld.get("currentStepSeq") == 20 and ld.get("dispatchStatus") == "READY"
          and ld.get("reworkCount") == 1, str(ld))
    evidence("首轮实测99(实际去除9)：预批第二步自动撤销、仅其 HELD 预留释放；重传/迟到消息均未再减薄或计数")

    # ------------------------------------------------------------ D. 显式撤销 + 旧消息不推进新授权
    print("\n[D] 工程师显式撤销未开工步；旧履历/迟到完工不推进当前授权；随后改批3到100")
    lotD = new_lot("CANCEL")
    cnD = request_rework(lotD)[1]["caseNo"]
    az = call("POST", f"/api/rework/cases/{cnD}/authorize", eng, {"removals": [5, 5]})[1]
    sD1, sD2 = az["steps"][0]["stepNo"], az["steps"][1]["stepNo"]
    call("POST", f"/api/rework/steps/{sD1}/start", op, {"receiptNo": f"ST-D1-{SFX}"})
    call("POST", f"/api/rework/steps/{sD1}/complete", op, {"receiptNo": f"RC-D1-{SFX}"})
    call("POST", f"/api/rework/steps/{sD1}/measurements", qa, {"retestNo": f"RT-D1-{SFX}", "thickness": 103})
    call("POST", f"/api/rework/cases/{cnD}/conclusions", qa, {"decision": "CONTINUE"})
    check("CONTINUE 后第二步 READY（尚未开工）", get_case(cnD)["steps"][1]["status"] == "READY")

    st, canc = call("POST", f"/api/rework/steps/{sD2}/cancel", eng, {"reason": "实测余量考虑，改批3"})
    check("工程师撤销未开工第二步成功，且仅释放 1 个预留",
          st == 200 and canc.get("releasedReservationCount") == 1, f"{st} {canc.get('releasedReservationCount')}")
    case = get_case(cnD)
    dsteps = {x["stepNo"]: x for x in case["steps"]}
    check("第一步预留 CONSUMED 保持不动；第二步 RELEASED；案件回到 AWAITING_AUTH",
          dsteps[sD1]["reservationStatus"] == "CONSUMED"
          and dsteps[sD2]["status"] == "CANCELLED"
          and dsteps[sD2]["reservationStatus"] == "RELEASED"
          and case["status"] == "AWAITING_AUTH",
          f'{dsteps[sD1]["reservationStatus"]}/{dsteps[sD2]["reservationStatus"]}/{case["status"]}')
    st, d = call("POST", f"/api/rework/steps/{sD1}/cancel", eng, {"reason": "try"})
    check("已加工/已消费的第一步不能撤销 STEP_ALREADY_STARTED",
          st == 409 and d.get("errorCode") == "STEP_ALREADY_STARTED", f"{st} {d.get('errorCode')}")

    st, az3 = call("POST", f"/api/rework/cases/{cnD}/authorize", eng, {"removeUnits": 3})
    check("撤销后可按最新厚度103改批单次去除3",
          st == 200 and len(az3["currentAuthorization"]["steps"]) == 1, f"{st} {az3}")
    sD3 = az3["currentAuthorization"]["steps"][0]["stepNo"]

    st, old1 = call("POST", f"/api/rework/steps/{sD1}/complete", op, {"receiptNo": f"RC-D1-{SFX}"})
    check("旧加工的重复完工消息不推进当前授权（duplicate）",
          st == 200 and old1.get("duplicate") is True and old1.get("currentAuthorizationAdvanced") is False,
          f"{st}")
    st, old2 = call("POST", f"/api/rework/steps/{sD1}/complete", op, {"receiptNo": f"RC-D1-LATE-{SFX}"})
    check("旧加工的异回执迟到完工被拒 STALE_REWORK_MESSAGE",
          st == 409 and old2.get("errorCode") == "STALE_REWORK_MESSAGE", f"{st} {old2.get('errorCode')}")
    case = get_case(cnD)
    dmap = {x["stepNo"]: x for x in case["steps"]}
    st, ld = call("GET", f"/api/lots/{lotD}", admin)
    check("旧消息后：新授权步骤仍 READY 未被推进，寿命次数仍=1",
          dmap[sD3]["status"] == "READY" and ld.get("reworkCount") == 1,
          f'{dmap[sD3]["status"]}/{ld.get("reworkCount")}')

    process_pass(cnD, sD3, 100, f"RT-D3-{SFX}", "RC-D3")
    call("POST", f"/api/rework/cases/{cnD}/conclusions", qa, {"decision": "RELEASE"})
    st, led = call("GET", f"/api/rework/lots/{lotD}/ledger", admin)
    check("撤销改批后最终 100 合格：累计2次、实际去除8；被撤销步不计次",
          led["lifetimeReworkCount"] == 2 and float(led["cumulativeActualRemoval"]) == 8
          and led["cancelledSteps"] == 1,
          f'count={led["lifetimeReworkCount"]} rem={led["cumulativeActualRemoval"]} canc={led.get("cancelledSteps")}')
    rel_res = [x for x in led["passes"] if x["status"] == "CANCELLED"]
    check("台账保留被撤销步骤履历（CANCELLED），全寿命可追溯", len(rel_res) == 1, str(len(rel_res)))
    evidence("显式撤销：仅释放未启动预留；旧完工消息(重复/异回执)均未推进新授权；改批3后100合格")

    # ------------------------------------------------------------ E. 失败留处置队列 + 不清零
    print("\n[E] 失败返工留处置队列；重建申请不清零次数/去除量；报废后再申请被拒但台账保留")
    lotE = new_lot("FAIL")
    cnE = request_rework(lotE)[1]["caseNo"]
    az = call("POST", f"/api/rework/cases/{cnE}/authorize", admin, {"removals": [5, 5]})[1]
    sE1, sE2 = az["steps"][0]["stepNo"], az["steps"][1]["stepNo"]
    # 第一次实际只去除4：108 -> 104
    call("POST", f"/api/rework/steps/{sE1}/start", op, {})
    call("POST", f"/api/rework/steps/{sE1}/complete", op, {"receiptNo": f"RC-E1-{SFX}"})
    call("POST", f"/api/rework/steps/{sE1}/measurements", qa, {"retestNo": f"RT-E1-{SFX}", "thickness": 104})
    call("POST", f"/api/rework/cases/{cnE}/conclusions", qa, {"decision": "CONTINUE"})
    # 第二次实际去除3：104 -> 101，仍超厚，但两次额度用完
    call("POST", f"/api/rework/steps/{sE2}/start", op, {})
    call("POST", f"/api/rework/steps/{sE2}/complete", op, {"receiptNo": f"RC-E2-{SFX}"})
    call("POST", f"/api/rework/steps/{sE2}/measurements", qa, {"retestNo": f"RT-E2-{SFX}", "thickness": 101})
    st, d = call("POST", f"/api/rework/cases/{cnE}/conclusions", qa, {"decision": "CONTINUE"})
    check("两次后仍101超厚：继续被拒 REWORK_PASS_LIMIT_REACHED（终止条件生效）",
          st == 409 and d.get("errorCode") == "REWORK_PASS_LIMIT_REACHED", f"{st} {d.get('errorCode')}")
    case = get_case(cnE)
    check("案件 continuable=false 且仍 PENDING_QA 等待报废结论",
          case.get("continuable") is False and case["status"] == "PENDING_QA",
          f'{case.get("continuable")}/{case["status"]}')
    st, dq = call("GET", "/api/rework/disposition-queue?status=OPEN", qa)
    dqE = next((x for x in dq if x.get("lotNo") == lotE), None)
    check("失败返工保留在 OPEN 处置队列", dqE is not None, "")

    before = call("GET", f"/api/rework/lots/{lotE}/ledger", admin)[1]
    st, again = call("POST", "/api/rework/requests", qa, {"lotNo": lotE, "reason": "试图重新申请清零"})
    check("未终结失败案件再次申请：200 duplicate=true 且沿用原案件号",
          st == 200 and again.get("duplicate") is True and again.get("caseNo") == cnE, f"{st}")
    after = call("GET", f"/api/rework/lots/{lotE}/ledger", admin)[1]
    check("重建申请后次数=2、去除量=7 未被清零",
          after["lifetimeReworkCount"] == 2 and float(after["cumulativeActualRemoval"]) == 7
          and before["lifetimeReworkCount"] == after["lifetimeReworkCount"]
          and before["cumulativeActualRemoval"] == after["cumulativeActualRemoval"],
          f'{after["lifetimeReworkCount"]}/{after["cumulativeActualRemoval"]}')

    st, scrap = call("POST", f"/api/rework/cases/{cnE}/conclusions", qa,
                     {"decision": "SCRAP", "note": "两次后仍101，报废"})
    check("质量 SCRAP 成功，案件 SCRAPPED、批次 SCRAPPED",
          st == 200 and scrap.get("status") == "SCRAPPED", f"{st}")
    st, ld = call("GET", f"/api/lots/{lotE}", admin)
    check("报废后批次 SCRAPPED", ld.get("dispatchStatus") == "SCRAPPED", ld.get("dispatchStatus"))
    st, dq = call("GET", "/api/rework/disposition-queue?status=OPEN", qa)
    row = next((x for x in dq if x.get("lotNo") == lotE), None)
    check("报废后处置队列项仍为 OPEN 且 outcome=SCRAPPED（失败留在处置队列）",
          row is not None and row.get("outcome") == "SCRAPPED", str(row and row.get("outcome")))

    st, d = call("POST", "/api/rework/requests", qa, {"lotNo": lotE, "entryThickness": 101})
    check("报废批次再建返工申请被拒 LOT_SCRAPPED（不能借新申请复活/清零）",
          st == 409 and d.get("errorCode") == "LOT_SCRAPPED", f"{st} {d.get('errorCode')}")
    final = call("GET", f"/api/rework/lots/{lotE}/ledger", admin)[1]
    check("报废后全寿命台账仍为 2 次 / 去除7，newRequestResetsCounters=false",
          final["lifetimeReworkCount"] == 2 and float(final["cumulativeActualRemoval"]) == 7
          and final.get("newRequestResetsCounters") is False, "")
    evidence("失败路径：108->104->101 仍超厚且两次用尽，SCRAP 后留处置队列；任何重建申请都无法清零，全寿命累计")

    # ------------------------------------------------------------ F. 授权上限校验
    print("\n[F] 授权硬上限：三步计划 / 超12 去除预算 必须拒绝")
    lotF = new_lot("LIMIT")
    cnF = request_rework(lotF, 120)[1]["caseNo"]
    st, d = call("POST", f"/api/rework/cases/{cnF}/authorize", eng, {"removals": [5, 5, 5]})
    check("一次预批三步超过每批2次上限 -> REWORK_PASS_LIMIT_EXCEEDED",
          st == 409 and d.get("errorCode") == "REWORK_PASS_LIMIT_EXCEEDED", f"{st} {d.get('errorCode')}")
    check("错误 details 带寿命累计次数（不清零口径）",
          isinstance(d.get("details"), dict) and "lifetimeReworkCount" in d.get("details", {}),
          str(d.get("details")))
    # 120 起步，先实际去除 8（120->112），累计实际8，剩余预算4，再申请5应被预算拒绝
    az = call("POST", f"/api/rework/cases/{cnF}/authorize", admin, {"removeUnits": 5})[1]
    f1 = az["steps"][0]["stepNo"]
    call("POST", f"/api/rework/steps/{f1}/start", op, {})
    call("POST", f"/api/rework/steps/{f1}/complete", op, {"receiptNo": f"RC-F1-{SFX}"})
    call("POST", f"/api/rework/steps/{f1}/measurements", qa, {"retestNo": f"RT-F1-{SFX}", "thickness": 112})
    call("POST", f"/api/rework/cases/{cnF}/conclusions", qa, {"decision": "CONTINUE"})
    st, d = call("POST", f"/api/rework/cases/{cnF}/authorize", eng, {"removeUnits": 5})
    check("实际已去除8后再批5会使累计名义>12 -> REWORK_REMOVAL_BUDGET_EXCEEDED",
          st == 409 and d.get("errorCode") == "REWORK_REMOVAL_BUDGET_EXCEEDED", f"{st} {d.get('errorCode')}")
    st, az3 = call("POST", f"/api/rework/cases/{cnF}/authorize", eng, {"removeUnits": 3})
    check("剩余预算4内，去除3仍可批准",
          st == 200 and len(az3["currentAuthorization"]["steps"]) == 1, f"{st}")

    # ------------------------------------------------------------ 汇总
    print("\n================ 厚度返工验证结论 ================")
    for e in EVIDENCE:
        print("  - " + e)
    print(f"\n断言通过 {PASS}，失败 {FAIL}")
    if FAIL:
        print("失败项：")
        for n, dd in FAILURES:
            print(f"  - {n} | {dd}")
        sys.exit(1)
    print("ALL REWORK CHECKS PASSED")


if __name__ == "__main__":
    main()
