package com.example.fabdispatch.rework;

import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 厚度超规有限返工接口：返工申请 → 工程师授权（预批计划/单次）→ 临时路由与机台消费
 * → 复测接收 → 质量结论（放行/继续/报废）→ 正确后继 / 处置队列。
 *
 * <p>所有写接口同时接受常见别名字段（如 thickness/measuredThickness、decision/verdict），
 * 响应内也给出多组同义字段，便于不同调用方与端到端脚本核对。
 */
@Tag(name = "10-厚度有限返工：申请/授权/临时路由/复测/质量结论")
@RestController
@RequestMapping("/api/rework")
public class ReworkController {

    private final ReworkService service;

    public ReworkController(ReworkService service) {
        this.service = service;
    }

    // --------------------------------------------------------------- 申请

    @Operation(summary = "返工申请：厚度超规批次进入 REWORK_PROCESSING，入处置队列，订单停在返工处理中")
    @RequireRoles({"QUALITY", "ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/requests")
    public Map<String, Object> createRequest(@RequestBody(required = false) Map<String, Object> body) {
        return service.createRequest(body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "返工申请（路径带 lotNo 的别名）")
    @RequireRoles({"QUALITY", "ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/lots/{lotNo}/requests")
    public Map<String, Object> createForLot(@PathVariable String lotNo,
                                            @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? new HashMap<>() : new HashMap<>(body);
        b.putIfAbsent("lotNo", lotNo);
        return service.createRequest(b, ActorContext.require());
    }

    @Operation(summary = "返工案件聚合（可传 caseNo，或直接传 lotNo 取最近案件）")
    @GetMapping("/cases/{caseNo}")
    public Map<String, Object> getCase(@PathVariable String caseNo) {
        return service.getCaseByIdOrLot(caseNo);
    }

    @Operation(summary = "返工申请/案件详情别名")
    @GetMapping("/requests/{caseNo}")
    public Map<String, Object> getRequest(@PathVariable String caseNo) {
        return service.getCaseByIdOrLot(caseNo);
    }

    @Operation(summary = "返工案件列表（可按 lotNo/status 过滤）")
    @GetMapping("/cases")
    public List<Map<String, Object>> cases(@RequestParam(required = false) String lotNo,
                                           @RequestParam(required = false) String status) {
        return service.listCases(lotNo, status);
    }

    @Operation(summary = "返工申请列表别名")
    @GetMapping("/requests")
    public List<Map<String, Object>> requests(@RequestParam(required = false) String lotNo,
                                              @RequestParam(required = false) String status) {
        return service.listCases(lotNo, status);
    }

    @Operation(summary = "批次寿命返工台账：累计次数/实际去除量/各次加工，新建申请不会清零")
    @GetMapping("/lots/{lotNo}/ledger")
    public Map<String, Object> ledger(@PathVariable String lotNo) {
        return service.ledger(lotNo);
    }

    // --------------------------------------------------------------- 授权

    @Operation(summary = "工程师授权：PLAN 一次预批多步（中间复测+停止条件+资源预留），或 SINGLE 只批一次")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/requests/{caseNo}/authorizations")
    public Map<String, Object> authorize(@PathVariable String caseNo,
                                         @RequestBody(required = false) Map<String, Object> body) {
        return service.authorize(caseNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "工程师授权（/cases 别名）")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/cases/{caseNo}/authorize")
    public Map<String, Object> authorizeAlias(@PathVariable String caseNo,
                                             @RequestBody(required = false) Map<String, Object> body) {
        return service.authorize(caseNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "工程师授权（顶层，body 带 caseNo/requestNo）")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/authorizations")
    public Map<String, Object> authorizeTopLevel(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? new HashMap<>() : body;
        String caseNo = first(b, "caseNo", "requestNo", "reworkNo");
        if (caseNo == null) {
            throw com.example.fabdispatch.common.ApiException.badRequest(
                    "CASE_NO_REQUIRED", "授权必须在路径给 caseNo，或在 body 提供 caseNo/requestNo");
        }
        return service.authorize(caseNo, b, ActorContext.require());
    }

    @Operation(summary = "工程师撤销尚未开工的步骤：仅释放该步骤仍 HELD 的资源预留")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/steps/{stepNo}/cancel")
    public Map<String, Object> cancelStep(@PathVariable String stepNo,
                                          @RequestBody(required = false) Map<String, Object> body) {
        return service.cancelStep(stepNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    // --------------------------------------------------------------- 机台消费

    @Operation(summary = "机台开工/领取一个授权步骤（只能消费授权内的加工次数）")
    @RequireRoles({"EQUIPMENT", "ADMIN"})
    @PostMapping("/steps/{stepNo}/start")
    public Map<String, Object> start(@PathVariable String stepNo,
                                    @RequestBody(required = false) Map<String, Object> body) {
        return service.startStep(stepNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "机台完工回执（幂等；重复/迟到消息不重复计数、不推进当前授权）")
    @RequireRoles({"EQUIPMENT", "ADMIN"})
    @PostMapping("/steps/{stepNo}/complete")
    public Map<String, Object> complete(@PathVariable String stepNo,
                                        @RequestBody(required = false) Map<String, Object> body) {
        return service.completeStep(stepNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    // --------------------------------------------------------------- 复测

    @Operation(summary = "复测接收：为刚完工的步骤录入新厚度（同复测单/同值重传幂等）")
    @RequireRoles({"QUALITY", "EQUIPMENT", "ADMIN"})
    @PostMapping("/steps/{stepNo}/measurements")
    public Map<String, Object> measure(@PathVariable String stepNo,
                                       @RequestBody(required = false) Map<String, Object> body) {
        return service.receiveMeasurement(stepNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "复测接收（顶层；body 可给 stepNo，或给 caseNo 自动定位待测量步骤）")
    @RequireRoles({"QUALITY", "EQUIPMENT", "ADMIN"})
    @PostMapping("/retests")
    public Map<String, Object> retest(@RequestBody(required = false) Map<String, Object> body) {
        return service.receiveRetestTopLevel(body == null ? new HashMap<>() : body, ActorContext.require());
    }

    // --------------------------------------------------------------- 质量结论

    @Operation(summary = "质量结论：RELEASE 放行回正确后继 / CONTINUE 继续 / SCRAP 报废留处置队列")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/cases/{caseNo}/conclusions")
    public Map<String, Object> conclude(@PathVariable String caseNo,
                                        @RequestBody(required = false) Map<String, Object> body) {
        return service.conclude(caseNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "质量结论（/requests 别名）")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/requests/{caseNo}/conclusion")
    public Map<String, Object> concludeRequest(@PathVariable String caseNo,
                                              @RequestBody(required = false) Map<String, Object> body) {
        return service.conclude(caseNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "质量结论（顶层，body 带 caseNo + decision）")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/conclusions")
    public Map<String, Object> concludeTop(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? new HashMap<>() : body;
        String caseNo = first(b, "caseNo", "requestNo", "reworkNo");
        if (caseNo == null) {
            throw com.example.fabdispatch.common.ApiException.badRequest(
                    "CASE_NO_REQUIRED", "结论必须在路径给 caseNo，或在 body 提供 caseNo/requestNo");
        }
        return service.conclude(caseNo, b, ActorContext.require());
    }

    // --------------------------------------------------------------- 临时路由 / 处置队列

    @Operation(summary = "临时路由：授权生成的减薄步骤 + 每步复测/质量门 + 放行后返回的正确后继")
    @GetMapping("/cases/{caseNo}/temp-route")
    public Object tempRoute(@PathVariable String caseNo) {
        Map<String, Object> v = service.getCaseByIdOrLot(caseNo);
        return v.get("tempRoute");
    }

    @Operation(summary = "质量处置队列（默认 OPEN；报废/失败项保留在 OPEN，放行项 RESOLVED）")
    @GetMapping("/disposition-queue")
    public List<Map<String, Object>> queue(@RequestParam(required = false, defaultValue = "OPEN") String status) {
        return service.dispositionQueue(status);
    }

    @Operation(summary = "处置队列项实物处置完成后关闭")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/disposition-queue/{dqNo}/resolve")
    public Map<String, Object> resolveDq(@PathVariable String dqNo,
                                         @RequestBody(required = false) Map<String, Object> body) {
        return service.resolveDisposition(dqNo, body, ActorContext.require());
    }

    private static String first(Map<String, Object> b, String... keys) {
        for (String k : keys) {
            Object v = b.get(k);
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v).trim();
            }
        }
        return null;
    }
}
