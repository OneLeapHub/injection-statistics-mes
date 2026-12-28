package com.injection.statistics.mes.archive;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.order.WorkOrder;
import com.injection.statistics.mes.order.WorkOrderMapper;
import com.injection.statistics.mes.sync.SyncLog;
import com.injection.statistics.mes.sync.SyncLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 从已同步的金蝶工单明细提取物料档案（按物料编码去重）。
 */
@Service
@RequiredArgsConstructor
public class MaterialArchiveService {
    public static final String SEG = "product";
    public static final String SOURCE = "KINGDEE_WORK_ORDER";
    private static final String ARCHIVE_CATEGORY = "物料档案";
    private static final String SYNC_BY = "金蝶工单同步";
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final WorkOrderMapper workOrderMapper;
    private final ArchiveRecordMapper archiveMapper;
    private final SyncLogMapper syncLogMapper;
    private final ObjectMapper objectMapper;

    private static class MaterialRow {
        String code;
        String name = "";
        String spec = "";
        String mold = "";
        String workshop = "";
    }

    @Transactional
    public Map<String, Object> syncFromWorkOrders() {
        LocalDateTime startedAt = LocalDateTime.now();
        List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .orderByAsc(WorkOrder::getMaterial).orderByAsc(WorkOrder::getId));
        Map<String, MaterialRow> materials = new LinkedHashMap<>();
        for (WorkOrder wo : orders) {
            String code = nz(wo.getMaterial());
            if (code.isBlank()) code = "MAT-" + wo.getId();
            MaterialRow row = materials.computeIfAbsent(code, k -> {
                MaterialRow m = new MaterialRow();
                m.code = k;
                return m;
            });
            if (row.name.isBlank()) row.name = nz(wo.getName());
            if (row.spec.isBlank()) row.spec = nz(wo.getModel());
            if (row.mold.isBlank()) row.mold = nz(wo.getMold());
            if (row.workshop.isBlank()) row.workshop = nz(wo.getWorkshop());
        }
        if (materials.isEmpty()) {
            throw new BusinessException("暂无可同步的物料数据，请先同步金蝶工单");
        }

        LocalDateTime now = LocalDateTime.now();
        String nowStr = now.format(MINUTE);
        List<ArchiveRecord> existingRows = archiveMapper.selectList(Wrappers.<ArchiveRecord>lambdaQuery()
                .eq(ArchiveRecord::getSeg, SEG).orderByAsc(ArchiveRecord::getId));
        Map<String, ArchiveRecord> existingByBiz = new LinkedHashMap<>();
        Set<String> incomingCodes = new LinkedHashSet<>(materials.keySet());
        int removed = 0;
        for (ArchiveRecord row : existingRows) {
            if (!incomingCodes.contains(row.getBizId())) {
                archiveMapper.deleteById(row.getId());
                removed++;
            } else {
                existingByBiz.put(row.getBizId(), row);
            }
        }

        int created = 0, updated = 0, unchanged = 0;
        for (MaterialRow m : materials.values()) {
            String name = m.name.isBlank() ? m.code : m.name;
            ArchiveRecord existing = existingByBiz.get(m.code);
            if (existing == null) {
                ObjectNode node = basePayload(m, name, nowStr);
                prependChange(node, nowStr, "档案创建", "—", "从金蝶工单同步物料 " + name);
                ArchiveRecord record = new ArchiveRecord();
                record.setSeg(SEG);
                record.setBizId(m.code);
                record.setName(name);
                record.setCategory(ARCHIVE_CATEGORY);
                record.setStatus("启用");
                record.setPayload(writeJson(node));
                record.setCreatedAt(now);
                record.setUpdatedAt(now);
                archiveMapper.insert(record);
                created++;
                continue;
            }
            ObjectNode node = parseNode(existing.getPayload());
            if (node == null) node = objectMapper.createObjectNode();
            boolean changed = false;
            changed |= recordChange(node, nowStr, "物料名称", nz(node.path("name").asText(existing.getName())), name);
            changed |= recordChange(node, nowStr, "规格", nz(node.path("spec").asText("")), m.spec);
            changed |= recordChange(node, nowStr, "模具编号", nz(node.path("mold").asText("")), m.mold);
            changed |= recordChange(node, nowStr, "车间", nz(node.path("workshop").asText("")), m.workshop);
            String oldStatus = nz(existing.getStatus());
            if (oldStatus.isBlank()) {
                changed = true;
                recordChange(node, nowStr, "状态", oldStatus, "启用");
            }
            if (!changed) {
                unchanged++;
                continue;
            }
            node.put("id", m.code);
            node.put("identityKey", m.code);
            node.put("name", name);
            node.put("spec", m.spec);
            node.put("mold", m.mold);
            node.put("workshop", m.workshop);
            node.put("status", "启用");
            node.put("source", ARCHIVE_CATEGORY);
            node.put("dataSource", SOURCE);
            node.put("syncedAt", nowStr);
            node.put("updatedBy", SYNC_BY);
            node.put("updatedAt", nowStr);
            existing.setName(name);
            existing.setCategory(ARCHIVE_CATEGORY);
            existing.setStatus("启用");
            existing.setPayload(writeJson(node));
            existing.setUpdatedAt(now);
            archiveMapper.updateById(existing);
            updated++;
        }

        int total = materials.size();
        String message = "已从金蝶工单同步物料档案：共 " + total + " 种物料，新增 " + created
                + " 种，更新 " + updated + " 种" + (removed > 0 ? "，清理旧档案 " + removed + " 条" : "");
        writeSyncLog(startedAt, total, created + updated + unchanged, message);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("message", message);
        result.put("total", total);
        result.put("created", created);
        result.put("updated", updated);
        result.put("unchanged", unchanged);
        result.put("removed", removed);
        result.put("syncedAt", nowStr);
        return result;
    }

    private ObjectNode basePayload(MaterialRow m, String name, String nowStr) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", m.code);
        node.put("identityKey", m.code);
        node.put("name", name);
        node.put("spec", m.spec);
        node.put("mold", m.mold);
        node.put("workshop", m.workshop);
        node.put("status", "启用");
        node.put("source", ARCHIVE_CATEGORY);
        node.put("dataSource", SOURCE);
        node.put("syncedAt", nowStr);
        node.put("createdBy", SYNC_BY);
        node.put("createdAt", nowStr);
        node.put("updatedBy", SYNC_BY);
        node.put("updatedAt", nowStr);
        return node;
    }

    private boolean recordChange(ObjectNode node, String at, String field, String before, String after) {
        String b = before == null ? "" : before;
        String a = after == null ? "" : after;
        if (b.equals(a)) return false;
        prependChange(node, at, field, b, a);
        return true;
    }

    private void prependChange(ObjectNode node, String at, String field, String before, String after) {
        ArrayNode changes = node.withArray("changes");
        ObjectNode item = objectMapper.createObjectNode();
        item.put("at", at);
        item.put("by", SYNC_BY);
        item.put("field", field);
        item.put("before", before == null ? "" : before);
        item.put("after", after == null ? "" : after);
        ArrayNode next = objectMapper.createArrayNode();
        next.add(item);
        next.addAll(changes);
        node.set("changes", next);
    }

    private ObjectNode parseNode(String payload) {
        if (payload == null || payload.isBlank()) return null;
        try {
            JsonNode n = objectMapper.readTree(payload);
            return n instanceof ObjectNode o ? o : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String writeJson(ObjectNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            return node.toString();
        }
    }

    private void writeSyncLog(LocalDateTime startedAt, int total, int success, String message) {
        try {
            SyncLog row = new SyncLog();
            row.setSource("ARCHIVE_MATERIAL");
            row.setDirection("pull");
            row.setStatus("SUCCESS");
            row.setTotalCount(total);
            row.setSuccessCount(success);
            row.setMessage(message);
            row.setStartedAt(startedAt);
            row.setFinishedAt(LocalDateTime.now());
            syncLogMapper.insert(row);
        } catch (Exception ignored) {
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}