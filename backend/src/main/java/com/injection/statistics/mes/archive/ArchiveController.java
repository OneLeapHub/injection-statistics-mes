package com.injection.statistics.mes.archive;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.common.ApiResponse;
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.auth.UserDirectoryService;
import com.injection.statistics.mes.integration.FeishuContactArchiveService;
import com.injection.statistics.mes.integration.FeishuEmployeeArchiveService;
import com.injection.statistics.mes.integration.HubClient;
import com.injection.statistics.mes.sync.SyncLog;
import com.injection.statistics.mes.sync.SyncLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/archives")
@RequiredArgsConstructor
public class ArchiveController {
    private final ArchiveRecordMapper mapper;
    private final SyncLogMapper syncLogMapper;
    private final ObjectMapper objectMapper;
    private final FeishuEmployeeArchiveService feishuEmployeeArchiveService;
    private final FeishuContactArchiveService feishuContactArchiveService;
    private final MaterialArchiveService materialArchiveService;
    private final UserDirectoryService userDirectoryService;

    @GetMapping
    public ApiResponse<List<JsonNode>> list(@RequestParam(defaultValue = "person") String seg,
                                            @RequestParam(required = false) String keyword) {
        List<ArchiveRecord> records = mapper.selectList(Wrappers.<ArchiveRecord>lambdaQuery()
                .eq(ArchiveRecord::getSeg, seg).orderByAsc(ArchiveRecord::getId));
        List<JsonNode> result = new ArrayList<>();
        String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        for (ArchiveRecord r : records) {
            try {
                JsonNode node = objectMapper.readTree(r.getPayload());
                String text = node.toString().toLowerCase();
                if (kw.isEmpty() || text.contains(kw)) {
                    if (node instanceof ObjectNode on) {
                        on.put("bizId", r.getBizId());
                        on.put("seg", r.getSeg());
                    }
                    result.add(node);
                }
            } catch (Exception ignored) {
            }
        }
        return ApiResponse.ok(result);
    }

    @GetMapping("/{id}")
    public ApiResponse<JsonNode> detail(@PathVariable String id,
                                        @RequestParam(required = false) String seg) {
        ArchiveRecord r = resolve(id, seg);
        if (r == null) throw new BusinessException(404, "档案不存在");
        try {
            return ApiResponse.ok(objectMapper.readTree(r.getPayload()));
        } catch (Exception e) {
            throw new BusinessException("档案内容解析失败");
        }
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('SUPERVISOR','ADMIN')")
    @Transactional
    public ApiResponse<Long> save(@RequestBody JsonNode body) {
        String seg = body.path("seg").asText("person");
        String bizId = body.path("id").asText(body.path("bizId").asText("ARC-" + System.currentTimeMillis()));
        String name = body.path("name").asText("未命名档案");
        ArchiveRecord existing = mapper.selectOne(Wrappers.<ArchiveRecord>lambdaQuery()
                .eq(ArchiveRecord::getSeg, seg).eq(ArchiveRecord::getBizId, bizId));
        try {
            if (existing == null) {
                ArchiveRecord r = new ArchiveRecord();
                r.setSeg(seg);
                r.setBizId(bizId);
                r.setName(name);
                r.setCategory(body.path("category").asText(""));
                r.setStatus(body.path("status").asText("在岗"));
                r.setPayload(objectMapper.writeValueAsString(body));
                mapper.insert(r);
                return ApiResponse.ok(r.getId());
            } else {
                existing.setName(name);
                existing.setStatus(body.path("status").asText(existing.getStatus()));
                existing.setPayload(objectMapper.writeValueAsString(body));
                mapper.updateById(existing);
                return ApiResponse.ok(existing.getId());
            }
        } catch (Exception e) {
            throw new BusinessException("档案保存失败：" + e.getMessage());
        }
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ApiResponse<Long> update(@PathVariable String id, @RequestBody JsonNode body) {
        String seg = body.path("seg").asText("person");
        ArchiveRecord existing = resolve(id, seg);
        if (existing == null) throw new BusinessException(404, "档案不存在");
        if (!"person".equals(seg)) throw new BusinessException("仅支持编辑人员档案");
        try {
            JsonNode parsed = objectMapper.readTree(existing.getPayload());
            if (!(parsed instanceof ObjectNode node)) throw new BusinessException("档案内容解析失败");
            String nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            Map<String, String> editable = new LinkedHashMap<>();
            editable.put("name", "姓名");
            editable.put("employeeNo", "工号");
            editable.put("position", "岗位");
            editable.put("workshop", "车间");
            editable.put("team", "班制");
            editable.put("shift", "班次");
            editable.put("rest", "休息制度");
            editable.put("status", "状态");
            editable.put("email", "邮箱");
            boolean changed = false;
            for (Map.Entry<String, String> entry : editable.entrySet()) {
                String key = entry.getKey();
                if (!body.has(key) || body.get(key).isNull()) continue;
                String oldValue = node.path(key).asText("");
                String newValue = body.get(key).asText("").trim();
                if (oldValue.equals(newValue)) continue;
                recordChange(node, nowStr, entry.getValue(), oldValue, newValue);
                node.put(key, newValue);
                changed = true;
                if ("workshop".equals(key)) node.put("department", newValue);
            }
            if (!changed) {
                return ApiResponse.ok(existing.getId());
            }
            String name = node.path("name").asText(existing.getName());
            if (name.isBlank()) throw new BusinessException("姓名不能为空");
            node.put("updatedAt", nowStr);
            node.put("updatedBy", "系统管理员");
            existing.setName(name);
            existing.setStatus(node.path("status").asText(existing.getStatus()));
            existing.setPayload(objectMapper.writeValueAsString(node));
            mapper.updateById(existing);
            return ApiResponse.ok(existing.getId());
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("档案保存失败：" + e.getMessage());
        }
    }

    private void recordChange(ObjectNode node, String at, String field, String before, String after) {
        ArrayNode changes = node.withArray("changes");
        ArrayNode next = objectMapper.createArrayNode();
        ObjectNode item = objectMapper.createObjectNode();
        item.put("at", at);
        item.put("by", "系统管理员");
        item.put("field", field);
        item.put("before", before == null ? "" : before);
        item.put("after", after == null ? "" : after);
        next.add(item);
        next.addAll(changes);
        node.set("changes", next);
    }

    @GetMapping("/{id}/changes")
    public ApiResponse<JsonNode> changes(@PathVariable String id) {
        ArchiveRecord r = resolve(id, null);
        if (r == null) throw new BusinessException(404, "档案不存在");
        try {
            return ApiResponse.ok(objectMapper.readTree(r.getPayload()).path("changes"));
        } catch (Exception e) {
            throw new BusinessException("档案内容解析失败");
        }
    }

    private ArchiveRecord resolve(String id, String seg) {
        if (id != null && id.chars().allMatch(Character::isDigit)) {
            ArchiveRecord byId = mapper.selectById(Long.valueOf(id));
            if (byId != null) return byId;
        }
        var query = Wrappers.<ArchiveRecord>lambdaQuery().eq(ArchiveRecord::getBizId, id).last("LIMIT 1");
        if (seg != null && !seg.isBlank()) query.eq(ArchiveRecord::getSeg, seg);
        return mapper.selectOne(query);
    }

    @PostMapping("/sync")
    @PreAuthorize("hasAnyRole('SUPERVISOR','ADMIN')")
    public ApiResponse<Map<String, Object>> sync(@RequestParam(defaultValue = "person") String type) {
        if (FeishuEmployeeArchiveService.SEG.equals(type)) {
            // 人员档案：优先读取系统「飞书集成」凭证，通过飞书通讯录生成员工档案
            Map<String, Object> personResult;
            try {
                personResult = feishuContactArchiveService.pullFromFeishuContacts();
            } catch (BusinessException e) {
                if (e.getMessage() != null && e.getMessage().contains("请先在系统管理")) {
                    try {
                        personResult = feishuEmployeeArchiveService.pullFromHub();
                    } catch (HubClient.HubApiException hubEx) {
                        throw new BusinessException(hubEx.getStatus(), hubEx.getBizCode(), hubEx.getMessage());
                    }
                } else {
                    throw e;
                }
            }
            // 人员档案同步后同步更新「系统管理 → 用户管理」中的真实飞书员工账号
            userDirectoryService.syncFromFeishuContacts();
            return ApiResponse.ok(personResult);
        }
        if (MaterialArchiveService.SEG.equals(type) || "material".equals(type)) {
            return ApiResponse.ok(materialArchiveService.syncFromWorkOrders());
        }
        SyncLog log = new SyncLog();
        log.setSource("ARCHIVE");
        log.setDirection("pull");
        log.setStatus("SUCCESS");
        long count = mapper.selectCount(Wrappers.<ArchiveRecord>lambdaQuery().eq(ArchiveRecord::getSeg, type));
        log.setTotalCount((int) count);
        log.setSuccessCount((int) count);
        log.setMessage("档案主数据同步完成：" + type + " 共 " + count + " 条");
        log.setStartedAt(LocalDateTime.now());
        log.setFinishedAt(LocalDateTime.now());
        syncLogMapper.insert(log);
        return ApiResponse.ok(Map.of("message", log.getMessage(), "total", count, "syncLogId", log.getId()));
    }
}