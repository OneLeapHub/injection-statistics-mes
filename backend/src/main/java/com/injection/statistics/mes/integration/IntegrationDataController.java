package com.injection.statistics.mes.integration;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 必实接口（本系统 own 实体，只读，游标按自增 id 增量）：
 * GET  /integrations/injection-statistics-mes/{entity}?since=&limit=  游标增量
 * POST /integrations/injection-statistics-mes/{entity}                写入并返回 id
 * <p>
 * 已申报的 own 实体直接读取业务表；未在契约登记的实体沿用 integration_entity_record 通用记录表。
 */
@RestController
@RequestMapping("/integrations/injection-statistics-mes/{entity}")
@PreAuthorize("hasRole('INTEGRATION')")
@RequiredArgsConstructor
public class IntegrationDataController {
    private final IntegrationEntityRecordMapper mapper;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;

    private record OwnTable(String table, String columns) {
    }

    /** 契约 resources.json / ownership.json 里声明的本系统 own 实体（只读）。 */
    private static final Map<String, OwnTable> OWN_TABLES = Map.ofEntries(
            Map.entry("users", new OwnTable("sys_user",
                    "id,username,display_name,role,feishu_open_id,department,avatar,status,created_at,updated_at")),
            Map.entry("archives", new OwnTable("archive_record",
                    "id,seg,biz_id,name,category,status,payload,deleted,created_at,updated_at")),
            Map.entry("work-orders", new OwnTable("work_order",
                    "id,order_no,customer,mold,workshop,material,feed_material,corresponding_product,customer_part_spec,"
                            + "cycle_seconds,daily_output,gate_total_weight,product_net_weight,gate_unit_weight,hub_pg_no,"
                            + "hub_ppbom_no,hub_wms_pgd_no,start_time_text,finish_time_text,name,model,order_date,req_qty,"
                            + "start_date,finish_date,done_qty,status,sales,process,cavities,remark,plan_remark,system_remark,"
                            + "deleted,created_at,updated_at,source,external_id")),
            Map.entry("plan-work-orders", new OwnTable("plan_work_order",
                    "id,plan_wo_no,external_id,name,material,finished,spec,qty,start_date,release_date,sales,customer,mold,"
                            + "workshop,process,remark,cavities,plan_remark,deleted,created_at,updated_at")),
            Map.entry("production-plans", new OwnTable("production_plan",
                    "id,plan_no,plan_date,published_at,status,created_by,deleted,created_at,updated_at")),
            Map.entry("plan-items", new OwnTable("plan_item",
                    "id,plan_id,row_id,wo_id,wo_no,machine,machine_state,name,material,finished_state,spec,qty,req_qty,"
                            + "plan_date,start_date,release_date,sales,customer,mold,process,remark,plan_status,sort_order,"
                            + "deleted,created_at,updated_at")),
            Map.entry("plan-qty-changes", new OwnTable("plan_qty_change",
                    "id,plan_date,row_id,wo_no,product_name,machine,before_qty,delta_qty,after_qty,reason,remark,"
                            + "basis_type,basis_text,basis_img,changed_by,changed_at")),
            Map.entry("reports", new OwnTable("production_report",
                    "id,report_date,version,status,report_rows,published_at,published_by,updated_at")),
            Map.entry("attendance-cells", new OwnTable("attendance_cell",
                    "id,att_month,worker_group,emp_id,emp_name,att_date,status,hours,report_hours,remark,orders,manual,"
                            + "updated_at")),
            Map.entry("attendance-settings", new OwnTable("attendance_setting",
                    "id,att_month,worker_group,emp_id,std_hours,updated_at")),
            Map.entry("work-logs", new OwnTable("work_log",
                    "id,log_date,row_key,machine,state,operator,wo_no,started,start_time,sort_order,updated_at")),
            Map.entry("system-settings", new OwnTable("system_setting",
                    "id,setting_key,setting_value,description,updated_at")),
            Map.entry("audit-logs", new OwnTable("audit_log",
                    "id,user_id,username,action,resource,resource_id,detail,ip,created_at")),
            Map.entry("sync-logs", new OwnTable("sync_log",
                    "id,source,direction,status,total_count,success_count,message,started_at,finished_at"))
    );

    @GetMapping
    public Map<String, Object> list(@PathVariable String entity,
                                    @RequestParam(required = false, defaultValue = "0") String since,
                                    @RequestParam(required = false, defaultValue = "100") String limit) {
        validateEntity(entity);
        long cursor = parseSince(since);
        int size = parseLimit(limit);
        OwnTable own = OWN_TABLES.get(entity);
        if (own != null) {
            return listOwn(own, cursor, size);
        }
        LambdaQueryWrapper<IntegrationEntityRecord> q = Wrappers.<IntegrationEntityRecord>lambdaQuery()
                .eq(IntegrationEntityRecord::getEntity, entity)
                .gt(IntegrationEntityRecord::getId, cursor)
                .orderByAsc(IntegrationEntityRecord::getId)
                .last("LIMIT " + size);
        List<IntegrationEntityRecord> rows = mapper.selectList(q);
        List<Map<String, Object>> data = new ArrayList<>();
        Long lastId = null;
        for (IntegrationEntityRecord row : rows) {
            lastId = row.getId();
            data.add(toItem(row));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", data);
        body.put("nextCursor", lastId == null ? null : String.valueOf(lastId));
        body.put("hasMore", rows.size() >= size);
        return body;
    }

    private Map<String, Object> listOwn(OwnTable own, long cursor, int size) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT " + own.columns + " FROM " + own.table + " WHERE id > ? ORDER BY id ASC LIMIT ?",
                cursor, size);
        List<Map<String, Object>> data = new ArrayList<>();
        Long lastId = null;
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                item.put(entry.getKey(), normalizeValue(entry.getValue()));
            }
            Object idValue = item.get("id");
            if (idValue instanceof Number number) lastId = number.longValue();
            data.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", data);
        body.put("nextCursor", lastId == null ? null : String.valueOf(lastId));
        body.put("hasMore", rows.size() >= size);
        return body;
    }

    private Object normalizeValue(Object value) {
        if (value instanceof Timestamp ts) return ts.toLocalDateTime().toString();
        if (value instanceof java.sql.Date date) return date.toString();
        if (value instanceof Time time) return time.toString();
        if (value instanceof BigDecimal decimal) return decimal;
        return value;
    }

    @PostMapping
    public Map<String, Object> write(@PathVariable String entity, @RequestBody JsonNode payload) {
        validateEntity(entity);
        if (OWN_TABLES.containsKey(entity)) {
            throw new BusinessException(400, "INTEG-2001", "该实体资源为只读，不支持写入：" + entity);
        }
        if (payload == null || payload.isNull() || !payload.isObject()) {
            throw new BusinessException(400, "INTEG-2001", "请求体必须是 JSON 对象");
        }
        try {
            IntegrationEntityRecord record = new IntegrationEntityRecord();
            record.setEntity(entity);
            record.setPayload(objectMapper.writeValueAsString(payload));
            record.setCreatedAt(LocalDateTime.now());
            record.setUpdatedAt(LocalDateTime.now());
            mapper.insert(record);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", record.getId());
            result.put("entity", entity);
            return result;
        } catch (Exception e) {
            throw new BusinessException(500, "INTEG-2001", "写入失败");
        }
    }

    private Map<String, Object> toItem(IntegrationEntityRecord row) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", row.getId());
        try {
            JsonNode node = objectMapper.readTree(row.getPayload());
            if (node != null && node.isObject()) {
                ObjectNode obj = (ObjectNode) node;
                obj.put("id", row.getId());
                @SuppressWarnings("unchecked")
                Map<String, Object> converted = objectMapper.convertValue(obj, LinkedHashMap.class);
                item.putAll(converted);
            } else {
                item.put("value", node);
            }
        } catch (Exception e) {
            item.put("value", row.getPayload());
        }
        item.put("createdAt", row.getCreatedAt() == null ? null : row.getCreatedAt().toString());
        return item;
    }

    private void validateEntity(String entity) {
        if (entity == null || !entity.matches("^[A-Za-z0-9_-]{1,100}$")) {
            throw new BusinessException(400, "INTEG-2001", "entity 名称无效");
        }
    }

    private long parseSince(String since) {
        if (since == null || since.isBlank()) return 0L;
        try {
            long value = Long.parseLong(since.trim());
            return Math.max(0L, value);
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "INTEG-2001", "since 游标无效");
        }
    }

    private int parseLimit(String limit) {
        if (limit == null || limit.isBlank()) return 100;
        try {
            int value = Integer.parseInt(limit.trim());
            if (value <= 0) return 100;
            return Math.min(value, 500);
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "INTEG-2001", "limit 参数无效");
        }
    }
}
