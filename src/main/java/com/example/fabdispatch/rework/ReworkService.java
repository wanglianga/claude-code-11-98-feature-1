package com.example.fabdispatch.rework;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.domain.Lot;
import com.example.fabdispatch.domain.RouteStep;
import com.example.fabdispatch.todo.TodoService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.example.fabdispatch.rework.ReworkRules.GOOD_MAX;
import static com.example.fabdispatch.rework.ReworkRules.GOOD_MIN;
import static com.example.fabdispatch.rework.ReworkRules.MAX_PASSES;
import static com.example.fabdispatch.rework.ReworkRules.MAX_REMOVAL;
import static com.example.fabdispatch.rework.ReworkRules.asDecimal;
import static com.example.fabdispatch.rework.ReworkRules.firstDecimal;
import static com.example.fabdispatch.rework.ReworkRules.firstString;
import static com.example.fabdispatch.rework.ReworkRules.isQualified;
import static com.example.fabdispatch.rework.ReworkRules.normalizeRemoveUnits;
import static com.example.fabdispatch.rework.ReworkRules.recipeCodeFor;

/**
 * 厚度超规有限返工的核心领域服务。
 *
 * <p>关键不变量（全部在批次寿命口径上累计，新建返工申请不清零）：
 * <ol>
 *   <li>每批最多实际返工 {@value ReworkRules#MAX_PASSES} 次；</li>
 *   <li>累计“实际”去除量 ≤ {@value ReworkRules#MAX_REMOVAL}；</li>
 *   <li>只有去除 3 / 5 两档配方；</li>
 *   <li>每步完工后必须收到新的厚度复测，质量结论 CONTINUE 后才能消费下一步；</li>
 *   <li>厚度已落入 90~100 合格带后，任何继续减薄/再授权都被拒绝；</li>
 *   <li>机台只能把授权内的步骤从 READY 推进一次，重复/迟到消息不重复计数、不推进当前授权；</li>
 *   <li>撤销只作用于“尚未开工”的步骤，且只释放仍处于 HELD 的预留资源。</li>
 * </ol>
 */
@Service
public class ReworkService {

    private final MasterDataDao dao;
    private final Ids ids;
    private final TodoService todoService;

    public ReworkService(MasterDataDao dao, Ids ids, TodoService todoService) {
        this.dao = dao;
        this.ids = ids;
        this.todoService = todoService;
    }

    // ======================================================================
    // 1) 返工申请
    // ======================================================================

    @Transactional
    public Map<String, Object> createRequest(Map<String, Object> body, Actor actor) {
        body = ReworkRules.mergeNested(body);
        String lotNo = firstString(body, List.of("lotNo", "lot_no", "lot"));
        if (lotNo == null) {
            throw ApiException.badRequest("LOT_NO_REQUIRED", "返工申请必须提供 lotNo");
        }
        Lot lot = lockLot(lotNo);

        // 已存在未终结案件：幂等返回同一案件，绝不新建以“清零”次数/去除量。
        Map<String, Object> open = findOpenCase(lot.id());
        if (open != null) {
            Map<String, Object> view = caseView((String) open.get("case_no"));
            view.put("duplicate", true);
            view.put("message", "该批次已有进行中/待处置的返工案件，沿用原案件，寿命次数与去除量不变");
            return view;
        }
        if ("SCRAPPED".equals(lot.dispatchStatus())) {
            throw limitWithTotals(lot, "LOT_SCRAPPED", "批次已报废，不能再发起返工申请；寿命返工记录仍累计保留");
        }
        if ("COMPLETED".equals(lot.dispatchStatus())) {
            throw ApiException.conflict("LOT_COMPLETED", "批次已完工，不能再发起返工申请");
        }
        if ("CONFIRMED".equals(lot.dispatchStatus()) || "IN_RUN".equals(lot.dispatchStatus())
                || "PAUSED_HELD".equals(lot.dispatchStatus())) {
            throw ApiException.conflict("LOT_BUSY_DISPATCH",
                    "批次当前派工状态为 " + lot.dispatchStatus() + "，请先完成或处置当前炉次后再发起厚度返工");
        }

        BigDecimal thickness = firstDecimal(body, List.of(
                "entryThickness", "thickness", "measuredThickness", "currentThickness", "value", "initialThickness"));
        if (thickness == null) {
            thickness = asDecimal(queryScalar(
                    "SELECT latest_thickness FROM lot WHERE id=?", lot.id()));
        }
        if (thickness == null) {
            throw ApiException.badRequest("THICKNESS_REQUIRED",
                    "必须提供超规厚度 entryThickness（如 108），或先在批次上记录 latestThickness");
        }

        int interruptedSeq = resolveInterruptedSeq(body, lot);
        Integer returnSeq = null;
        String returnName = null;
        if (lot.routeId() != null) {
            RouteStep ret = dao.nextStep(lot.routeId(), interruptedSeq).orElse(null);
            if (ret != null) {
                returnSeq = ret.seq();
                returnName = ret.stepName();
            }
        }

        String caseNo = ids.next("RWC");
        String dqNo = ids.next("DPQ");
        String reason = firstString(body, List.of("reason", "note", "cause"));
        dao.jdbc().update(
                "INSERT INTO rework_case(case_no, lot_id, lot_no, interrupted_step_seq, return_step_seq, " +
                        "return_step_name, entry_thickness, latest_thickness, status, reason, requested_by, " +
                        "disposition_no) VALUES (?,?,?,?,?,?,?,?,'REQUESTED',?,?,?)",
                caseNo, lot.id(), lotNo, interruptedSeq, returnSeq, returnName,
                thickness, thickness, reason, actor.displayName(), dqNo);

        // 原订单/批次停在“返工处理中”，不可再被派工。
        dao.jdbc().update(
                "UPDATE lot SET dispatch_status='REWORK_PROCESSING', initial_thickness=COALESCE(initial_thickness,?), " +
                        "latest_thickness=?, updated_at=now() WHERE id=?",
                thickness, thickness, lot.id());
        touchOrderProgress(lot.id());

        dao.jdbc().update(
                "INSERT INTO disposition_item(dq_no, lot_id, lot_no, case_no, reason_code, title, detail) " +
                        "VALUES (?,?,?,?, 'THICKNESS_OUT_OF_SPEC', ?, ?)",
                dqNo, lot.id(), lotNo, caseNo,
                "厚度超规返工申请 " + caseNo,
                "来料/当前厚度 " + num(thickness) + "，合格区间 " + GOOD_MIN + "~" + GOOD_MAX
                        + "；被中断工序 seq=" + interruptedSeq
                        + (returnSeq == null ? "，其后无后继工序" : "，放行后回到后继 seq=" + returnSeq + "(" + returnName + ")")
                        + "。等待工艺工程师授权。");

        Map<String, Object> view = caseView(caseNo);
        view.put("duplicate", false);
        view.put("message", "返工申请已受理，批次进入 REWORK_PROCESSING，订单暂停在返工处理中");
        return view;
    }

    // ======================================================================
    // 2) 工程师授权（预批计划 / 单次）
    // ======================================================================

    @Transactional
    public Map<String, Object> authorize(String caseNo, Map<String, Object> body, Actor actor) {
        body = ReworkRules.mergeNested(body);
        Map<String, Object> c = lockCase(caseNo);
        long caseId = idOf(c);
        long lotId = ((Number) c.get("lot_id")).longValue();
        Lot lot = lockLotById(lotId);
        String status = (String) c.get("status");

        if ("RELEASED".equals(status) || "SCRAPPED".equals(status)) {
            throw ApiException.conflict("REWORK_CASE_CLOSED", "返工案件已终结(" + status + ")，不能再授权");
        }
        if (!"REQUESTED".equals(status) && !"AWAITING_AUTH".equals(status)) {
            throw ApiException.conflict("AUTHORIZATION_NOT_ALLOWED",
                    "案件当前状态 " + status + "：仅 REQUESTED / AWAITING_AUTH 可新增授权；"
                            + "预批计划内的后续步骤无需再次审批，复测后由质量 CONTINUE 推进");
        }
        if ("SCRAPPED".equals(lot.dispatchStatus())) {
            throw limitWithTotals(lot, "LOT_SCRAPPED", "批次已报废，不能授权返工");
        }
        if (isQualified(asDecimal(c.get("latest_thickness")))) {
            // 已合格：任何模式都不得再批准减薄。
            cancelAllUnstarted(caseId, "AUTO_STOP_QUALIFIED", "厚度已合格，撤销未使用步骤", actor);
            throw ApiException.conflict("REWORK_ALREADY_QUALIFIED",
                    "最新厚度 " + num(asDecimal(c.get("latest_thickness"))) + " 已在合格带 "
                            + GOOD_MIN + "~" + GOOD_MAX + " 内，不能再批准减薄；请由质量员直接放行");
        }

        // ---- 解析计划步骤（每步名义去除量 3/5） ----
        List<BigDecimal> plan = parsePlanRemovals(body);
        if (plan.isEmpty()) {
            throw ApiException.badRequest("REWORK_STEPS_REQUIRED",
                    "授权必须给出至少一个加工步骤：单次用 {\"removeUnits\":5}；"
                            + "预批用 {\"mode\":\"PLAN\",\"removals\":[5,5]} 或 {\"passes\":2,\"removeUnits\":5}");
        }

        LifetimeTotals totals = lifetimeTotals(lotId);
        if (totals.committedSteps + plan.size() > MAX_PASSES || totals.completedPasses >= MAX_PASSES) {
            throw limitExceeded(lot, totals,
                    "REWORK_PASS_LIMIT_EXCEEDED",
                    "每批终身最多返工 " + MAX_PASSES + " 次：已实际加工 " + totals.completedPasses
                            + " 次、已授权未撤销步骤 " + totals.committedSteps + " 个，本次申请 "
                            + plan.size() + " 步将超出上限（新建返工申请也不会清零）");
        }
        BigDecimal planNominal = plan.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        if (totals.actualRemoval.add(planNominal).compareTo(MAX_REMOVAL) > 0) {
            throw limitExceeded(lot, totals,
                    "REWORK_REMOVAL_BUDGET_EXCEEDED",
                    "累计实际去除已 " + num(totals.actualRemoval) + "，本次名义再去除 " + num(planNominal)
                            + " 将超过终身上限 " + MAX_REMOVAL + "；请按最新厚度选择更小去除量或终止返工");
        }

        String mode = resolveMode(body, plan.size());
        String resourceNo = firstString(body, List.of("resourceNo", "resource", "equipmentNo", "toolNo"));
        if (resourceNo == null) {
            resourceNo = ReworkRules.DEFAULT_RESOURCE;
        }

        int authSeq = queryForInt("SELECT coalesce(max(seq_no),0)+1 FROM rework_authorization WHERE case_id=?", caseId);
        String authNo = ids.next("RWA");
        String stopJson = "{\"goodMin\":" + GOOD_MIN + ",\"goodMax\":" + GOOD_MAX
                + ",\"maxPasses\":" + MAX_PASSES + ",\"maxRemoval\":" + MAX_REMOVAL
                + ",\"measurementRequiredAfterEachPass\":true,\"stopWhenQualified\":true}";
        dao.jdbc().update(
                "INSERT INTO rework_authorization(auth_no, case_id, lot_id, mode, seq_no, step_count, " +
                        "max_passes, max_removal, good_min, good_max, stop_conditions_json, status, engineered_by) " +
                        "VALUES (?,?,?,?,?,?,?,?,?,?,?, 'ACTIVE', ?)",
                authNo, caseId, lotId, mode, authSeq, plan.size(), MAX_PASSES, MAX_REMOVAL,
                GOOD_MIN, GOOD_MAX, stopJson, actor.displayName());
        long authId = queryForLong("SELECT id FROM rework_authorization WHERE auth_no=?", authNo);

        int created = 0;
        for (int i = 0; i < plan.size(); i++) {
            BigDecimal remove = plan.get(i);
            int stepIndex = i + 1;
            int passNo = totals.committedSteps + stepIndex;
            String stepNo = ids.next("RWS");
            String resNo = ids.next("RRV");
            String stepResource = resourceForStep(body, i, resourceNo);
            String stepStatus = (i == 0) ? "READY" : "PLANNED";
            dao.jdbc().update(
                    "INSERT INTO rework_step(step_no, auth_id, case_id, lot_id, step_index, pass_no, " +
                            "recipe_code, nominal_remove, resource_no, status, reservation_no) " +
                            "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    stepNo, authId, caseId, lotId, stepIndex, passNo,
                    recipeCodeFor(remove), remove, stepResource, stepStatus, resNo);
            Long stepId = queryForLong("SELECT id FROM rework_step WHERE step_no=?", stepNo);
            // 每个计划步骤都预占一份资源；未开工步骤撤销时只释放自己的 HELD 预留。
            dao.jdbc().update(
                    "INSERT INTO rework_reservation(reservation_no, step_id, case_id, lot_id, resource_no, status) " +
                            "VALUES (?,?,?,?,?, 'HELD')",
                    resNo, stepId, caseId, lotId, stepResource);
            created++;
        }

        dao.jdbc().update("UPDATE rework_case SET status='AUTHORIZED', updated_at=now() WHERE id=?", caseId);

        Map<String, Object> view = caseView(caseNo);
        view.put("authorizedSteps", created);
        view.put("message", "PLAN".equals(mode)
                ? "已预批 " + created + " 步有限返工计划：每步后必须复测，合格即停，未用步骤资源已预占、可撤销"
                : "已批准当前一次返工加工，完工复测并由质量继续后，再决定是否申请下一次授权");
        return view;
    }

    // ======================================================================
    // 3) 机台消费授权步骤：start / complete
    // ======================================================================

    @Transactional
    public Map<String, Object> startStep(String stepNo, Map<String, Object> body, Actor actor) {
        body = ReworkRules.mergeNested(body);
        String lotNo = requireLotNoForStep(stepNo);
        Lot lot = lockLot(lotNo);
        Map<String, Object> s = lockStep(stepNo);
        long caseId = ((Number) s.get("case_id")).longValue();
        Map<String, Object> c = lockCaseById(caseId);

        String receipt = firstString(body, List.of("receiptNo", "startReceiptNo", "messageId", "idempotencyKey"));
        String st = (String) s.get("status");
        String storedReceipt = (String) s.get("start_receipt_no");

        if ("IN_PROGRESS".equals(st)) {
            if (receipt == null || receipt.equals(storedReceipt)) {
                Map<String, Object> v = caseView((String) c.get("case_no"));
                v.put("duplicate", true);
                v.put("applied", false);
                v.put("message", "重复开工回执，步骤已在加工中，未重复消费授权次数");
                return v;
            }
            throw ApiException.conflict("STEP_ALREADY_STARTED",
                    "步骤 " + stepNo + " 已用其它回执开工；同回执重传才幂等");
        }
        if ("CANCELLED".equals(st)) {
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "STEP_CANCELLED",
                    "步骤 " + stepNo + " 已被工程师撤销，机台不能再开工；请以当前有效授权为准",
                    staleDetails(c, stepNo));
        }
        if (!"READY".equals(st)) {
            // PLANNED = 上一步尚未“复测 + 质量继续”，未测不能继续。
            if ("PLANNED".equals(st)) {
                throw ApiException.conflict("PREVIOUS_RETEST_REQUIRED",
                        "步骤 " + stepNo + " 尚未激活：上一步必须先完工、收到新的厚度复测并由质量结论 CONTINUE，"
                                + "不能因预批而跳过中间复测");
            }
            throw ApiException.conflict("STEP_NOT_STARTABLE",
                    "步骤 " + stepNo + " 当前状态 " + st + "，不能开工");
        }

        String effectiveReceipt = receipt != null ? receipt : ids.next("RCS");
        int rows = dao.jdbc().update(
                "UPDATE rework_step SET status='IN_PROGRESS', start_receipt_no=COALESCE(start_receipt_no,?), " +
                        "started_by=?, started_at=now(), version=version+1 WHERE id=? AND status='READY'",
                effectiveReceipt, actor.displayName(), idOf(s));
        if (rows == 0) {
            throw ApiException.conflict("STEP_STATE_CHANGED", "步骤状态已变化，请刷新后重试");
        }
        dao.jdbc().update("UPDATE rework_reservation SET status='IN_USE' WHERE step_id=? AND status='HELD'", idOf(s));
        dao.jdbc().update("UPDATE rework_case SET status='IN_PROCESS', updated_at=now() WHERE id=?", caseId);

        Map<String, Object> v = caseView((String) c.get("case_no"));
        v.put("duplicate", false);
        v.put("applied", true);
        v.put("startedStepNo", stepNo);
        v.put("message", "机台已领取并开工授权步骤 " + stepNo + "，该加工次数被消费");
        return v;
    }

    @Transactional
    public Map<String, Object> completeStep(String stepNo, Map<String, Object> body, Actor actor) {
        body = ReworkRules.mergeNested(body);
        String receipt = firstString(body, List.of("receiptNo", "completeReceiptNo", "messageId", "idempotencyKey"));

        // 回执号全局幂等：先查是否已用于某个返工步骤。
        if (receipt != null) {
            List<Map<String, Object>> used = dao.jdbc().queryForList(
                    "SELECT step_no FROM rework_step WHERE complete_receipt_no=?", receipt);
            if (!used.isEmpty()) {
                String owner = (String) used.get(0).get("step_no");
                Map<String, Object> v = caseViewForStep(owner);
                if (owner.equals(stepNo)) {
                    v.put("duplicate", true);
                    v.put("applied", false);
                    v.put("currentAuthorizationAdvanced", false);
                    v.put("message", "重复/迟到的完工消息：返回首次结果，次数不重复增加、授权不重复推进");
                    return v;
                }
                throw ApiException.conflict("RECEIPT_NO_CONFLICT",
                        "完工回执 " + receipt + " 已用于其它返工步骤 " + owner);
            }
        }

        String lotNo = requireLotNoForStep(stepNo);
        Lot lot = lockLot(lotNo);
        Map<String, Object> s = lockStep(stepNo);
        long caseId = ((Number) s.get("case_id")).longValue();
        Map<String, Object> c = lockCaseById(caseId);
        String st = (String) s.get("status");
        String storedComplete = (String) s.get("complete_receipt_no");

        // 已完工的旧步骤再次收到（可能是“上一次加工的迟到完工”）：绝不推进当前授权。
        if (storedComplete != null || List.of("COMPLETED", "MEASURED", "CONTINUED", "RELEASED").contains(st)) {
            if (receipt == null || receipt.equals(storedComplete)) {
                Map<String, Object> v = caseView((String) c.get("case_no"));
                v.put("duplicate", true);
                v.put("applied", false);
                v.put("currentAuthorizationAdvanced", false);
                v.put("message", "该步骤此前已完工；迟到/重复完工消息被安全忽略，当前授权与次数不变");
                return v;
            }
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "STALE_REWORK_MESSAGE",
                    "步骤 " + stepNo + " 已完工且回执不同；旧履历/旧消息不能推进当前授权",
                    staleDetails(c, stepNo));
        }
        if ("CANCELLED".equals(st)) {
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "STALE_REWORK_MESSAGE",
                    "步骤 " + stepNo + " 尚未开工即被撤销，迟到完工消息被拒绝，不会推进当前授权，也不释放其它资源",
                    staleDetails(c, stepNo));
        }
        if ("PLANNED".equals(st) || "READY".equals(st)) {
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "STALE_REWORK_MESSAGE",
                    "步骤 " + stepNo + " 尚未开工，不能先回报完工；该消息不推进当前授权",
                    staleDetails(c, stepNo));
        }
        if (!"IN_PROGRESS".equals(st)) {
            throw ApiException.conflict("STEP_NOT_COMPLETABLE", "步骤 " + stepNo + " 状态 " + st + " 不可完工");
        }

        String effectiveReceipt = receipt != null ? receipt : ids.next("RCC");
        int rows = dao.jdbc().update(
                "UPDATE rework_step SET status='COMPLETED', complete_receipt_no=?, completed_by=?, " +
                        "completed_at=now(), version=version+1 WHERE id=? AND status='IN_PROGRESS'",
                effectiveReceipt, actor.displayName(), idOf(s));
        if (rows == 0) {
            throw ApiException.conflict("STEP_STATE_CHANGED", "步骤完工状态已变化，请刷新后重试");
        }
        // 寿命返工次数恰好 +1（行锁 + 状态条件更新保证重复消息不会再次走到这里）。
        dao.jdbc().update("UPDATE lot SET rework_count=rework_count+1, updated_at=now() WHERE id=?", lot.id());
        dao.jdbc().update("UPDATE rework_reservation SET status='CONSUMED' WHERE step_id=? AND status='IN_USE'", idOf(s));
        dao.jdbc().update("UPDATE rework_case SET status='PENDING_MEASUREMENT', updated_at=now() WHERE id=?", caseId);

        Map<String, Object> v = caseView((String) c.get("case_no"));
        v.put("duplicate", false);
        v.put("applied", true);
        v.put("completedStepNo", stepNo);
        v.put("measurementRequired", true);
        v.put("message", "加工完工已记录，返工次数 +1；必须录入新的厚度复测后才能继续下一步");
        return v;
    }

    // ======================================================================
    // 4) 复测接收（幂等）
    // ======================================================================

    @Transactional
    public Map<String, Object> receiveMeasurement(String stepNo, Map<String, Object> body, Actor actor) {
        body = ReworkRules.mergeNested(body);
        String retestNo = firstString(body, List.of(
                "retestNo", "measurementNo", "receiptNo", "measureReceiptNo", "idempotencyKey"));
        BigDecimal thickness = firstDecimal(body, List.of(
                "thickness", "measuredThickness", "newThickness", "value", "measuredValue"));
        if (thickness == null) {
            throw ApiException.badRequest("THICKNESS_REQUIRED", "复测接收必须提供 thickness（最新实测厚度）");
        }

        // 幂等键重传：同一复测号直接返回首次结果。
        if (retestNo != null) {
            List<Map<String, Object>> existed = dao.jdbc().queryForList(
                    "SELECT measurement_no, step_no FROM rework_measurement WHERE measurement_no=?", retestNo);
            if (!existed.isEmpty()) {
                String ownerStep = (String) existed.get(0).get("step_no");
                if (!ownerStep.equals(stepNo)) {
                    throw ApiException.conflict("RETEST_NO_CONFLICT",
                            "复测单号 " + retestNo + " 已用于其它返工步骤 " + ownerStep);
                }
                Map<String, Object> v = caseViewForStep(ownerStep);
                v.put("duplicate", true);
                v.put("applied", false);
                v.put("message", "同一复测单 " + retestNo + " 重传：返回首次结果，测量不重复入账、次数不变");
                return v;
            }
        }

        String lotNo = requireLotNoForStep(stepNo);
        Lot lot = lockLot(lotNo);
        Map<String, Object> s = lockStep(stepNo);
        long caseId = ((Number) s.get("case_id")).longValue();
        Map<String, Object> c = lockCaseById(caseId);
        String st = (String) s.get("status");

        if ("CANCELLED".equals(st)) {
            throw ApiException.conflict("STEP_CANCELLED", "步骤 " + stepNo + " 已撤销，不能为其录入复测");
        }
        boolean alreadyMeasured = s.get("measured_thickness") != null
                || List.of("MEASURED", "CONTINUED", "RELEASED").contains(st);
        if (alreadyMeasured) {
            BigDecimal stored = asDecimal(s.get("measured_thickness"));
            // 无幂等号但数值相同的重传，同样按重复复测处理，不覆盖、不重复推进。
            if (stored != null && stored.compareTo(thickness) == 0) {
                Map<String, Object> v = caseView((String) c.get("case_no"));
                v.put("duplicate", true);
                v.put("applied", false);
                v.put("message", "该步骤已收到相同厚度 " + num(thickness) + " 的复测，按重复重传处理，未重复入账");
                return v;
            }
            throw ApiException.conflict("RETEST_ALREADY_RECORDED",
                    "步骤 " + stepNo + " 已有复测厚度 " + num(stored) + "；不能用不同数值覆盖（如属新一次加工请走新步骤）");
        }
        if (!"COMPLETED".equals(st)) {
            throw ApiException.conflict("MEASUREMENT_AFTER_COMPLETION_ONLY",
                    "只有已完工(COMPLETED)的步骤才能接收复测；当前状态 " + st + "，未加工结束不能补测/继续");
        }

        BigDecimal before = asDecimal(c.get("latest_thickness"));
        if (before == null) {
            before = asDecimal(s.get("before_thickness"));
        }
        BigDecimal actualRemove = before == null ? null : before.subtract(thickness);
        String effectiveNo = retestNo != null ? retestNo : ids.next("RTM");

        dao.jdbc().update(
                "UPDATE rework_step SET status='MEASURED', before_thickness=?, measured_thickness=?, " +
                        "actual_remove=?, measurement_no=?, measured_by=?, measured_at=now(), version=version+1 " +
                        "WHERE id=?",
                before, thickness, actualRemove, effectiveNo, actor.displayName(), idOf(s));
        dao.jdbc().update("UPDATE rework_case SET latest_thickness=?, status='PENDING_QA', updated_at=now() WHERE id=?",
                thickness, caseId);
        dao.jdbc().update("UPDATE lot SET latest_thickness=?, updated_at=now() WHERE id=?", thickness, lot.id());
        dao.jdbc().update(
                "INSERT INTO rework_measurement(measurement_no, step_no, case_no, lot_id, thickness, " +
                        "actual_remove, received_by) VALUES (?,?,?,?,?,?,?)",
                effectiveNo, stepNo, c.get("case_no"), lot.id(), thickness, actualRemove, actor.displayName());

        List<String> autoReleased = new ArrayList<>();
        boolean qualified = isQualified(thickness);
        boolean capBreached = isCapBreached(lot.id());
        if (qualified) {
            // 停止条件“合格即停”：立即撤销本案件其余尚未开工的步骤并只释放其 HELD 预留。
            autoReleased = cancelAllUnstarted(caseId, "AUTO_STOP_QUALIFIED",
                    "复测厚度 " + num(thickness) + " 已合格，按停止条件撤销尚未使用的加工步骤", actor);
        }

        Map<String, Object> v = caseView((String) c.get("case_no"));
        v.put("duplicate", false);
        v.put("applied", true);
        v.put("measurementNo", effectiveNo);
        v.put("actualRemove", jsonNum(actualRemove));
        v.put("qualified", qualified);
        v.put("removalLimitBreached", capBreached);
        v.put("autoCancelledAndReleasedReservations", autoReleased);
        v.put("nextAction", qualified
                ? "厚度已合格：不得继续减薄，请质量员结论 RELEASE 放行"
                : (capBreached ? "累计实际去除已超上限：不能继续，请质量员 SCRAP 并留处置队列"
                : "复测已接收：请质量员结论 CONTINUE / SCRAP"));
        v.put("message", "新厚度复测已接收（本步实际去除 " + num(actualRemove) + "），等待质量结论");

        // 兼容“复测 + 质量结论”一次提交：body 带 decision 时直接继续走结论状态机。
        if (firstString(body, List.of("decision", "verdict", "qualityDecision")) != null) {
            return conclude((String) c.get("case_no"), body, actor);
        }
        return v;
    }

    /** 顶层 /api/rework/retests：允许只给 caseNo（自动定位最新完工待测量步骤）。 */
    @Transactional
    public Map<String, Object> receiveRetestTopLevel(Map<String, Object> body, Actor actor) {
        body = ReworkRules.mergeNested(body);
        String stepNo = firstString(body, List.of("stepNo", "reworkStepNo"));
        if (stepNo == null) {
            String caseNo = firstString(body, List.of("caseNo", "requestNo", "reworkNo"));
            if (caseNo == null) {
                throw ApiException.badRequest("STEP_OR_CASE_REQUIRED", "复测需提供 stepNo，或 caseNo（自动定位待测量步骤）");
            }
            stepNo = resolveMeasurableStepNo(caseNo);
        }
        return receiveMeasurement(stepNo, body, actor);
    }

    // ======================================================================
    // 5) 质量结论：RELEASE / CONTINUE / SCRAP
    // ======================================================================

    @Transactional
    public Map<String, Object> conclude(String caseNo, Map<String, Object> body, Actor actor) {
        body = ReworkRules.mergeNested(body);
        String rawDecision = firstString(body, List.of("decision", "result", "verdict", "qualityDecision"));
        String decision = normalizeDecision(rawDecision);
        String note = firstString(body, List.of("note", "comment", "reason"));
        String targetStepNo = firstString(body, List.of("stepNo", "targetStepNo"));
        String conclusionNo = firstString(body, List.of("conclusionNo", "receiptNo", "idempotencyKey"));

        Map<String, Object> c = lockCase(caseNo);
        long caseId = idOf(c);
        long lotId = ((Number) c.get("lot_id")).longValue();
        Lot lot = lockLotById(lotId);
        if (List.of("RELEASED", "SCRAPPED").contains(c.get("status"))) {
            Map<String, Object> v = caseView(caseNo);
            v.put("duplicate", conclusionNo != null);
            v.put("message", "案件已终结 " + c.get("status") + "，质量结论不可更改");
            return v;
        }

        Map<String, Object> s = resolveConclusionStep(caseId, targetStepNo);
        String stepNo = (String) s.get("step_no");
        // 兼容“复测厚度 + 质量结论”合并提交：若该步刚完工还没测量，且结论体里带了 thickness，先落测量。
        if (!"MEASURED".equals(s.get("status"))
                && "COMPLETED".equals(s.get("status")) && s.get("measured_thickness") == null) {
            BigDecimal inlineThickness = firstDecimal(body, List.of(
                    "thickness", "measuredThickness", "newThickness", "value", "measuredValue"));
            if (inlineThickness == null) {
                throw ApiException.conflict("MEASUREMENT_REQUIRED",
                        "质量结论必须在“新的厚度复测”之后作出：步骤 " + stepNo + " 尚未复测，"
                                + "请先调复测接口或在结论体中附带 thickness");
            }
            applyMeasurement(c, lot, s, inlineThickness,
                    firstString(body, List.of("retestNo", "measurementNo", "receiptNo", "idempotencyKey")),
                    actor);
            s.put("status", "MEASURED");
            s.put("measured_thickness", inlineThickness);
        }
        if (!"MEASURED".equals(s.get("status"))) {
            throw ApiException.conflict("MEASUREMENT_REQUIRED",
                    "质量结论必须在“新的厚度复测”之后作出：步骤 " + stepNo + " 当前 " + s.get("status")
                            + "，未测不能放行/继续");
        }
        if (s.get("qa_decision") != null) {
            String prev = (String) s.get("qa_decision");
            if (prev.equals(decision)) {
                Map<String, Object> v = caseView(caseNo);
                v.put("duplicate", true);
                v.put("message", "相同质量结论 " + decision + " 重传，未重复处理");
                return v;
            }
            throw ApiException.conflict("CONCLUSION_ALREADY_RECORDED",
                    "该复测已有质量结论 " + prev + "，不能改为 " + decision);
        }

        BigDecimal thickness = asDecimal(s.get("measured_thickness"));
        LifetimeTotals totals = lifetimeTotals(lotId);

        switch (decision) {
            case "RELEASE" -> doRelease(c, s, lot, thickness, totals, note, actor, conclusionNo);
            case "CONTINUE" -> doContinue(c, s, lot, thickness, totals, actor);
            case "SCRAP" -> doScrap(c, s, lot, note, actor, conclusionNo);
            default -> throw ApiException.badRequest("BAD_DECISION",
                    "decision 仅支持 RELEASE（放行）/ CONTINUE（继续）/ SCRAP（报废）");
        }

        Map<String, Object> v = caseView(caseNo);
        v.put("decision", decision);
        v.put("conclusionNo", conclusionNo);
        v.put("message", switch (decision) {
            case "RELEASE" -> "质量放行：临时返工结束，批次回到被中断工序的正确后继，处置队列项关闭";
            case "CONTINUE" -> "质量判定继续：在授权/额度内激活下一步，或退回工程师追加单次授权";
            default -> "质量判定报废：批次 SCRAPPED，失败返工保留在处置队列，寿命次数与去除量不清零";
        });
        return v;
    }

    // ======================================================================
    // 6) 工程师撤销尚未开工步骤（只释放 HELD 资源）
    // ======================================================================

    @Transactional
    public Map<String, Object> cancelStep(String stepNo, Map<String, Object> body, Actor actor) {
        body = ReworkRules.mergeNested(body);
        String reason = firstString(body, List.of("reason", "note"));
        Lot lot = lockLot(requireLotNoForStep(stepNo));
        Map<String, Object> s = lockStep(stepNo);
        long caseId = ((Number) s.get("case_id")).longValue();
        Map<String, Object> c = lockCaseById(caseId);
        String st = (String) s.get("status");

        if ("CANCELLED".equals(st)) {
            Map<String, Object> v = caseView((String) c.get("case_no"));
            v.put("duplicate", true);
            v.put("message", "步骤已是撤销状态，幂等返回");
            return v;
        }
        if (!List.of("PLANNED", "READY").contains(st)) {
            throw ApiException.conflict("STEP_ALREADY_STARTED",
                    "只能撤销“尚未开工”的步骤；步骤 " + stepNo + " 当前 " + st
                            + "，已开工/已加工的步骤不能撤销，其资源也不会被释放");
        }

        dao.jdbc().update(
                "UPDATE rework_step SET status='CANCELLED', cancel_reason=?, cancelled_by=?, cancelled_at=now(), " +
                        "version=version+1 WHERE id=?",
                reason == null ? "工程师撤销未开工步骤" : reason, actor.displayName(), idOf(s));
        // 只释放仍 HELD 的预留；IN_USE/CONSUMED 绝不动。
        int released = dao.jdbc().update(
                "UPDATE rework_reservation SET status='RELEASED', released_at=now(), release_reason=? " +
                        "WHERE step_id=? AND status='HELD'",
                "工程师撤销步骤 " + stepNo, idOf(s));
        String resNo = (String) s.get("reservation_no");

        // 撤销后若本案已没有任何可执行/待测量步骤（只剩已结论或已撤销），回到等待工程师追加授权，
        // 以便“撤销预批的未启动步 -> 按最新厚度改批单次更小去除量”。
        Integer actionable = dao.jdbc().queryForObject(
                "SELECT count(*) FROM rework_step WHERE case_id=? " +
                        "AND status IN ('PLANNED','READY','IN_PROGRESS','COMPLETED')",
                Integer.class, caseId);
        String caseStatus = (String) c.get("status");
        if ((actionable == null || actionable == 0)
                && List.of("AUTHORIZED", "IN_PROCESS").contains(caseStatus)) {
            dao.jdbc().update("UPDATE rework_case SET status='AWAITING_AUTH', updated_at=now() WHERE id=?", caseId);
        }

        Map<String, Object> v = caseView((String) c.get("case_no"));
        v.put("cancelledStepNo", stepNo);
        v.put("releasedReservation", released > 0 ? resNo : null);
        v.put("releasedReservationCount", released);
        v.put("message", released > 0
                ? "已撤销未开工步骤，且仅释放该步骤 HELD 状态的资源预留 " + resNo + "；其它已启动资源不受影响"
                : "步骤已撤销，但没有处于 HELD 的预留需要释放（已占用/已消费资源保持不变）");
        return v;
    }

    // ======================================================================
    // 查询：案件聚合 / 列表 / 寿命台账 / 处置队列
    // ======================================================================

    @Transactional(readOnly = true)
    public Map<String, Object> getCase(String caseNo) {
        return caseView(caseNo);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getCaseByIdOrLot(String idOrLotNo) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT case_no FROM rework_case WHERE case_no=?", idOrLotNo);
        if (!rows.isEmpty()) {
            return caseView(idOrLotNo);
        }
        List<Map<String, Object>> byLot = dao.jdbc().queryForList(
                "SELECT case_no FROM rework_case WHERE lot_no=? ORDER BY id DESC LIMIT 1", idOrLotNo);
        if (byLot.isEmpty()) {
            throw ApiException.notFound("REWORK_CASE_NOT_FOUND", "找不到返工案件或批次: " + idOrLotNo);
        }
        return caseView((String) byLot.get(0).get("case_no"));
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listCases(String lotNo, String status) {
        StringBuilder sql = new StringBuilder(
                "SELECT case_no AS \"caseNo\", lot_no AS \"lotNo\", status, " +
                        "entry_thickness AS \"entryThickness\", latest_thickness AS \"latestThickness\", " +
                        "interrupted_step_seq AS \"interruptedStepSeq\", return_step_seq AS \"returnStepSeq\", " +
                        "disposition_no AS \"dispositionNo\", created_at AS \"createdAt\" " +
                        "FROM rework_case WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        if (lotNo != null && !lotNo.isBlank()) {
            sql.append("AND lot_no=? ");
            args.add(lotNo);
        }
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            sql.append("AND status=? ");
            args.add(status.toUpperCase());
        }
        sql.append("ORDER BY id DESC LIMIT 200");
        return dao.jdbc().queryForList(sql.toString(), args.toArray());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> ledger(String lotNo) {
        Lot lot = dao.requireLot(lotNo);
        LifetimeTotals t = lifetimeTotals(lot.id());
        List<Map<String, Object>> cases = dao.jdbc().queryForList(
                "SELECT rc.case_no AS \"caseNo\", rc.status AS \"status\", rc.lot_no AS \"lotNo\", " +
                        "(SELECT ra.mode FROM rework_authorization ra WHERE ra.case_id=rc.id " +
                        " ORDER BY ra.id LIMIT 1) AS \"mode\", rc.created_at AS \"createdAt\" " +
                        "FROM rework_case rc WHERE rc.lot_id=? ORDER BY rc.id DESC", lot.id());
        List<Map<String, Object>> passes = dao.jdbc().queryForList(
                "SELECT step_no AS \"stepNo\", pass_no AS \"passNo\", status, recipe_code AS \"recipeCode\", " +
                        "nominal_remove AS \"nominalRemove\", measured_thickness AS \"measuredThickness\", " +
                        "actual_remove AS \"actualRemove\", complete_receipt_no AS \"completeReceiptNo\", " +
                        "measurement_no AS \"measurementNo\", qa_decision AS \"qaDecision\" " +
                        "FROM rework_step WHERE lot_id=? ORDER BY pass_no, id", lot.id());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lotNo", lotNo);
        out.put("dispatchStatus", lot.dispatchStatus());
        out.put("lotReworkCount", lot.reworkCount());
        out.put("lifetimeReworkCount", t.completedPasses);
        out.put("completedPasses", t.completedPasses);
        out.put("committedSteps", t.committedSteps);
        out.put("cancelledSteps", t.cancelledSteps);
        out.put("cumulativeActualRemoval", jsonNum(t.actualRemoval));
        out.put("maxReworkPasses", MAX_PASSES);
        out.put("maxRemoval", MAX_REMOVAL);
        out.put("remainingPasses", Math.max(0, MAX_PASSES - t.completedPasses));
        out.put("remainingRemovalBudget", jsonNum(MAX_REMOVAL.subtract(t.actualRemoval).max(BigDecimal.ZERO)));
        out.put("newRequestResetsCounters", false);
        out.put("limitResetByNewRequest", false);
        out.put("note", "次数与去除量按批次整个寿命累计；任何新返工申请都沿用并继续累计，不会清零");
        out.put("cases", cases);
        out.put("passes", passes);
        return out;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> dispositionQueue(String status) {
        String st = (status == null || status.isBlank()) ? "OPEN" : status.toUpperCase();
        if ("ALL".equals(st)) {
            return dao.jdbc().queryForList(
                    "SELECT dq_no AS \"dqNo\", lot_no AS \"lotNo\", case_no AS \"caseNo\", " +
                            "reason_code AS \"reasonCode\", title, detail, status, outcome, " +
                            "created_at AS \"createdAt\", resolved_at AS \"resolvedAt\" " +
                            "FROM disposition_item ORDER BY id DESC LIMIT 200");
        }
        return dao.jdbc().queryForList(
                "SELECT dq_no AS \"dqNo\", lot_no AS \"lotNo\", case_no AS \"caseNo\", " +
                        "reason_code AS \"reasonCode\", title, detail, status, outcome, " +
                        "created_at AS \"createdAt\", resolved_at AS \"resolvedAt\" " +
                        "FROM disposition_item WHERE status=? ORDER BY id DESC LIMIT 200", st);
    }

    @Transactional
    public Map<String, Object> resolveDisposition(String dqNo, Map<String, Object> body, Actor actor) {
        int rows = dao.jdbc().update(
                "UPDATE disposition_item SET status='RESOLVED', resolved_at=now() WHERE dq_no=? AND status='OPEN'",
                dqNo);
        if (rows == 0) {
            throw ApiException.conflict("DQ_NOT_OPEN", "处置队列项不存在或已关闭: " + dqNo);
        }
        return Map.of("dqNo", dqNo, "status", "RESOLVED",
                "message", "实物处置完成，队列项关闭（系统结论仍以返工案件为准）");
    }

    // ======================================================================
    // 内部：结论动作
    // ======================================================================

    private void doRelease(Map<String, Object> c, Map<String, Object> s, Lot lot,
                           BigDecimal thickness, LifetimeTotals totals, String note, Actor actor,
                           String conclusionNo) {
        if (!isQualified(thickness)) {
            throw ApiException.conflict("THICKNESS_NOT_QUALIFIED",
                    "复测厚度 " + num(thickness) + " 不在合格带 " + GOOD_MIN + "~" + GOOD_MAX
                            + "，不能放行；超厚请 CONTINUE（若仍有额度）或 SCRAP");
        }
        if (totals.actualRemoval.compareTo(MAX_REMOVAL) > 0) {
            throw ApiException.conflict("REWORK_REMOVAL_LIMIT_EXCEEDED",
                    "累计实际去除 " + num(totals.actualRemoval) + " 已超过上限 " + MAX_REMOVAL
                            + "，不能常规放行，请走报废/特殊处置");
        }
        long caseId = idOf(c);
        long stepId = idOf(s);
        stampQa(stepId, "RELEASE", actor, conclusionNo);
        dao.jdbc().update("UPDATE rework_step SET status='RELEASED' WHERE id=?", stepId);
        cancelAllUnstarted(caseId, "AUTO_STOP_RELEASED", "质量放行，撤销其余未使用步骤", actor);

        // 回到“被中断工序的正确后继”。
        Integer returnSeq = c.get("return_step_seq") == null ? null
                : ((Number) c.get("return_step_seq")).intValue();
        long lotId = lot.id();
        if (returnSeq == null) {
            dao.jdbc().update(
                    "UPDATE lot SET dispatch_status='COMPLETED', completed_at=now(), updated_at=now() WHERE id=?",
                    lotId);
        } else {
            // 若被中断工序还挂着 ENTERED/IN_PROCESS 履历，补完成，避免悬挂。
            int interrupted = ((Number) c.get("interrupted_step_seq")).intValue();
            dao.jdbc().update(
                    "UPDATE lot_history SET status='COMPLETED', actual_end_at=now(), " +
                            "result_note=COALESCE(result_note,'厚度返工放行，原中断工序收尾') " +
                            "WHERE lot_id=? AND step_seq=? AND status IN ('ENTERED','IN_PROCESS')",
                    lotId, interrupted);
            RouteStep ret = lot.routeId() == null ? null : dao.nextStep(lot.routeId(), interrupted).orElse(null);
            int waitMin = ret == null ? lot.waitLimitMinutes() : ret.waitLimitMinutes();
            dao.jdbc().update(
                    "UPDATE lot SET current_step_seq=?, wait_limit_minutes=?, prev_actual_end_at=now(), " +
                            "dispatch_status='READY', updated_at=now() WHERE id=?",
                    returnSeq, waitMin, lotId);
            ensureEnteredHistory(lotId, returnSeq, ret);
        }

        dao.jdbc().update(
                "UPDATE rework_case SET status='RELEASED', close_decision='RELEASE', closed_at=now(), " +
                        "updated_at=now() WHERE id=?", caseId);
        String dqNo = (String) c.get("disposition_no");
        if (dqNo != null) {
            dao.jdbc().update(
                    "UPDATE disposition_item SET status='RESOLVED', outcome='RELEASED', resolved_at=now() " +
                            "WHERE dq_no=?", dqNo);
        }
        touchOrderProgress(lotId);
    }

    private void doContinue(Map<String, Object> c, Map<String, Object> s, Lot lot,
                            BigDecimal thickness, LifetimeTotals totals, Actor actor) {
        long stepId = idOf(s);
        long caseId = idOf(c);
        if (isQualified(thickness)) {
            cancelAllUnstarted(caseId, "AUTO_STOP_QUALIFIED", "已合格，禁止继续减薄", actor);
            throw ApiException.conflict("ALREADY_QUALIFIED",
                    "复测厚度 " + num(thickness) + " 已合格：不能继续减薄，只能 RELEASE 放行");
        }
        if (ReworkRules.isUnderThin(thickness)) {
            throw ApiException.conflict("THICKNESS_BELOW_MIN_SCRAP_REQUIRED",
                    "复测厚度 " + num(thickness) + " 已低于合格下限 " + GOOD_MIN
                            + "（过薄无法靠去除修复），不能继续，请 SCRAP 报废");
        }
        if (totals.completedPasses >= MAX_PASSES) {
            throw ApiException.conflict("REWORK_PASS_LIMIT_REACHED",
                    "该批已实际返工 " + totals.completedPasses + " 次，达到终身上限 " + MAX_PASSES
                            + "，不能继续；合格则 RELEASE，否则 SCRAP");
        }
        if (totals.actualRemoval.compareTo(MAX_REMOVAL) >= 0) {
            throw ApiException.conflict("REWORK_REMOVAL_LIMIT_REACHED",
                    "累计实际去除已达/超过上限 " + MAX_REMOVAL + "，不能继续；请 RELEASE（若合格）或 SCRAP");
        }

        stampQa(stepId, "CONTINUE", actor, null);
        dao.jdbc().update("UPDATE rework_step SET status='CONTINUED' WHERE id=?", stepId);

        // 预批计划内是否还有紧邻的下一步？
        List<Map<String, Object>> next = dao.jdbc().queryForList(
                "SELECT * FROM rework_step WHERE case_id=? AND status='PLANNED' ORDER BY step_index ASC LIMIT 1",
                caseId);
        if (!next.isEmpty()) {
            Map<String, Object> ns = next.get(0);
            // 用“实际”累计去除重新校验剩余计划步是否仍满足 12 上限。
            BigDecimal nextNominal = asDecimal(ns.get("nominal_remove"));
            if (totals.actualRemoval.add(nextNominal).compareTo(MAX_REMOVAL) > 0) {
                throw ApiException.conflict("REWORK_REMOVAL_BUDGET_EXCEEDED",
                        "按最新实测，累计实际去除 " + num(totals.actualRemoval) + " 加上预批下一步名义去除 "
                                + num(nextNominal) + " 将超过 " + MAX_REMOVAL
                                + "；预批下一步保持未激活，可由工程师撤销后按最新厚度改批更小去除量");
            }
            // 次数上限已由授权时“committedSteps + 新步 <= MAX_PASSES”和本方法开头
            // “completedPasses >= MAX_PASSES 即拒绝继续”双重保证；这里只是激活已存在的 PLANNED 步。
            dao.jdbc().update("UPDATE rework_step SET status='READY', version=version+1 WHERE id=? AND status='PLANNED'",
                    idOf(ns));
            dao.jdbc().update("UPDATE rework_case SET status='AUTHORIZED', updated_at=now() WHERE id=?", caseId);
        } else {
            // 单次模式（或计划末步之后）：回到等待工程师按最新厚度追加单次授权。
            dao.jdbc().update("UPDATE rework_case SET status='AWAITING_AUTH', updated_at=now() WHERE id=?", caseId);
        }
    }

    private void doScrap(Map<String, Object> c, Map<String, Object> s, Lot lot,
                         String note, Actor actor, String conclusionNo) {
        long caseId = idOf(c);
        long lotId = lot.id();
        if (s != null) {
            stampQa(idOf(s), "SCRAP", actor, conclusionNo);
        }
        cancelAllUnstarted(caseId, "SCRAP_RELEASE_UNUSED", "质量报废，释放未使用步骤资源", actor);
        dao.jdbc().update("UPDATE lot SET dispatch_status='SCRAPPED', completed_at=now(), updated_at=now() WHERE id=?",
                lotId);
        dao.jdbc().update(
                "UPDATE rework_case SET status='SCRAPPED', close_decision='SCRAP', closed_at=now(), updated_at=now() " +
                        "WHERE id=?", caseId);
        // 关键：处置队列项保持 OPEN —— 失败返工留在处置队列。
        String dqNo = (String) c.get("disposition_no");
        if (dqNo != null) {
            dao.jdbc().update(
                    "UPDATE disposition_item SET outcome='SCRAPPED', " +
                            "title=title||'（质量已判报废，留在处置队列）', detail=COALESCE(?,'报废') WHERE dq_no=?",
                    note, dqNo);
        }
        touchOrderProgress(lotId);
        todoService.record("REWORK_SCRAPPED", "ERROR",
                "厚度返工失败/报废，批次留在处置队列",
                "批次 " + lot.lotNo() + " 返工案件 " + c.get("case_no")
                        + " 质量结论 SCRAP，寿命返工 " + lifetimeTotals(lotId).completedPasses
                        + " 次，次数与去除量不允许通过重建申请清零。",
                "REWORK_CASE", (String) c.get("case_no"));
    }

    // ======================================================================
    // 视图装配
    // ======================================================================

    private Map<String, Object> caseView(String caseNo) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT * FROM rework_case WHERE case_no=?", caseNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("REWORK_CASE_NOT_FOUND", "返工案件不存在: " + caseNo);
        }
        return buildCaseView(rows.get(0));
    }

    private Map<String, Object> caseViewForStep(String stepNo) {
        Long caseId = queryForLong("SELECT case_id FROM rework_step WHERE step_no=?", stepNo);
        String caseNo = queryForString("SELECT case_no FROM rework_case WHERE id=?", caseId);
        return caseView(caseNo);
    }

    private Map<String, Object> buildCaseView(Map<String, Object> c) {
        long caseId = idOf(c);
        long lotId = ((Number) c.get("lot_id")).longValue();
        LifetimeTotals totals = lifetimeTotals(lotId);

        List<Map<String, Object>> authRows = dao.jdbc().queryForList(
                "SELECT * FROM rework_authorization WHERE case_id=? ORDER BY seq_no, id", caseId);
        List<Object> authorizations = new ArrayList<>();
        List<Object> flatSteps = new ArrayList<>();
        for (Map<String, Object> a : authRows) {
            long authId = idOf(a);
            List<Map<String, Object>> stepRows = dao.jdbc().queryForList(
                    "SELECT * FROM rework_step WHERE auth_id=? ORDER BY step_index, id", authId);
            List<Object> steps = new ArrayList<>();
            for (Map<String, Object> s : stepRows) {
                Map<String, Object> sv = stepView(s);
                steps.add(sv);
                flatSteps.add(sv);
            }
            Map<String, Object> av = new LinkedHashMap<>();
            av.put("authNo", a.get("auth_no"));
            av.put("mode", a.get("mode"));
            av.put("seqNo", a.get("seq_no"));
            av.put("status", a.get("status"));
            av.put("stepCount", a.get("step_count"));
            av.put("engineeredBy", a.get("engineered_by"));
            av.put("createdAt", a.get("created_at"));
            av.put("stopConditions", parseStopConditions(a));
            av.put("steps", steps);
            authorizations.add(av);
        }

        BigDecimal latest = asDecimal(c.get("latest_thickness"));
        boolean qualified = isQualified(latest);
        boolean underThin = ReworkRules.isUnderThin(latest);
        boolean capBreached = totals.actualRemoval.compareTo(MAX_REMOVAL) > 0;
        boolean passExhausted = totals.completedPasses >= MAX_PASSES;
        boolean continuable = !qualified && !underThin && !capBreached && !passExhausted;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("caseNo", c.get("case_no"));
        out.put("requestNo", c.get("case_no")); // 别名
        out.put("reworkNo", c.get("case_no"));
        out.put("lotNo", c.get("lot_no"));
        out.put("status", c.get("status"));
        out.put("reworkStatus", c.get("status"));
        out.put("closeDecision", c.get("close_decision"));
        out.put("reason", c.get("reason"));
        out.put("requestedBy", c.get("requested_by"));
        out.put("dispositionNo", c.get("disposition_no"));

        out.put("interruptedStepSeq", c.get("interrupted_step_seq"));
        out.put("returnStepSeq", c.get("return_step_seq"));
        out.put("returnStepName", c.get("return_step_name"));

        out.put("entryThickness", jsonNum(asDecimal(c.get("entry_thickness"))));
        out.put("initialThickness", jsonNum(asDecimal(c.get("entry_thickness"))));
        out.put("latestThickness", jsonNum(latest));
        out.put("currentThickness", jsonNum(latest));
        out.put("thickness", jsonNum(latest));

        out.put("goodMin", GOOD_MIN);
        out.put("goodMax", GOOD_MAX);
        out.put("qualified", qualified);
        out.put("overThick", ReworkRules.isOverThick(latest));
        out.put("underThin", underThin);

        out.put("maxReworkPasses", MAX_PASSES);
        out.put("maxReworkTimes", MAX_PASSES);
        out.put("maxRemoval", MAX_REMOVAL);
        out.put("lifetimeReworkCount", totals.completedPasses);
        out.put("reworkCount", totals.completedPasses);
        out.put("usedReworkCount", totals.completedPasses);
        out.put("usedPasses", totals.completedPasses);
        out.put("completedPasses", totals.completedPasses);
        out.put("reworkTimes", totals.completedPasses);
        out.put("committedSteps", totals.committedSteps);
        out.put("cumulativeActualRemoval", jsonNum(totals.actualRemoval));
        out.put("usedRemoval", jsonNum(totals.actualRemoval));
        out.put("remainingPasses", Math.max(0, MAX_PASSES - totals.completedPasses));
        out.put("remainingReworkCount", Math.max(0, MAX_PASSES - totals.completedPasses));
        out.put("remainingTimes", Math.max(0, MAX_PASSES - totals.completedPasses));
        out.put("remainingRemovalBudget",
                jsonNum(MAX_REMOVAL.subtract(totals.actualRemoval).max(BigDecimal.ZERO)));
        out.put("passLimitReached", passExhausted);
        out.put("removalLimitBreached", capBreached);
        out.put("continuable", continuable);
        out.put("releaseAllowed", qualified && !capBreached);
        out.put("newRequestResetsCounters", false);

        out.put("authorizations", authorizations);
        out.put("currentAuthorization", authorizations.isEmpty() ? null
                : authorizations.get(authorizations.size() - 1));
        out.put("steps", flatSteps);
        out.put("tempRoute", buildTempRoute(c, flatSteps));
        out.put("createdAt", c.get("created_at"));
        out.put("updatedAt", c.get("updated_at"));
        out.put("closedAt", c.get("closed_at"));
        return out;
    }

    private Map<String, Object> stepView(Map<String, Object> s) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("stepNo", s.get("step_no"));
        v.put("authorizationNo", queryForString("SELECT auth_no FROM rework_authorization WHERE id=?",
                ((Number) s.get("auth_id")).longValue()));
        v.put("stepIndex", s.get("step_index"));
        v.put("seq", s.get("step_index"));
        v.put("passNo", s.get("pass_no"));
        v.put("recipeCode", s.get("recipe_code"));
        v.put("removeUnits", jsonNum(asDecimal(s.get("nominal_remove"))));
        v.put("nominalRemove", jsonNum(asDecimal(s.get("nominal_remove"))));
        v.put("resourceNo", s.get("resource_no"));
        v.put("status", s.get("status"));
        v.put("reservationNo", s.get("reservation_no"));
        List<String> resStatus = dao.jdbc().queryForList(
                "SELECT status FROM rework_reservation WHERE step_id=? ORDER BY id LIMIT 1",
                String.class, ((Number) s.get("id")).longValue());
        v.put("reservationStatus", resStatus.isEmpty() ? null : resStatus.get(0));
        v.put("startReceiptNo", s.get("start_receipt_no"));
        v.put("startedBy", s.get("started_by"));
        v.put("completeReceiptNo", s.get("complete_receipt_no"));
        v.put("completedBy", s.get("completed_by"));
        v.put("beforeThickness", jsonNum(asDecimal(s.get("before_thickness"))));
        v.put("measuredThickness", jsonNum(asDecimal(s.get("measured_thickness"))));
        v.put("actualRemove", jsonNum(asDecimal(s.get("actual_remove"))));
        v.put("measurementNo", s.get("measurement_no"));
        v.put("qaDecision", s.get("qa_decision"));
        v.put("canStart", "READY".equals(s.get("status")));
        v.put("canCancel", List.of("PLANNED", "READY").contains(s.get("status")));
        v.put("needsMeasurement", "COMPLETED".equals(s.get("status")));
        return v;
    }

    private List<Map<String, Object>> buildTempRoute(Map<String, Object> c, List<Object> flatSteps) {
        List<Map<String, Object>> route = new ArrayList<>();
        int i = 0;
        for (Object o : flatSteps) {
            i++;
            @SuppressWarnings("unchecked")
            Map<String, Object> sv = (Map<String, Object>) o;
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("order", i);
            node.put("type", "REWORK_THINNING");
            node.put("stepNo", sv.get("stepNo"));
            node.put("code", "TEMP-RW-" + sv.get("recipeCode"));
            node.put("name", "临时路由·厚度减薄(" + sv.get("removeUnits") + ")");
            node.put("recipeCode", sv.get("recipeCode"));
            node.put("removeUnits", sv.get("removeUnits"));
            node.put("resourceNo", sv.get("resourceNo"));
            node.put("reservationNo", sv.get("reservationNo"));
            node.put("status", sv.get("status"));
            node.put("gate", "加工完工后必须录入新厚度复测，并由质量结论 CONTINUE 才能进入下一步；厚度合格即终止");
            route.add(node);

            Map<String, Object> measure = new LinkedHashMap<>();
            measure.put("order", i * 100 + 1);
            measure.put("type", "THICKNESS_RETEST");
            measure.put("stepNo", sv.get("stepNo"));
            measure.put("measurementNo", sv.get("measurementNo"));
            measure.put("measuredThickness", sv.get("measuredThickness"));
            measure.put("status", sv.get("measurementNo") == null ? "PENDING" : "DONE");
            route.add(measure);

            Map<String, Object> qa = new LinkedHashMap<>();
            qa.put("order", i * 100 + 2);
            qa.put("type", "QUALITY_CONCLUSION");
            qa.put("stepNo", sv.get("stepNo"));
            qa.put("decision", sv.get("qaDecision"));
            qa.put("status", sv.get("qaDecision") == null ? "PENDING" : sv.get("qaDecision"));
            route.add(qa);
        }
        Map<String, Object> ret = new LinkedHashMap<>();
        ret.put("order", 9000);
        ret.put("type", "RETURN_TO_ROUTE");
        ret.put("stepSeq", c.get("return_step_seq"));
        ret.put("stepName", c.get("return_step_name"));
        ret.put("rule", "全部复测通过并 RELEASE 后，回到被中断工序的正确后继；失败/报废则留在处置队列");
        route.add(ret);
        return route;
    }

    // ======================================================================
    // 内部：解析 / 锁 / 统计 / 杂项
    // ======================================================================

    private List<BigDecimal> parsePlanRemovals(Map<String, Object> body) {
        List<BigDecimal> plan = new ArrayList<>();
        Object stepsObj = body.get("steps");
        if (stepsObj instanceof List<?> list && !list.isEmpty()) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mm = (Map<String, Object>) m;
                    plan.add(normalizeRemoveUnits(
                            firstString(mm, List.of("recipeCode", "recipe", "code")),
                            firstDecimal(mm, List.of("removeUnits", "removal", "remove", "amount"))));
                } else {
                    plan.add(normalizeRemoveUnits(item, null));
                }
            }
            return plan;
        }
        Object removalsObj = body.get("removals");
        if (removalsObj == null) {
            removalsObj = body.get("removeSequence");
        }
        if (removalsObj instanceof List<?> list && !list.isEmpty()) {
            for (Object x : list) {
                plan.add(normalizeRemoveUnits(null, x));
            }
            return plan;
        }
        BigDecimal single = firstDecimal(body, List.of("removeUnits", "removal", "remove", "amount", "removeThickness"));
        String recipe = firstString(body, List.of("recipeCode", "recipe"));
        Integer passes = intOrNull(body.get("passes"));
        if (passes == null) {
            passes = intOrNull(body.get("stepCount"));
        }
        if (passes == null) {
            passes = intOrNull(body.get("count"));
        }
        if (passes != null && passes > 0) {
            BigDecimal ru = normalizeRemoveUnits(recipe, single);
            for (int i = 0; i < passes; i++) {
                plan.add(ru);
            }
            return plan;
        }
        String mode = firstString(body, List.of("mode", "planType", "authorizationType"));
        if ("PLAN".equalsIgnoreCase(mode) || "PRE_APPROVED".equalsIgnoreCase(mode)
                || "MULTI".equalsIgnoreCase(mode)) {
            throw ApiException.badRequest("REWORK_STEPS_REQUIRED",
                    "预批计划必须通过 steps / removals / passes+removeUnits 给出步骤");
        }
        if (single != null || recipe != null) {
            plan.add(normalizeRemoveUnits(recipe, single));
        }
        return plan;
    }

    private String resolveMode(Map<String, Object> body, int size) {
        String mode = firstString(body, List.of("mode", "planType", "authorizationType"));
        if (mode != null) {
            String m = mode.trim().toUpperCase();
            if (m.contains("PLAN") || m.contains("PRE") || m.contains("MULTI")) {
                return "PLAN";
            }
            if (m.contains("SINGLE") || m.contains("ONCE") || m.contains("ONE")) {
                return "SINGLE";
            }
        }
        return size > 1 ? "PLAN" : "SINGLE";
    }

    private String resourceForStep(Map<String, Object> body, int index, String fallback) {
        Object stepsObj = body.get("steps");
        if (stepsObj instanceof List<?> list && index < list.size() && list.get(index) instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mm = (Map<String, Object>) m;
            String r = firstString(mm, List.of("resourceNo", "resource", "equipmentNo", "toolNo"));
            if (r != null) {
                return r;
            }
        }
        return fallback;
    }

    private int resolveInterruptedSeq(Map<String, Object> body, Lot lot) {
        Integer explicit = firstDecimal(body, List.of("interruptedStepSeq", "stepSeq", "seq")) == null
                ? null
                : firstDecimal(body, List.of("interruptedStepSeq", "stepSeq", "seq")).intValue();
        if (explicit != null) {
            Integer cnt = dao.jdbc().queryForObject(
                    "SELECT count(*) FROM route_step WHERE route_id=? AND seq=?",
                    Integer.class, lot.routeId(), explicit);
            if (lot.routeId() != null && (cnt == null || cnt == 0)) {
                throw ApiException.badRequest("STEP_NOT_FOUND", "路线中不存在 seq=" + explicit + " 的工序");
            }
            return explicit;
        }
        // 缺省取最近一条已完工履历对应的工序（厚度通常在该工序加工后测得），否则取当前工序。
        Integer lastCompleted = dao.jdbc().query(
                "SELECT step_seq FROM lot_history WHERE lot_id=? AND status='COMPLETED' " +
                        "ORDER BY id DESC LIMIT 1",
                rs -> rs.next() ? rs.getInt("step_seq") : null, lot.id());
        return lastCompleted != null ? lastCompleted : lot.currentStepSeq();
    }

    private String resolveMeasurableStepNo(String caseNo) {
        Map<String, Object> c = lockCase(caseNo);
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT step_no FROM rework_step WHERE case_id=? AND status='COMPLETED' " +
                        "AND measured_thickness IS NULL ORDER BY step_index DESC, id DESC LIMIT 1", idOf(c));
        if (rows.isEmpty()) {
            throw ApiException.conflict("NO_MEASURABLE_STEP",
                    "案件 " + caseNo + " 没有“已完工待复测”的步骤；请先让机台完成当前加工");
        }
        return (String) rows.get(0).get("step_no");
    }

    private Map<String, Object> resolveConclusionStep(long caseId, String targetStepNo) {
        if (targetStepNo != null) {
            return lockStep(targetStepNo);
        }
        List<Map<String, Object>> measured = dao.jdbc().queryForList(
                "SELECT * FROM rework_step WHERE case_id=? AND measured_thickness IS NOT NULL " +
                        "ORDER BY measured_at DESC NULLS LAST, id DESC LIMIT 1 FOR UPDATE", caseId);
        if (!measured.isEmpty()) {
            return measured.get(0);
        }
        // 还没有已测量步时，允许定位“最新完工待测量”步，供结论体内联 thickness 一次提交。
        List<Map<String, Object>> completed = dao.jdbc().queryForList(
                "SELECT * FROM rework_step WHERE case_id=? AND status='COMPLETED' " +
                        "AND measured_thickness IS NULL ORDER BY completed_at DESC NULLS LAST, id DESC LIMIT 1 FOR UPDATE",
                caseId);
        if (!completed.isEmpty()) {
            return completed.get(0);
        }
        throw ApiException.conflict("MEASUREMENT_REQUIRED", "案件还没有任何可结论的加工/复测，请先完成一次加工并录入厚度复测");
    }

    /** 复测落库的核心写逻辑（独立复测接口与“复测+结论”合并提交共用）。 */
    private void applyMeasurement(Map<String, Object> c, Lot lot, Map<String, Object> s,
                                  BigDecimal thickness, String retestNo, Actor actor) {
        long caseId = idOf(c);
        String stepNo = (String) s.get("step_no");
        BigDecimal before = asDecimal(c.get("latest_thickness"));
        if (before == null) {
            before = asDecimal(s.get("before_thickness"));
        }
        BigDecimal actualRemove = before == null ? null : before.subtract(thickness);
        String effectiveNo = retestNo != null ? retestNo : ids.next("RTM");

        dao.jdbc().update(
                "UPDATE rework_step SET status='MEASURED', before_thickness=?, measured_thickness=?, " +
                        "actual_remove=?, measurement_no=?, measured_by=?, measured_at=now(), version=version+1 " +
                        "WHERE id=?",
                before, thickness, actualRemove, effectiveNo, actor.displayName(), idOf(s));
        dao.jdbc().update(
                "UPDATE rework_case SET latest_thickness=?, status='PENDING_QA', updated_at=now() WHERE id=?",
                thickness, caseId);
        dao.jdbc().update("UPDATE lot SET latest_thickness=?, updated_at=now() WHERE id=?", thickness, lot.id());
        dao.jdbc().update(
                "INSERT INTO rework_measurement(measurement_no, step_no, case_no, lot_id, thickness, " +
                        "actual_remove, received_by) VALUES (?,?,?,?,?,?,?)",
                effectiveNo, stepNo, c.get("case_no"), lot.id(), thickness, actualRemove, actor.displayName());

        s.put("measurement_no", effectiveNo);
        s.put("actual_remove", actualRemove);
        if (isQualified(thickness)) {
            cancelAllUnstarted(caseId, "AUTO_STOP_QUALIFIED",
                    "复测厚度 " + num(thickness) + " 已合格，按停止条件撤销尚未使用的加工步骤", actor);
        }
    }

    private List<String> cancelAllUnstarted(long caseId, String reasonCode, String reason, Actor actor) {
        List<Map<String, Object>> unstarted = dao.jdbc().queryForList(
                "SELECT * FROM rework_step WHERE case_id=? AND status IN ('PLANNED','READY')", caseId);
        List<String> released = new ArrayList<>();
        for (Map<String, Object> s : unstarted) {
            dao.jdbc().update(
                    "UPDATE rework_step SET status='CANCELLED', cancel_reason=?, cancelled_by=?, cancelled_at=now(), " +
                            "version=version+1 WHERE id=?",
                    reasonCode + ": " + reason, actor == null ? "SYSTEM" : actor.displayName(), idOf(s));
            int n = dao.jdbc().update(
                    "UPDATE rework_reservation SET status='RELEASED', released_at=now(), release_reason=? " +
                            "WHERE step_id=? AND status='HELD'",
                    reasonCode + ": " + reason, idOf(s));
            if (n > 0 && s.get("reservation_no") != null) {
                released.add((String) s.get("reservation_no"));
            }
        }
        return released;
    }

    private void stampQa(long stepId, String decision, Actor actor, String conclusionNo) {
        int rows = dao.jdbc().update(
                "UPDATE rework_step SET qa_decision=?, qa_by=?, qa_at=now(), conclusion_no=COALESCE(?, conclusion_no) " +
                        "WHERE id=? AND qa_decision IS NULL",
                decision, actor.displayName(), conclusionNo, stepId);
        if (rows == 0) {
            throw ApiException.conflict("CONCLUSION_ALREADY_RECORDED", "该步骤已存在质量结论，不能重复结论");
        }
    }

    private void ensureEnteredHistory(long lotId, int seq, RouteStep ret) {
        Integer open = dao.jdbc().queryForObject(
                "SELECT count(*) FROM lot_history WHERE lot_id=? AND step_seq=? AND status IN ('ENTERED','IN_PROCESS')",
                Integer.class, lotId, seq);
        if (open != null && open > 0) {
            return;
        }
        String stepCode = ret == null ? null : ret.stepCode();
        String stepName = ret == null ? ("工序-" + seq) : ret.stepName();
        int attempt = dao.jdbc().queryForObject(
                "SELECT coalesce(max(attempt_no),0)+1 FROM lot_history WHERE lot_id=? AND step_seq=?",
                Integer.class, lotId, seq);
        dao.jdbc().update(
                "INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, step_code, step_name, " +
                        "rework, status) VALUES (?,?,?,?,?,?,FALSE,'ENTERED')",
                ids.next("HIS"), lotId, attempt, seq, stepCode, stepName);
    }

    private void touchOrderProgress(long lotId) {
        List<Map<String, Object>> orders = dao.jdbc().queryForList(
                "SELECT DISTINCT o.id FROM production_order o JOIN lot l ON l.order_id=o.id WHERE l.id=?", lotId);
        for (Map<String, Object> o : orders) {
            long oid = ((Number) o.get("id")).longValue();
            Long total = dao.jdbc().queryForObject("SELECT count(*) FROM lot WHERE order_id=?", Long.class, oid);
            Long terminal = dao.jdbc().queryForObject(
                    "SELECT count(*) FROM lot WHERE order_id=? AND dispatch_status IN ('COMPLETED','SCRAPPED')",
                    Long.class, oid);
            if (total != null && total > 0 && terminal != null && terminal.equals(total)) {
                dao.jdbc().update("UPDATE production_order SET status='COMPLETED', completed_at=now() WHERE id=?", oid);
            } else {
                dao.jdbc().update(
                        "UPDATE production_order SET status='IN_PROGRESS' WHERE id=? AND status='RELEASED'", oid);
            }
        }
    }

    private LifetimeTotals lifetimeTotals(long lotId) {
        Map<String, Object> row = dao.jdbc().queryForMap(
                "SELECT " +
                        "count(*) FILTER (WHERE complete_receipt_no IS NOT NULL) AS completed_passes, " +
                        "coalesce(sum(actual_remove) FILTER (WHERE actual_remove IS NOT NULL),0) AS actual_removal, " +
                        "count(*) FILTER (WHERE status <> 'CANCELLED') AS committed_steps, " +
                        "count(*) FILTER (WHERE status='CANCELLED') AS cancelled_steps " +
                        "FROM rework_step WHERE lot_id=?", lotId);
        int completed = ((Number) row.get("completed_passes")).intValue();
        int committed = ((Number) row.get("committed_steps")).intValue();
        int cancelled = ((Number) row.get("cancelled_steps")).intValue();
        BigDecimal removal = asDecimal(row.get("actual_removal"));
        if (removal == null) {
            removal = BigDecimal.ZERO;
        }
        return new LifetimeTotals(completed, committed, cancelled, removal);
    }

    private boolean isCapBreached(long lotId) {
        return lifetimeTotals(lotId).actualRemoval.compareTo(MAX_REMOVAL) > 0;
    }

    private record LifetimeTotals(int completedPasses, int committedSteps, int cancelledSteps,
                                  BigDecimal actualRemoval) {
    }

    private ApiException limitExceeded(Lot lot, LifetimeTotals t, String code, String msg) {
        return new ApiException(org.springframework.http.HttpStatus.CONFLICT, code, msg,
                Map.of("lotNo", lot.lotNo(), "lifetimeReworkCount", t.completedPasses,
                        "committedSteps", t.committedSteps,
                        "cumulativeActualRemoval", jsonNum(t.actualRemoval),
                        "maxReworkPasses", MAX_PASSES, "maxRemoval", MAX_REMOVAL));
    }

    private ApiException limitWithTotals(Lot lot, String code, String msg) {
        return limitExceeded(lot, lifetimeTotals(lot.id()), code, msg);
    }

    private Map<String, Object> staleDetails(Map<String, Object> c, String stepNo) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("currentCaseNo", c.get("case_no"));
        d.put("caseStatus", c.get("status"));
        d.put("referencedStepNo", stepNo);
        d.put("currentAuthorizationAdvanced", false);
        return d;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseStopConditions(Map<String, Object> a) {
        Object json = a.get("stop_conditions_json");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("goodMin", GOOD_MIN);
        m.put("goodMax", GOOD_MAX);
        m.put("maxPasses", MAX_PASSES);
        m.put("maxRemoval", MAX_REMOVAL);
        m.put("measurementRequiredAfterEachPass", true);
        m.put("stopWhenQualified", true);
        if (json != null) {
            m.put("raw", String.valueOf(json));
        }
        return m;
    }

    private String normalizeDecision(String d) {
        if (d == null || d.isBlank()) {
            throw ApiException.badRequest("DECISION_REQUIRED",
                    "必须提供 decision: RELEASE（放行）/ CONTINUE（继续）/ SCRAP（报废）");
        }
        String x = d.trim().toUpperCase();
        return switch (x) {
            case "RELEASE", "PASS", "OK", "APPROVE", "放行" -> "RELEASE";
            case "CONTINUE", "NEXT", "MORE", "继续" -> "CONTINUE";
            case "SCRAP", "REJECT", "FAIL", "报废" -> "SCRAP";
            default -> throw ApiException.badRequest("BAD_DECISION",
                    "decision 仅支持 RELEASE / CONTINUE / SCRAP，收到: " + d);
        };
    }

    // ----- 锁与基础 JDBC -----

    private Lot lockLot(String lotNo) {
        List<Lot> lots = dao.lockLotsByNosOrdered(List.of(lotNo));
        if (lots.isEmpty()) {
            throw ApiException.notFound("LOT_NOT_FOUND", "批次不存在: " + lotNo);
        }
        return lots.get(0);
    }

    private Lot lockLotById(long lotId) {
        return dao.jdbc().queryForObject("SELECT * FROM lot WHERE id=? FOR UPDATE", Lot.MAPPER, lotId);
    }

    private Map<String, Object> lockCase(String caseNo) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT * FROM rework_case WHERE case_no=? FOR UPDATE", caseNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("REWORK_CASE_NOT_FOUND", "返工案件不存在: " + caseNo);
        }
        return rows.get(0);
    }

    private Map<String, Object> lockCaseById(long caseId) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT * FROM rework_case WHERE id=? FOR UPDATE", caseId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("REWORK_CASE_NOT_FOUND", "返工案件 id=" + caseId + " 不存在");
        }
        return rows.get(0);
    }

    private Map<String, Object> lockStep(String stepNo) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT * FROM rework_step WHERE step_no=? FOR UPDATE", stepNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("REWORK_STEP_NOT_FOUND", "返工加工步不存在: " + stepNo);
        }
        return rows.get(0);
    }

    private Map<String, Object> findOpenCase(long lotId) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT * FROM rework_case WHERE lot_id=? AND status NOT IN ('RELEASED','SCRAPPED') " +
                        "ORDER BY id DESC LIMIT 1", lotId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String requireLotNoForStep(String stepNo) {
        List<String> nos = dao.jdbc().queryForList(
                "SELECT lot_no FROM rework_step rs JOIN rework_case rc ON rc.id=rs.case_id " +
                        "WHERE rs.step_no=?", String.class, stepNo);
        if (nos.isEmpty()) {
            throw ApiException.notFound("REWORK_STEP_NOT_FOUND", "返工加工步不存在: " + stepNo);
        }
        return nos.get(0);
    }

    private long idOf(Map<String, Object> row) {
        return ((Number) row.get("id")).longValue();
    }

    private Long queryForLong(String sql, Object... args) {
        return dao.jdbc().queryForObject(sql, Long.class, args);
    }

    private Integer queryForInt(String sql, Object... args) {
        return dao.jdbc().queryForObject(sql, Integer.class, args);
    }

    private String queryForString(String sql, Object... args) {
        return dao.jdbc().queryForObject(sql, String.class, args);
    }

    private Object queryScalar(String sql, Object... args) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(sql, args);
        return rows.isEmpty() ? null : rows.get(0).values().iterator().next();
    }

    private Integer intOrNull(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Object jsonNum(BigDecimal v) {
        if (v == null) {
            return null;
        }
        try {
            BigDecimal stripped = v.stripTrailingZeros();
            if (stripped.scale() <= 0) {
                return stripped.intValueExact();
            }
            return stripped.doubleValue();
        } catch (ArithmeticException e) {
            return v.doubleValue();
        }
    }

    private String num(BigDecimal v) {
        Object j = jsonNum(v);
        return j == null ? "?" : String.valueOf(j);
    }
}
