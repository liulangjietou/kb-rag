package io.kbrag.app.auth;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.exception.BizException;
import io.kbrag.domain.constant.BuiltinTenants;
import io.kbrag.domain.constant.PermissionCodes;
import io.kbrag.domain.entity.Permission;
import io.kbrag.domain.entity.Role;
import io.kbrag.domain.entity.RoleKbScope;
import io.kbrag.domain.entity.RolePermission;
import io.kbrag.domain.entity.UserRole;
import io.kbrag.domain.mapper.DocAclMapper;
import io.kbrag.domain.mapper.KnowledgeBaseMapper;
import io.kbrag.domain.mapper.PermissionMapper;
import io.kbrag.domain.mapper.RoleKbScopeMapper;
import io.kbrag.domain.mapper.RoleMapper;
import io.kbrag.domain.mapper.RolePermissionMapper;
import io.kbrag.domain.mapper.UserRoleMapper;
import io.kbrag.domain.entity.KnowledgeBase;
import io.kbrag.domain.service.BizIdGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Administration of roles: their permission grants and their knowledge base data scope.
 *
 * <p>Every write here clears the whole permission cache. A role edit is rare and affects an unknown set of
 * people, so recomputing on next use is the cheap side of the trade; the expensive side would be a revoked
 * grant that keeps working until each holder's session happens to end.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RoleService {

    private final RoleMapper roleMapper;
    private final PermissionMapper permissionMapper;
    private final RolePermissionMapper rolePermissionMapper;
    private final RoleKbScopeMapper roleKbScopeMapper;
    private final UserRoleMapper userRoleMapper;
    private final DocAclMapper docAclMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final BizIdGenerator idGenerator;
    private final PrincipalResolver principalResolver;
    private final RoleAppScopeService appScopeService;
    private final RoleGrantGuard roleGrantGuard;

    /**
     * Lists every role, built in ones first.
     *
     * @return roles ordered for the console list
     */
    public List<Role> list() {
        return roleMapper.selectList(new LambdaQueryWrapper<Role>()
                .orderByDesc(Role::getBuiltin)
                .orderByAsc(Role::getId));
    }

    /**
     * Loads one role.
     *
     * @param roleId role business id
     * @return role record
     */
    public Role get(String roleId) {
        return requireRole(roleId);
    }

    /**
     * The permission catalogue, grouped in display order by the console.
     *
     * @return permissions ordered by module then position
     */
    public List<Permission> permissionCatalogue() {
        return permissionMapper.selectList(new LambdaQueryWrapper<Permission>()
                .orderByAsc(Permission::getModule)
                .orderByAsc(Permission::getSortOrder));
    }

    /**
     * Permission codes granted to one role.
     *
     * @param roleId role business id
     * @return granted permission codes
     */
    public List<String> permissionCodesOf(String roleId) {
        return rolePermissionMapper.selectList(new LambdaQueryWrapper<RolePermission>()
                        .eq(RolePermission::getRoleId, roleId))
                .stream()
                .map(RolePermission::getPermissionCode)
                .toList();
    }

    /**
     * Knowledge bases inside the data scope of one role; empty when the role sees every base.
     *
     * @param roleId role business id
     * @return scoped knowledge base ids
     */
    public List<String> kbScopeOf(String roleId) {
        return roleKbScopeMapper.selectList(new LambdaQueryWrapper<RoleKbScope>()
                        .eq(RoleKbScope::getRoleId, roleId))
                .stream()
                .map(RoleKbScope::getKbId)
                .toList();
    }

    /**
     * Creates a role together with its grants and its data scope.
     *
     * @param code            role code, unique
     * @param name            display label
     * @param description     purpose note
     * @param kbScopeAll      whether the role sees every knowledge base
     * @param kbIds           scoped knowledge bases, ignored when {@code kbScopeAll}
     * @param permissionCodes granted permission codes
     * @param appScopeAll     是否授予本租户全部应用范围
     * @param appIds          指定应用列表
     * @return created role
     */
    @Transactional(rollbackFor = Exception.class)
    public Role create(String code, String name, String description, boolean kbScopeAll,
                       List<String> kbIds, List<String> permissionCodes,
                       Boolean appScopeAll, List<String> appIds) {
        String roleCode = normalizeCode(code);
        if (findByCode(roleCode) != null) {
            throw BizException.invalidParam("role code already taken: " + roleCode);
        }
        roleGrantGuard.requireCreatable(permissionCodes, kbScopeAll, kbIds);
        Role role = new Role();
        role.setRoleId(idGenerator.roleId());
        role.setTenantId(AccessGuard.currentUser().tenantId());
        role.setCode(roleCode);
        role.setName(name);
        role.setDescription(description);
        role.setBuiltin(0);
        role.setKbScopeAll(kbScopeAll ? 1 : 0);
        role.setAppScopeAll(Boolean.TRUE.equals(appScopeAll));
        roleMapper.insert(role);

        replacePermissions(role, permissionCodes);
        replaceKbScope(role.getRoleId(), kbScopeAll, kbIds);
        appScopeService.replace(role, appIds);
        principalResolver.evictAll();
        log.info("role created, roleId={}, code={}", role.getRoleId(), roleCode);
        return role;
    }

    /**
     * Replaces the definition, the grants and the data scope of a role.
     *
     * <p>The role code is not editable, on a built in role or any other. It is what configuration and the
     * provisioning default refer to, so renaming it would break a reference nothing in this screen shows.
     *
     * @param roleId          role business id
     * @param name            display label
     * @param description     purpose note
     * @param kbScopeAll      whether the role sees every knowledge base
     * @param kbIds           scoped knowledge bases, ignored when {@code kbScopeAll}
     * @param permissionCodes complete new set of granted permission codes
     * @param appScopeAll     应用范围模式；省略时保留原范围
     * @param appIds          指定应用列表
     */
    @Transactional(rollbackFor = Exception.class)
    public void update(String roleId, String name, String description, boolean kbScopeAll,
                       List<String> kbIds, List<String> permissionCodes,
                       Boolean appScopeAll, List<String> appIds) {
        Role role = requireRole(roleId);
        roleGrantGuard.requireUpdatable(role, permissionCodes, kbScopeAll, kbIds);
        if (name != null && !name.isBlank()) {
            role.setName(name);
        }
        role.setDescription(description);
        role.setKbScopeAll(kbScopeAll ? 1 : 0);
        if (appScopeAll != null) {
            role.setAppScopeAll(appScopeAll);
        }
        if (roleMapper.updateById(role) != 1) {
            throw BizException.invalidParam("role was updated concurrently; refresh and retry");
        }

        replacePermissions(role, permissionCodes);
        replaceKbScope(roleId, kbScopeAll, kbIds);
        // 旧客户端省略新范围时保留已有授权，避免一次普通角色改名清空应用范围。
        if (appScopeAll != null) {
            appScopeService.replace(role, appIds);
        }
        principalResolver.evictAll();
        log.info("role updated, roleId={}", roleId);
    }

    /**
     * Deletes a role, refusing to leave holders behind.
     *
     * <p>A role still held is not deleted, and the count is reported instead of the bindings being cleaned
     * up silently. Removing the last role of someone is how an account turns into one that can log in and
     * see nothing, and the operator is the one who should decide that, not a cascade.
     *
     * @param roleId role business id
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(String roleId) {
        Role role = requireRole(roleId);
        if (role.builtin()) {
            throw BizException.invalidParam("built in role cannot be deleted: " + role.getCode());
        }
        long holders = userRoleMapper.selectCount(new LambdaQueryWrapper<UserRole>()
                .eq(UserRole::getRoleId, roleId));
        if (holders > 0) {
            throw BizException.invalidParam(
                    "role is still held by " + holders + " user(s), revoke it first");
        }
        rolePermissionMapper.deleteByRoleId(roleId);
        roleKbScopeMapper.deleteByRoleId(roleId);
        appScopeService.deleteRoleScope(roleId);
        // Document grants held through the role go with it, the same argument as the two lines above:
        // a grant naming a role nobody can resolve renders as a corrupted binding, never as an open door.
        docAclMapper.deleteByRoleId(roleId);
        roleMapper.deleteById(role.getId());
        principalResolver.evictAll();
        log.info("role deleted, roleId={}", roleId);
    }

    /**
     * Drops a deleted knowledge base from every role scope.
     *
     * <p>Called by the knowledge base deletion so the role editor stops offering a base that no longer
     * exists.
     *
     * @param kbId knowledge base business id
     */
    @Transactional(rollbackFor = Exception.class)
    public void detachKnowledgeBase(String kbId) {
        int removed = roleKbScopeMapper.deleteByKbId(kbId);
        if (removed > 0) {
            principalResolver.evictAll();
            log.info("knowledge base detached from role scopes, kbId={}, rows={}", kbId, removed);
        }
    }

    /**
     * Replaces the permission grants of one role.
     *
     * <p>The single gate of the whole permission granting: the console editor, the role creation and the
     * built in role copy a new tenant is seeded with all pass through here, so the platform level rule
     * below is stated once and cannot be walked around by a caller that inserts grant rows itself.
     *
     * @param role            role receiving the grants, its tenant decides what it may hold
     * @param permissionCodes complete new set of granted permission codes
     */
    @Transactional(rollbackFor = Exception.class)
    public void replacePermissions(Role role, List<String> permissionCodes) {
        rolePermissionMapper.deleteByRoleId(role.getRoleId());
        if (CollectionUtils.isEmpty(permissionCodes)) {
            return;
        }
        Set<String> distinct = new LinkedHashSet<>(permissionCodes);
        requireGrantableByTenant(role, distinct);
        Set<String> known = permissionMapper.selectList(new LambdaQueryWrapper<Permission>()
                        .in(Permission::getCode, distinct))
                .stream()
                .map(Permission::getCode)
                .collect(Collectors.toSet());
        if (known.size() != distinct.size()) {
            // A code no endpoint declares would render as a checkbox that grants nothing.
            throw BizException.invalidParam("unknown permission code in the submitted set");
        }
        for (String code : distinct) {
            RolePermission grant = new RolePermission();
            grant.setRoleId(role.getRoleId());
            grant.setPermissionCode(code);
            rolePermissionMapper.insert(grant);
        }
    }

    /**
     * Refuses a platform level code on a role outside the default tenant.
     *
     * <p>平台级权限码只有默认租户（平台运营方）的角色能持有：{@code tenant:manage} 既能建租户停租户，
     * 又让查询绕过用户表与角色表的租户行过滤，落到子租户手里等于该租户管理员能接管整个平台。
     * 这条不变量对所有入口一视同仁 —— 人工勾选是一个入口，建租户时复制默认租户的内置角色是另一个，
     * 后者曾原样搬走 {@code tenant:manage}，正是这个方法要拦掉的情况。
     *
     * @param role  role receiving the grants
     * @param codes distinct codes about to be granted
     */
    private void requireGrantableByTenant(Role role, Set<String> codes) {
        if (BuiltinTenants.isDefault(role.getTenantId())) {
            return;
        }
        List<String> refused = codes.stream()
                .filter(PermissionCodes.PLATFORM_ONLY::contains)
                .toList();
        if (CollectionUtils.isNotEmpty(refused)) {
            log.error("platform only permission refused on a tenant role, errorCode={}, roleId={}, "
                            + "tenantId={}, codes={}",
                    ErrorCode.FORBIDDEN, role.getRoleId(), role.getTenantId(), refused);
            throw new BizException(ErrorCode.FORBIDDEN,
                    "平台级权限仅默认租户的角色可持有：" + refused);
        }
    }

    private void replaceKbScope(String roleId, boolean kbScopeAll, List<String> kbIds) {
        roleKbScopeMapper.deleteByRoleId(roleId);
        if (kbScopeAll || kbIds == null || kbIds.isEmpty()) {
            return;
        }
        Set<String> distinct = new LinkedHashSet<>(kbIds);
        long known = knowledgeBaseMapper.selectCount(new LambdaQueryWrapper<KnowledgeBase>()
                .in(KnowledgeBase::getKbId, distinct));
        if (known != distinct.size()) {
            throw BizException.invalidParam("unknown knowledge base in the submitted scope");
        }
        for (String kbId : distinct) {
            RoleKbScope scope = new RoleKbScope();
            scope.setRoleId(roleId);
            scope.setKbId(kbId);
            roleKbScopeMapper.insert(scope);
        }
    }

    private String normalizeCode(String code) {
        if (code == null || code.isBlank()) {
            throw BizException.invalidParam("role code is required");
        }
        return code.trim().toUpperCase();
    }

    private Role findByCode(String code) {
        return roleMapper.selectOne(new LambdaQueryWrapper<Role>()
                .eq(Role::getCode, code)
                .last("limit 1"));
    }

    private Role requireRole(String roleId) {
        Role role = roleMapper.selectOne(new LambdaQueryWrapper<Role>()
                .eq(Role::getRoleId, roleId)
                .last("limit 1"));
        if (role == null) {
            throw BizException.notFound("role not found: " + roleId);
        }
        return role;
    }
}
