package com.example.fabdispatch.rework;

import com.example.fabdispatch.common.ApiException;

import java.math.BigDecimal;
import java.util.List;

/**
 * 厚度有限返工的虚构工艺常量与规则。
 *
 * <ul>
 *   <li>合格厚度区间 90~100（含边界）；&gt;100 超厚可减薄返工，&lt;90 过薄无法靠去除修复；</li>
 *   <li>返工配方仅两档名义去除量：3 与 5；</li>
 *   <li>每批终身最多返工 2 次，累计“实际”去除不超过 12；</li>
 *   <li>每次加工结束必须取得新的厚度复测，未测不能继续。</li>
 * </ul>
 */
public final class ReworkRules {

    private ReworkRules() {
    }

    public static final BigDecimal GOOD_MIN = new BigDecimal("90");
    public static final BigDecimal GOOD_MAX = new BigDecimal("100");
    public static final int MAX_PASSES = 2;
    public static final BigDecimal MAX_REMOVAL = new BigDecimal("12");

    public static final String RECIPE_R3 = "THK_R3";
    public static final String RECIPE_R5 = "THK_R5";
    public static final String DEFAULT_RESOURCE = "RW-TOOL-01";

    public static boolean isQualified(BigDecimal thickness) {
        return thickness != null
                && thickness.compareTo(GOOD_MIN) >= 0
                && thickness.compareTo(GOOD_MAX) <= 0;
    }

    public static boolean isOverThick(BigDecimal thickness) {
        return thickness != null && thickness.compareTo(GOOD_MAX) > 0;
    }

    public static boolean isUnderThin(BigDecimal thickness) {
        return thickness != null && thickness.compareTo(GOOD_MIN) < 0;
    }

    /** 把各种配方/去除量写法归一为允许的名义去除量 3 或 5，否则拒绝。 */
    public static BigDecimal normalizeRemoveUnits(Object recipeLike, Object removeLike) {
        BigDecimal remove = asDecimal(removeLike);
        if (remove == null && recipeLike != null) {
            String s = String.valueOf(recipeLike).trim().toUpperCase().replaceAll("[\\s-]", "_");
            switch (s) {
                case "THK_R3", "RW_R3", "R3", "RW3", "REMOVE_3", "POLISH3", "ETCH3", "3" -> remove = new BigDecimal("3");
                case "THK_R5", "RW_R5", "R5", "RW5", "REMOVE_5", "POLISH5", "ETCH5", "5" -> remove = new BigDecimal("5");
                default -> {
                    // 形如 THK_R5 / RECIPE_5 的兜底：取末尾数字
                    String digits = s.replaceAll(".*?(\\d+)$", "$1");
                    if (digits.matches("\\d+")) {
                        BigDecimal guess = new BigDecimal(digits);
                        if (guess.compareTo(new BigDecimal("3")) == 0 || guess.compareTo(new BigDecimal("5")) == 0) {
                            remove = guess;
                        }
                    }
                }
            }
        }
        if (remove == null) {
            throw ApiException.badRequest("REWORK_RECIPE_REQUIRED",
                    "必须指定返工配方或去除量：仅支持去除 3（THK_R3）或 5（THK_R5）个厚度单位");
        }
        if (remove.compareTo(new BigDecimal("3")) != 0 && remove.compareTo(new BigDecimal("5")) != 0) {
            throw ApiException.badRequest("UNSUPPORTED_REWORK_RECIPE",
                    "虚构工艺只允许去除 3 或 5 个厚度单位，本次请求去除量=" + remove);
        }
        return remove;
    }

    public static String recipeCodeFor(BigDecimal removeUnits) {
        return removeUnits.compareTo(new BigDecimal("3")) == 0 ? RECIPE_R3 : RECIPE_R5;
    }

    public static BigDecimal asDecimal(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof BigDecimal bd) {
            return bd;
        }
        if (o instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("INVALID_NUMBER", "无法解析为数值: " + s);
        }
    }

    /**
     * 把常见嵌套包装（data/payload/measurement/retest/request）里的字段提升到顶层，
     * 顶层已有同名字段时不覆盖，从而兼容扁平与嵌套两种请求写法。不修改入参 Map。
     */
    @SuppressWarnings("unchecked")
    public static java.util.Map<String, Object> mergeNested(java.util.Map<String, Object> body) {
        java.util.Map<String, Object> merged = new java.util.LinkedHashMap<>();
        if (body != null) {
            for (String wrap : List.of("data", "payload", "request", "measurement", "retest", "result")) {
                Object nested = body.get(wrap);
                if (nested instanceof java.util.Map<?, ?> nm) {
                    nm.forEach((k, v) -> merged.putIfAbsent(String.valueOf(k), v));
                }
            }
            merged.putAll(body); // 顶层字段优先
        }
        return merged;
    }

    public static String firstString(java.util.Map<String, Object> body, List<String> keys) {        if (body == null) {
            return null;
        }
        for (String k : keys) {
            Object v = body.get(k);
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v).trim();
            }
        }
        return null;
    }

    public static BigDecimal firstDecimal(java.util.Map<String, Object> body, List<String> keys) {
        if (body == null) {
            return null;
        }
        for (String k : keys) {
            Object v = body.get(k);
            if (v != null && !String.valueOf(v).isBlank()) {
                return asDecimal(v);
            }
        }
        return null;
    }
}
