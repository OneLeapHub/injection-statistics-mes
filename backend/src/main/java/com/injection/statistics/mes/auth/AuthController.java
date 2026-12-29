package com.injection.statistics.mes.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.injection.statistics.mes.common.ApiResponse;
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.config.JwtService;
import com.injection.statistics.mes.integration.HubIdentityService;
import com.injection.statistics.mes.integration.IntegrationIdentity;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {
    private final SysUserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final HubIdentityService hubIdentityService;

    @Value("${app.hub.base-url:http://118.178.175.240:3100}")
    private String hubBaseUrl;

    @Value("${app.hub.client-id:injection-statistics-mes}")
    private String hubClientId;

    /** 飞书登录主入口开关：默认以集成中心飞书免登为主入口，PC 与移动端共用；本地无集成中心时自动降级账密 */
    @Value("${app.auth.feishu-login-enabled:${FEISHU_LOGIN_ENABLED:false}}")
    private boolean feishuLoginEnabled;

    @Data
    public static class LoginRequest {
        @NotBlank(message = "用户名不能为空")
        private String username;
        @NotBlank(message = "密码不能为空")
        private String password;
    }

    @Data
    public static class FeishuCallbackRequest {
        private String code;
    }

    @PostMapping("/login")
    public ApiResponse<Map<String, Object>> login(@Valid @RequestBody LoginRequest req) {
        SysUser user = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                .eq(SysUser::getUsername, req.getUsername()).eq(SysUser::getStatus, 1));
        if (user == null || !passwordEncoder.matches(req.getPassword(), user.getPassword())) {
            throw new BusinessException(401, "用户名或密码错误");
        }
        return ApiResponse.ok(buildLoginResult(user));
    }

    @GetMapping("/me")
    public ApiResponse<Map<String, Object>> me() {
        String username = String.valueOf(SecurityContextHolder.getContext().getAuthentication().getName());
        // 集成中心身份优先：identity_key 就是本地用户主键
        IntegrationIdentity identity = hubIdentityService.findActive(username);
        if (identity != null) return ApiResponse.ok(hubIdentityService.identityView(identity));
        SysUser user = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, username));
        if (user != null) return ApiResponse.ok(userView(user));
        throw new BusinessException(401, "用户不存在或已停用");
    }

    @GetMapping("/feishu/authorize-url")
    public ApiResponse<Map<String, Object>> feishuAuthorizeUrl() {
        String base = hubBaseUrl == null ? "" : hubBaseUrl.trim().replace("8.136.125.31", "118.178.175.240");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String clientId = hubClientId == null ? "" : hubClientId.trim();
        String nextPath = clientId.isBlank() ? "/" : "/apps/" + clientId;
        // 集成中心飞书免登：PC 和移动端都会跳到飞书授权，授权完成后直接回到本应用在集成中心的入口页，
        // 点击「进入应用」即可由集成中心签发一次性票据并免密进入本系统（/login?local=1 仍保留账号密码兜底）
        String url = base.isBlank() ? ""
                : base + "/api/v1/auth/feishu/start?next=" + URLEncoder.encode(nextPath, StandardCharsets.UTF_8);
        boolean configured = !url.isBlank();
        String hint = configured
                ? "飞书免登录已开启（PC / 手机通用）：将自动前往飞书授权，授权完成后从集成中心应用入口一键进入本系统"
                : "当前未配置集成中心地址，请使用账号密码登录";
        return ApiResponse.ok(Map.of("url", url, "configured", configured,
                "pendingCredentials", !configured,
                "fallbackHint", hint));
    }

    @PostMapping("/feishu/callback")
    public ApiResponse<Map<String, Object>> feishuCallback(@RequestBody(required = false) FeishuCallbackRequest req) {
        // 身份与票据统一归集成中心，本系统不再提供飞书 OAuth 回调或本地兜底登录
        throw new BusinessException(403, "请从集成中心应用入口使用一次性票据登录");
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout() {
        return ApiResponse.ok();
    }

    private Map<String, Object> buildLoginResult(SysUser user) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("token", jwtService.createToken(user.getUsername(), user.getRole(), user.getDisplayName()));
        result.put("expiresIn", 12 * 3600);
        result.put("user", userView(user));
        return result;
    }

    public static Map<String, Object> userView(SysUser user) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", user.getId());
        view.put("username", user.getUsername());
        view.put("displayName", user.getDisplayName());
        view.put("role", user.getRole());
        view.put("department", user.getDepartment());
        view.put("avatar", user.getAvatar());
        return view;
    }
}