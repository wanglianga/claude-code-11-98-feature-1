package com.example.fabdispatch.data;

import com.example.fabdispatch.domain.Lot;
import com.example.fabdispatch.domain.RouteStep;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 对外 Map 视图组装：统一补充截止时间、当前工序、订单号等派生字段。
 */
public final class Views {

    private Views() {
    }

    public static Map<String, Object> lot(Lot lot, MasterDataDao dao) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lotNo", lot.lotNo());
        m.put("waferCount", lot.waferCount());
        m.put("currentStepSeq", lot.currentStepSeq());
        m.put("prevActualEndAt", lot.prevActualEndAt());
        m.put("readyAt", lot.prevActualEndAt());
        m.put("waitLimitMinutes", lot.waitLimitMinutes());
        m.put("deadline", lot.deadline());
        m.put("latestStartAt", lot.deadline());
        m.put("dispatchStatus", lot.dispatchStatus());
        m.put("qualityState", lot.qualityState());
        m.put("qualVersion", lot.qualVersion());
        m.put("openHoldCount", lot.openHoldCount());
        m.put("reworkCount", lot.reworkCount());
        m.put("completedAt", lot.completedAt());

        // 厚度返工特性：在标准批次 DTO 上同步暴露厚度（thickness 为最新厚度别名）
        var thkRows = dao.jdbc().queryForList(
                "SELECT initial_thickness, latest_thickness FROM lot WHERE id=?", lot.id());
        if (!thkRows.isEmpty()) {
            var t = thkRows.get(0);
            m.put("initialThickness", t.get("initial_thickness"));
            m.put("latestThickness", t.get("latest_thickness"));
            m.put("thickness", t.get("latest_thickness"));
        }

        if (lot.routeId() != null) {
            dao.findStep(lot.routeId(), lot.currentStepSeq()).ifPresent(s -> {
                m.put("stepCode", s.stepCode());
                m.put("stepName", s.stepName());
                m.put("requiredRecipeCode", s.requiredRecipeCode());
            });
        }
        if (lot.orderId() != null) {
            m.putAll(dao.lotOrderInfo(lot.id()));
        }
        return m;
    }

    public static Map<String, Object> step(RouteStep s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", s.seq());
        m.put("stepCode", s.stepCode());
        m.put("stepName", s.stepName());
        m.put("requiredRecipeCode", s.requiredRecipeCode());
        m.put("waitLimitMinutes", s.waitLimitMinutes());
        return m;
    }
}
