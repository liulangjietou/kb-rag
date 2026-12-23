package io.kbrag.app.auth;

import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import io.kbrag.app.support.MybatisLambdaCache;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.exception.BizException;
import io.kbrag.domain.constant.PermissionCodes;
import io.kbrag.domain.context.UserContextHolder;
import io.kbrag.domain.entity.Role;
import io.kbrag.domain.entity.RoleKbScope;
import io.kbrag.domain.entity.RolePermission;
import io.kbrag.domain.entity.UserRole;
import io.kbrag.domain.enums.UserSource;
import io.kbrag.domain.mapper.RoleKbScopeMapper;
import io.kbrag.domain.mapper.RoleMapper;
import io.kbrag.domain.mapper.RolePermissionMapper;
import io.kbrag.domain.mapper.UserRoleMapper;
import io.kbrag.domain.model.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 覆盖授权边界：不能授出自己没有的权限，不能操作权限更高的账号，也不能取消自己的管理权限。
 *
 * <p>角色、权限和范围放在内存表里，由查询条件里的角色 ID 决定返回哪些行，因此“只检查新增部分”
 * 这类规则由真实的过滤结果验证，而不是由预先写好的返回值验证。
 *
 * @author owlzhangfq@gmail.com
 */
class RoleGrantGuardTest {

    private static final String SELF = "usr_self";
    private static final String OTHER = "usr_other";
    private static final String MANAGER_ROLE = "role_manager";
    private static final String SUPER_ROLE = "role_super";
    private static final String READER_ROLE = "role_reader";
    private static final String KB_ID = "kb_mine";

    private final Map<String, Role> roles = new HashMap<>();
    private final Map<String, Set<String>> permissions = new HashMap<>();
    private final Map<String, Set<String>> kbScopes = new HashMap<>();
    private final Map<String, Set<String>> userRoles = new HashMap<>();
    private RoleGrantGuard guard;

    @BeforeEach
    void setUp() {
        MybatisLambdaCache.register(Role.class, RolePermission.class, RoleKbScope.class, UserRole.class);
        RoleMapper roleMapper = mock(RoleMapper.class);
        RolePermissionMapper permissionMapper = mock(RolePermissionMapper.class);
        RoleKbScopeMapper kbScopeMapper = mock(RoleKbScopeMapper.class);
        UserRoleMapper userRoleMapper = mock(UserRoleMapper.class);
        when(roleMapper.selectList(any())).thenAnswer(call -> roles.values().stream()
                .filter(role -> parameters(call.getArgument(0)).contains(role.getRoleId())).toList());
        when(permissionMapper.selectList(any())).thenAnswer(call -> parameters(call.getArgument(0)).stream()
                .flatMap(id -> permissions.getOrDefault(id, Set.of()).stream().map(code -> {
                    RolePermission row = new RolePermission();
                    row.setRoleId((String) id);
                    row.setPermissionCode(code);
                    return row;
                })).toList());
        when(kbScopeMapper.selectList(any())).thenAnswer(call -> parameters(call.getArgument(0)).stream()
                .flatMap(id -> kbScopes.getOrDefault(id, Set.of()).stream().map(kbId -> {
                    RoleKbScope row = new RoleKbScope();
                    row.setRoleId((String) id);
                    row.setKbId(kbId);
                    return row;
                })).toList());
        when(userRoleMapper.selectList(any())).thenAnswer(call -> parameters(call.getArgument(0)).stream()
                .flatMap(id -> userRoles.getOrDefault(id, Set.of()).stream().map(roleId -> {
                    UserRole row = new UserRole();
                    row.setUserId((String) id);
                    row.setRoleId(roleId);
                    return row;
                })).toList());
        guard = new RoleGrantGuard(roleMapper, permissionMapper, kbScopeMapper, userRoleMapper);

        role(MANAGER_ROLE, false, Set.of(KB_ID), PermissionCodes.USER_MANAGE, PermissionCodes.ROLE_MANAGE,
                PermissionCodes.KB_READ);
        role(SUPER_ROLE, true, Set.of(), PermissionCodes.USER_MANAGE, PermissionCodes.ROLE_MANAGE,
                PermissionCodes.KB_READ, PermissionCodes.SYSTEM_CONFIG);
        role(READER_ROLE, false, Set.of(KB_ID), PermissionCodes.KB_READ);
        userRoles.put(SELF, Set.of(MANAGER_ROLE));
        bindCaller(MANAGER_ROLE);
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void shouldRefuseAssigningARoleStrongerThanTheCaller() {
        assertRefused(ErrorCode.FORBIDDEN, () -> guard.requireAssignable(SELF, List.of(MANAGER_ROLE, SUPER_ROLE)));
        assertRefused(ErrorCode.FORBIDDEN, () -> guard.requireAssignable(OTHER, List.of(SUPER_ROLE)));
        assertDoesNotThrow(() -> guard.requireAssignable(OTHER, List.of(READER_ROLE)));
    }

    @Test
    void shouldRefuseAssigningARoleWhoseScopeExceedsTheCaller() {
        role("role_all_kb", true, Set.of(), PermissionCodes.KB_READ);
        role("role_other_kb", false, Set.of("kb_other"), PermissionCodes.KB_READ);

        assertRefused(ErrorCode.FORBIDDEN, () -> guard.requireAssignable(OTHER, List.of("role_all_kb")));
        assertRefused(ErrorCode.FORBIDDEN, () -> guard.requireAssignable(OTHER, List.of("role_other_kb")));
    }

    @Test
    void shouldLetTheCallerKeepARoleTheAccountAlreadyHolds() {
        userRoles.put(OTHER, Set.of(SUPER_ROLE));

        assertDoesNotThrow(() -> guard.requireAssignable(OTHER, List.of(SUPER_ROLE, READER_ROLE)));
    }

    @Test
    void shouldRefuseCreatingARoleWithPermissionsOrScopeTheCallerLacks() {
        assertRefused(ErrorCode.FORBIDDEN,
                () -> guard.requireCreatable(List.of(PermissionCodes.SYSTEM_CONFIG), false, List.of()));
        assertRefused(ErrorCode.FORBIDDEN,
                () -> guard.requireCreatable(List.of(PermissionCodes.KB_READ), true, List.of()));
        assertRefused(ErrorCode.FORBIDDEN,
                () -> guard.requireCreatable(List.of(PermissionCodes.KB_READ), false, List.of("kb_other")));
        assertDoesNotThrow(() -> guard.requireCreatable(List.of(PermissionCodes.KB_READ), false, List.of(KB_ID)));
    }

    @Test
    void shouldOnlyCheckWhatAnUpdateAdds() {
        Role stronger = role("role_stronger", false, Set.of("kb_other"), PermissionCodes.SYSTEM_CONFIG);

        assertDoesNotThrow(() -> guard.requireUpdatable(stronger,
                List.of(PermissionCodes.SYSTEM_CONFIG, PermissionCodes.KB_READ), false, List.of("kb_other", KB_ID)));
        assertRefused(ErrorCode.FORBIDDEN, () -> guard.requireUpdatable(roles.get(READER_ROLE),
                List.of(PermissionCodes.KB_READ, PermissionCodes.SYSTEM_CONFIG), false, List.of(KB_ID)));
        assertRefused(ErrorCode.FORBIDDEN, () -> guard.requireUpdatable(roles.get(READER_ROLE),
                List.of(PermissionCodes.KB_READ), true, List.of()));
    }

    @Test
    void shouldRefuseTheCallerRemovingItsOwnAdministration() {
        assertRefused(ErrorCode.INVALID_PARAM, () -> guard.requireAssignable(SELF, List.of(READER_ROLE)));
        assertRefused(ErrorCode.INVALID_PARAM, () -> guard.requireUpdatable(roles.get(MANAGER_ROLE),
                List.of(PermissionCodes.KB_READ), false, List.of(KB_ID)));
    }

    @Test
    void shouldAllowTheUpdateWhenAnotherOwnRoleKeepsTheAdministration() {
        role("role_backup", false, Set.of(), PermissionCodes.USER_MANAGE, PermissionCodes.ROLE_MANAGE);
        bindCaller(MANAGER_ROLE, "role_backup");

        assertDoesNotThrow(() -> guard.requireUpdatable(roles.get(MANAGER_ROLE),
                List.of(PermissionCodes.KB_READ), false, List.of(KB_ID)));
    }

    @Test
    void shouldRefuseActingOnAnAccountThatOutranksTheCaller() {
        userRoles.put(OTHER, Set.of(SUPER_ROLE));
        assertRefused(ErrorCode.FORBIDDEN, () -> guard.requireNotOutranked(OTHER));

        userRoles.put(OTHER, Set.of(READER_ROLE));
        assertDoesNotThrow(() -> guard.requireNotOutranked(OTHER));
    }

    @Test
    void shouldNotInterfereWithSystemProvisioning() {
        UserContextHolder.clear();

        assertDoesNotThrow(() -> guard.requireAssignable(OTHER, List.of(SUPER_ROLE)));
        assertDoesNotThrow(() -> guard.requireNotOutranked(OTHER));
    }

    private Collection<Object> parameters(Object wrapper) {
        AbstractWrapper<?, ?, ?> conditions = (AbstractWrapper<?, ?, ?>) wrapper;
        conditions.getSqlSegment();
        return conditions.getParamNameValuePairs().values();
    }

    private Role role(String roleId, boolean kbScopeAll, Set<String> kbIds, String... codes) {
        Role role = new Role();
        role.setRoleId(roleId);
        role.setKbScopeAll(kbScopeAll ? 1 : 0);
        roles.put(roleId, role);
        permissions.put(roleId, Set.of(codes));
        kbScopes.put(roleId, kbIds);
        return role;
    }

    private void bindCaller(String... roleIds) {
        Set<String> held = new java.util.HashSet<>();
        Set<String> kbIds = new java.util.HashSet<>();
        for (String roleId : roleIds) {
            held.addAll(permissions.get(roleId));
            kbIds.addAll(kbScopes.get(roleId));
        }
        UserContextHolder.set(new UserPrincipal(SELF, "tnt_default0000000", "alice", "Alice",
                UserSource.LOCAL, Set.of(), Set.of(roleIds), held, false, kbIds));
    }

    private void assertRefused(ErrorCode expected, Executable call) {
        assertEquals(expected, assertThrows(BizException.class, call).getErrorCode());
    }
}
