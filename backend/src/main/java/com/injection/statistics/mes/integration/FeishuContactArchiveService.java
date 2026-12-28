package com.injection.statistics.mes.integration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.archive.ArchiveRecord;
import com.injection.statistics.mes.archive.ArchiveRecordMapper;
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.feishu.FeishuBitableService;
import com.injection.statistics.mes.system.SettingService;
import com.injection.statistics.mes.sync.SyncLog;
import com.injection.statistics.mes.sync.SyncLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 读取系统「飞书集成」内的应用 App ID / App Secret，
 * 调用飞书通讯录接口拉取部门与员工，生成/更新「基础档案 → 人员档案」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FeishuContactArchiveService {
    public static final String SOURCE = "FEISHU_CONTACT";
    private static final String SEG = "person";
    private static final String ARCHIVE_CATEGORY = "飞书员工";
    private static final String SYNC_BY = "飞书通讯录同步";
    private static final String FEISHU_HOST = "https://open.feishu.cn";
    private static final String STATUS_ACTIVE = "在岗";
    private static final String STATUS_INACTIVE = "已停用";
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final int RATE_LIMIT_CODE = 99991400;
    private static final Set<Integer> TOKEN_INVALID_CODES = Set.of(99991663, 99991668);

    private final FeishuBitableService feishuBitableService;
    private final ArchiveRecordMapper archiveMapper;
    private final SyncLogMapper syncLogMapper;
    private final SettingService settingService;
    private final ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    private record FeishuUser(String bizId, String name, String jobTitle, String employeeNo, String email,
                              String openId, String userId, String unionId, String deptName, String status) {}

    public Map<String, Object> pullFromFeishuContacts() {
        LocalDateTime startedAt = LocalDateTime.now();
        try {
            String appId = feishuBitableService.appId();
            String appSecret = feishuBitableService.appSecret();
            if (appId == null || appId.isBlank() || appSecret == null || appSecret.isBlank()) {
                throw new BusinessException("请先在系统管理 → 飞书集成中填写飞书 App ID 和 App Secret");
            }
            Map<String, String> departments = fetchDepartments(appId, appSecret);
            Map<String, FeishuUser> users = fetchUsers(appId, appSecret, departments);
            return syncUsers(users, startedAt);
        } catch (BusinessException e) {
            writeSyncLog(startedAt, "FAILED", 0, 0, "读取飞书通讯录失败：" + e.getMessage());
            throw e;
        } catch (Exception e) {
            log.warn("读取飞书通讯录失败: {}", e.getMessage());
            writeSyncLog(startedAt, "FAILED", 0, 0, "读取飞书通讯录失败：" + (e.getMessage() == null ? "网络异常" : e.getMessage()));
            throw new BusinessException("读取飞书通讯录失败：" + (e.getMessage() == null ? "网络异常" : e.getMessage()));
        }
    }

    private Map<String, String> fetchDepartments(String appId, String appSecret) throws Exception {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("0", "");
        Deque<String> queue = new ArrayDeque<>();
        queue.add("0");
        Set<String> visited = new HashSet<>();
        while (!queue.isEmpty() && visited.size() < 1000) {
            String deptId = queue.poll();
            if (!visited.add(deptId)) continue;
            String pageToken = "";
            do {
                String url = FEISHU_HOST + "/open-apis/contact/v3/departments/" + enc(deptId)
                        + "/children?department_id_type=open_department_id&fetch_child=false&page_size=50"
                        + (pageToken.isBlank() ? "" : "&page_token=" + enc(pageToken));
                JsonNode root = getJson(appId, appSecret, url);
                JsonNode data = root.path("data");
                for (JsonNode item : data.path("items")) {
                    String id = item.path("open_department_id").asText(item.path("department_id").asText(""));
                    String name = item.path("name").asText("");
                    if (!id.isBlank()) {
                        result.put(id, name);
                        if (!visited.contains(id)) queue.add(id);
                    }
                }
                pageToken = data.path("has_more").asBoolean(false) ? data.path("page_token").asText("") : "";
            } while (!pageToken.isBlank());
        }
        return result;
    }

    private Map<String, FeishuUser> fetchUsers(String appId, String appSecret, Map<String, String> departments) throws Exception {
        Map<String, FeishuUser> users = new LinkedHashMap<>();
        // 只拉取注塑车间（注塑一部、注塑二部等名称含“注塑”的部门）员工，其他部门不写入人员档案
        List<String> deptIds = new ArrayList<>();
        for (Map.Entry<String, String> e : departments.entrySet()) {
            if (isInjectionWorkshop(e.getValue())) deptIds.add(e.getKey());
        }
        if (deptIds.isEmpty()) return users;
        for (String deptId : deptIds) {
            String pageToken = "";
            do {
                String url = FEISHU_HOST + "/open-apis/contact/v3/users?department_id=" + enc(deptId)
                        + "&department_id_type=open_department_id&user_id_type=open_id&page_size=50"
                        + (pageToken.isBlank() ? "" : "&page_token=" + enc(pageToken));
                JsonNode root = getJson(appId, appSecret, url);
                JsonNode data = root.path("data");
                for (JsonNode item : data.path("items")) {
                    String openId = item.path("open_id").asText("");
                    String userId = item.path("user_id").asText("");
                    String unionId = item.path("union_id").asText("");
                    String bizId = !openId.isBlank() ? openId : (!userId.isBlank() ? userId : unionId);
                    if (bizId.isBlank()) continue;
                    String name = firstNonBlank(item.path("name").asText(""), item.path("en_name").asText(""));
                    if (name.isBlank()) name = item.path("nickname").asText(bizId);
                    String jobTitle = item.path("job_title").asText("");
                    String employeeNo = item.path("employee_no").asText("");
                    String email = item.path("email").asText("");
                    String deptName = "";
                    if (item.path("department_ids").isArray()) {
                        for (JsonNode deptNode : item.path("department_ids")) {
                            String candidate = departments.getOrDefault(deptNode.asText(""), "");
                            if (isInjectionWorkshop(candidate)) {
                                deptName = candidate;
                                break;
                            }
                        }
                    }
                    if (!isInjectionWorkshop(deptName)) continue;
                    JsonNode statusNode = item.path("status");
                    boolean resigned = statusNode.path("is_resigned").asBoolean(false)
                            || statusNode.path("is_frozen").asBoolean(false)
                            || "2".equals(statusNode.asText(""));
                    String status = resigned ? STATUS_INACTIVE : STATUS_ACTIVE;
                    FeishuUser u = new FeishuUser(bizId, name, jobTitle, employeeNo, email, openId, userId, unionId, deptName, status);
                    users.putIfAbsent(bizId, u);
                }
                pageToken = data.path("has_more").asBoolean(false) ? data.path("page_token").asText("") : "";
            } while (!pageToken.isBlank());
        }
        return users;
    }

    private Map<String, Object> syncUsers(Map<String, FeishuUser> incoming, LocalDateTime startedAt) {
        LocalDateTime now = LocalDateTime.now();
        String nowStr = now.format(MINUTE);
        List<ArchiveRecord> existingRows = archiveMapper.selectList(Wrappers.<ArchiveRecord>lambdaQuery()
                .eq(ArchiveRecord::getSeg, SEG).orderByAsc(ArchiveRecord::getId));
        Map<String, ArchiveRecord> existingByBiz = new LinkedHashMap<>();
        int deactivated = 0;
        int removed = 0;
        for (ArchiveRecord row : existingRows) {
            ObjectNode node = parseNode(row.getPayload());
            String dataSource = node == null ? "" : node.path("dataSource").asText("");
            String workshop = node == null ? "" : nz(node.path("workshop").asText(""));
            // 人员档案只保留注塑车间飞书账号：清理演示人员、平台账号以及其他部门同步记录
            if (!SOURCE.equals(dataSource) || !isInjectionWorkshop(workshop)) {
                archiveMapper.deleteById(row.getId());
                removed++;
                continue;
            }
            existingByBiz.put(row.getBizId(), row);
            FeishuUser u = incoming.get(row.getBizId());
            String nextStatus = u == null ? STATUS_INACTIVE : u.status();
            if (!nextStatus.equals(row.getStatus())) {
                node.put("status", nextStatus);
                node.put("syncedAt", nowStr);
                node.put("updatedBy", SYNC_BY);
                node.put("updatedAt", nowStr);
                if (u == null) prependChange(node, nowStr, "状态", row.getStatus() == null ? "" : row.getStatus(), STATUS_INACTIVE);
                row.setStatus(nextStatus);
                row.setPayload(writeJson(node));
                row.setUpdatedAt(now);
                archiveMapper.updateById(row);
                if (u == null) deactivated++;
            }
        }

        int created = 0, updated = 0, unchanged = 0;
        for (FeishuUser u : incoming.values()) {
            ArchiveRecord existing = existingByBiz.get(u.bizId());
            String dept = nz(u.deptName());
            String position = nz(u.jobTitle());
            if (existing == null) {
                ObjectNode node = basePayload(u, nowStr, dept, position);
                prependChange(node, nowStr, "档案创建", "—", "从飞书通讯录同步 " + u.name());
                ArchiveRecord record = new ArchiveRecord();
                record.setSeg(SEG);
                record.setBizId(u.bizId());
                record.setName(u.name());
                record.setCategory(ARCHIVE_CATEGORY);
                record.setStatus(u.status());
                record.setPayload(writeJson(node));
                record.setCreatedAt(now);
                record.setUpdatedAt(now);
                archiveMapper.insert(record);
                created++;
                continue;
            }
            ObjectNode node = parseNode(existing.getPayload());
            if (node == null) node = objectMapper.createObjectNode();
            String oldName = nz(node.path("name").asText(existing.getName()));
            String oldPosition = nz(node.path("position").asText(""));
            String oldDept = nz(node.path("workshop").asText(""));
            String oldStatus = nz(existing.getStatus());
            boolean changed = false;
            changed |= recordChange(node, nowStr, "姓名", oldName, u.name());
            changed |= recordChange(node, nowStr, "岗位", oldPosition, position);
            changed |= recordChange(node, nowStr, "部门", oldDept, dept);
            changed |= recordChange(node, nowStr, "状态", oldStatus, u.status());
            boolean metaChanged = changed
                    || !nz(node.path("employeeNo").asText("")).equals(nz(u.employeeNo()))
                    || !nz(node.path("email").asText("")).equals(nz(u.email()));
            if (!metaChanged) {
                unchanged++;
                continue;
            }
            node.put("id", u.bizId());
            node.put("identityKey", u.bizId());
            node.put("name", u.name());
            node.put("position", position);
            node.put("workshop", dept);
            node.put("department", dept);
            node.put("employeeNo", nz(u.employeeNo()));
            node.put("email", nz(u.email()));
            node.put("openId", nz(u.openId()));
            node.put("userId", nz(u.userId()));
            node.put("unionId", nz(u.unionId()));
            node.put("status", u.status());
            node.put("source", ARCHIVE_CATEGORY);
            node.put("dataSource", SOURCE);
            node.put("syncedAt", nowStr);
            node.put("updatedBy", SYNC_BY);
            node.put("updatedAt", nowStr);
            existing.setName(u.name());
            existing.setCategory(ARCHIVE_CATEGORY);
            existing.setStatus(u.status());
            existing.setPayload(writeJson(node));
            existing.setUpdatedAt(now);
            archiveMapper.updateById(existing);
            updated++;
        }

        int total = incoming.size();
        Set<String> deptSet = new HashSet<>();
        for (FeishuUser u : incoming.values()) if (!nz(u.deptName()).isBlank()) deptSet.add(u.deptName().trim());
        int deptCount = deptSet.size();
        String message = "已从飞书通讯录同步注塑车间员工档案：共 " + total + " 人，新增 " + created + " 人，更新 " + updated
                + " 人，停用 " + deactivated + " 人，清理非注塑/演示档案 " + removed + " 条，涉及部门 " + deptCount + " 个";
        writeSyncLog(startedAt, "SUCCESS", total, created + updated + unchanged, message);
        settingService.put("feishuContactLastSync", nowStr, "飞书通讯录最近同步时间");
        settingService.put("feishuContactLastSyncMessage", message, "飞书通讯录最近同步结果");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("message", message);
        result.put("total", total);
        result.put("created", created);
        result.put("updated", updated);
        result.put("unchanged", unchanged);
        result.put("deactivated", deactivated);
        result.put("removed", removed);
        result.put("departments", deptCount);
        result.put("syncedAt", nowStr);
        log.info("飞书通讯录员工档案同步完成: {}", result);
        return result;
    }

    private static boolean isInjectionWorkshop(String deptName) {
        return deptName != null && deptName.contains("注塑");
    }

    private ObjectNode basePayload(FeishuUser u, String nowStr, String dept, String position) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", u.bizId());
        node.put("identityKey", u.bizId());
        node.put("name", u.name());
        node.put("position", position);
        node.put("workshop", dept);
        node.put("department", dept);
        node.put("team", "");
        node.put("shift", "");
        node.put("rest", "");
        node.put("status", u.status());
        node.put("employeeNo", nz(u.employeeNo()));
        node.put("email", nz(u.email()));
        node.put("openId", nz(u.openId()));
        node.put("userId", nz(u.userId()));
        node.put("unionId", nz(u.unionId()));
        node.put("source", ARCHIVE_CATEGORY);
        node.put("dataSource", SOURCE);
        node.put("syncedAt", nowStr);
        node.put("createdBy", SYNC_BY);
        node.put("createdAt", nowStr);
        node.put("updatedBy", SYNC_BY);
        node.put("updatedAt", nowStr);
        return node;
    }

    private JsonNode getJson(String appId, String appSecret, String url) throws Exception {
        int rateAttempts = 0;
        int serverAttempts = 0;
        while (true) {
            String token = feishuBitableService.tenantToken(appId, appSecret);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            HttpResponse<String> resp;
            try {
                resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (java.net.http.HttpTimeoutException e) {
                throw new BusinessException("连接飞书超时，请检查服务器网络是否可以访问 open.feishu.cn");
            } catch (Exception e) {
                throw new BusinessException("连接飞书失败：" + (e.getMessage() == null ? "网络异常" : e.getMessage()));
            }
            String body = resp.body() == null ? "" : resp.body();
            JsonNode node;
            try {
                node = objectMapper.readTree(body);
            } catch (Exception e) {
                throw new BusinessException("飞书通讯录返回内容无法解析（HTTP " + resp.statusCode() + "）");
            }
            int status = resp.statusCode();
            int code = node.path("code").asInt(0);
            if (status == 429 || code == RATE_LIMIT_CODE) {
                if (++rateAttempts > 3) throw new BusinessException("飞书通讯录接口请求过于频繁，请稍后重试");
                Thread.sleep(800L * rateAttempts);
                continue;
            }
            if ((status == 401 || TOKEN_INVALID_CODES.contains(code)) && serverAttempts++ == 0) {
                continue;
            }
            if (status >= 500 && serverAttempts++ < 2) {
                Thread.sleep(500L * serverAttempts);
                continue;
            }
            if (status >= 400 || code != 0) {
                String msg = node.path("msg").asText(body);
                if (code == 99991672 || code == 99991679 || status == 403 || msg.toLowerCase().contains("scope")
                        || msg.toLowerCase().contains("permission") || msg.contains("权限")) {
                    throw new BusinessException("飞书应用缺少通讯录读取权限：" + msg + "（code " + code + "）");
                }
                throw new BusinessException("飞书通讯录接口请求失败（HTTP " + status + "）：" + msg + "（code " + code + "）");
            }
            return node;
        }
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

    private void writeSyncLog(LocalDateTime startedAt, String status, int total, int success, String message) {
        try {
            SyncLog row = new SyncLog();
            row.setSource(SOURCE);
            row.setDirection("pull");
            row.setStatus(status);
            row.setTotalCount(total);
            row.setSuccessCount(success);
            row.setMessage(message);
            row.setStartedAt(startedAt);
            row.setFinishedAt(LocalDateTime.now());
            syncLogMapper.insert(row);
        } catch (Exception ignored) {
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v.trim();
        return "";
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}