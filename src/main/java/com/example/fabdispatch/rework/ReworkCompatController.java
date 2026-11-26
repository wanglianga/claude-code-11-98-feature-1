package com.example.fabdispatch.rework;

import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 兼容性别名：同一套厚度返工能力，额外挂在质量域 / 设备域的常见路径下，
 * 内部完全委托 {@link ReworkService}，行为与 /api/rework/** 一致。
 */
@Tag(name = "10b-厚度返工兼容路径（质量/设备域别名）")
@RestController
public class ReworkCompatController {

    private final ReworkService service;

    public ReworkCompatController(ReworkService service) {
        this.service = service;
    }

    @Operation(summary = "返工申请（质量域别名）")
    @RequireRoles({"QUALITY", "ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/api/quality/rework-requests")
    public Map<String, Object> request(@RequestBody(required = false) Map<String, Object> body) {
        return service.createRequest(body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "返工申请（质量域·批次路径别名）")
    @RequireRoles({"QUALITY", "ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/api/quality/lots/{lotNo}/rework-requests")
    public Map<String, Object> requestForLot(@PathVariable String lotNo,
                                            @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? new HashMap<>() : new HashMap<>(body);
        b.putIfAbsent("lotNo", lotNo);
        return service.createRequest(b, ActorContext.require());
    }

    @Operation(summary = "工程师授权（质量域别名，ENGINEER/ADMIN）")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/api/quality/rework-cases/{caseNo}/authorize")
    public Map<String, Object> authorize(@PathVariable String caseNo,
                                         @RequestBody(required = false) Map<String, Object> body) {
        return service.authorize(caseNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "复测接收（质量域顶层别名）")
    @RequireRoles({"QUALITY", "EQUIPMENT", "ADMIN"})
    @PostMapping("/api/quality/retests")
    public Map<String, Object> retest(@RequestBody(required = false) Map<String, Object> body) {
        return service.receiveRetestTopLevel(body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "质量结论（质量域别名）")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/api/quality/rework-cases/{caseNo}/conclusion")
    public Map<String, Object> conclusion(@PathVariable String caseNo,
                                          @RequestBody(required = false) Map<String, Object> body) {
        return service.conclude(caseNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "返工处置队列（质量域别名）")
    @GetMapping("/api/quality/disposition-queue")
    public List<Map<String, Object>> queue(@org.springframework.web.bind.annotation.RequestParam(
            required = false, defaultValue = "OPEN") String status) {
        return service.dispositionQueue(status);
    }

    @Operation(summary = "机台开工返工步（设备域别名）")
    @RequireRoles({"EQUIPMENT", "ADMIN"})
    @PostMapping("/api/equipment/rework-steps/{stepNo}/start")
    public Map<String, Object> start(@PathVariable String stepNo,
                                     @RequestBody(required = false) Map<String, Object> body) {
        return service.startStep(stepNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }

    @Operation(summary = "机台完工返工步（设备域别名，幂等/防迟到推进）")
    @RequireRoles({"EQUIPMENT", "ADMIN"})
    @PostMapping("/api/equipment/rework-steps/{stepNo}/complete")
    public Map<String, Object> complete(@PathVariable String stepNo,
                                        @RequestBody(required = false) Map<String, Object> body) {
        return service.completeStep(stepNo, body == null ? new HashMap<>() : body, ActorContext.require());
    }
}
