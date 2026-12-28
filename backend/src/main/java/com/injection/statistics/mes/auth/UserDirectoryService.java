package com.injection.statistics.mes.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.injection.statistics.mes.archive.ArchiveRecord;
import com.injection.statistics.mes.archive.ArchiveRecordMapper;
import com.injection.statistics.mes.integration.IntegrationIdentity;
import com.injection.statistics.mes.integration.IntegrationIdentityMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 用户账号目录：从飞书通讯录人员档案同步真实在册员工到本地用户表。
 * 账号名优先使用飞书 userId / 工号，初始角色为车间员工；已存在账号保留管理员调整过的角色与启停状态。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserDirectoryService {
    private static final Set<String> DEMO_USERNAMES = Set.of("zhangwei", "liumeiling", "manager", "chenqi");
    private static final Set<String> VALID_ROLES = Set.of("SUPERVISOR", "STAT", "MANAGER", "ADMIN", "EMPLOYEE", "SALES");
    private static final String BUILTIN_ADMIN = "admin";

    private final SysUserMapper userMapper;
    private final ArchiveRecordMapper archiveMapper;
    private final IntegrationIdentityMapper identityMapper;
    private final PasswordEncoder passwordEncoder;
    private final ObjectMapper objectMapper;

    @Transactional
    public Map<String, Object> syncFromFeishuContacts() {
        // 旧版本“只读观察员”角色已下线，历史映射统一归到系统管理员，避免账号无权限登录
        migrateRetiredRoles();

        Map<String, JsonNode> contacts = new LinkedHashMap<>();
        List<ArchiveRecord> records = archiveMapper.selectList(Wrappers.<ArchiveRecord>lambdaQuery()
                .eq(ArchiveRecord::getSeg, "person").orderByAsc(ArchiveRecord::getId));
        for (ArchiveRecord record : records) {
            try {
                JsonNode node = objectMapper.readTree(record.getPayload());
                String source = node.path("dataSource").asText("");
                if (!"FEISHU_CONTACT".equals(source) && !"FEISHU_HUB".equals(source)) continue;
                String username = firstNonBlank(
                        node.path("userId").asText(""),
                        node.path("employeeNo").asText(""),
                        node.path("identityKey").asText(""),
                        node.path("openId").asText(""),
                        node.path("id").asText(""),
                        record.getBizId());
                if (username.isBlank()) continue;
                if (username.length() > 64) username = username.substring(0, 64);
                contacts.putIfAbsent(username, node);
            } catch (Exception e) {
                log.debug("跳过无法解析的人员档案 {}: {}", record.getBizId(), e.getMessage());
            }
        }

        // 清理演示账号与集成中心身份的同名重复本地账号（保留内置 admin 兜底账号）
        int removed = 0;
        List<SysUser> existingUsers = userMapper.selectList(null);
        for (SysUser user : existingUsers) {
            String username = user.getUsername();
            if (username == null || BUILTIN_ADMIN.equals(username)) continue;
            boolean demo = DEMO_USERNAMES.contains(username);
            boolean hubDuplicate = identityMapper.selectById(username) != null;
            if (demo || hubDuplicate) {
                userMapper.deleteById(user.getId());
                removed++;
            }
        }

        int created = 0;
        int updated = 0;
        LocalDateTime now = LocalDateTime.now();
        for (Map.Entry<String, JsonNode> entry : contacts.entrySet()) {
            String username = entry.getKey();
            JsonNode node = entry.getValue();
            if (identityMapper.selectById(username) != null) continue;
            String displayName = node.path("name").asText(username);
            if (displayName == null || displayName.isBlank()) displayName = username;
            String department = firstNonBlank(
                    node.path("workshop").asText(""),
                    node.path("department").asText(""),
                    "注塑车间");
            String openId = node.path("openId").asText("");
            String archiveStatus = node.path("status").asText("");
            boolean inactive = archiveStatus.contains("离职") || archiveStatus.contains("停用")
                    || archiveStatus.equalsIgnoreCase("inactive");

            SysUser existing = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                    .eq(SysUser::getUsername, username));
            if (existing == null) {
                SysUser user = new SysUser();
                user.setUsername(username);
                user.setDisplayName(displayName);
                user.setRole("EMPLOYEE");
                user.setDepartment(department);
                user.setFeishuOpenId(openId);
                user.setPassword(passwordEncoder.encode("FEISHU-" + UUID.randomUUID()));
                user.setStatus(inactive ? 0 : 1);
                user.setCreatedAt(now);
                user.setUpdatedAt(now);
                userMapper.insert(user);
                created++;
            } else {
                boolean changed = false;
                if (!VALID_ROLES.contains(existing.getRole())) {
                    existing.setRole("EMPLOYEE");
                    changed = true;
                }
                if (!displayName.equals(existing.getDisplayName())) {
                    existing.setDisplayName(displayName);
                    changed = true;
                }
                if (!department.equals(existing.getDepartment())) {
                    existing.setDepartment(department);
                    changed = true;
                }
                if (openId != null && !openId.isBlank() && !openId.equals(existing.getFeishuOpenId())) {
                    existing.setFeishuOpenId(openId);
                    changed = true;
                }
                // 飞书侧离职/停用时自动停用；管理员手工停用的账号保持停用
                if (inactive && !Integer.valueOf(0).equals(existing.getStatus())) {
                    existing.setStatus(0);
                    changed = true;
                }
                if (changed) {
                    existing.setUpdatedAt(now);
                    userMapper.updateById(existing);
                    updated++;
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("contacts", contacts.size());
        result.put("created", created);
        result.put("updated", updated);
        result.put("removed", removed);
        log.info("飞书通讯录用户目录同步完成: contacts={}, created={}, updated={}, removed={}",
                contacts.size(), created, updated, removed);
        return result;
    }

    private void migrateRetiredRoles() {
        List<SysUser> users = userMapper.selectList(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getRole, "VIEWER"));
        for (SysUser user : users) {
            user.setRole("ADMIN");
            user.setUpdatedAt(LocalDateTime.now());
            userMapper.updateById(user);
        }
        List<IntegrationIdentity> identities = identityMapper.selectList(
                Wrappers.<IntegrationIdentity>lambdaQuery().eq(IntegrationIdentity::getLocalRole, "VIEWER"));
        for (IntegrationIdentity identity : identities) {
            identity.setLocalRole("ADMIN");
            identity.setUpdatedAt(LocalDateTime.now());
            identityMapper.updateById(identity);
        }
    }

    private String firstNonBlank(String... values) {
        if (values == null) return "";
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return "";
    }
}