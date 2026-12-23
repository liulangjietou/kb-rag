package io.kbrag.app.auth;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.kbrag.common.exception.BizException;
import io.kbrag.domain.constant.PermissionCodes;
import io.kbrag.domain.entity.Role;
import io.kbrag.domain.entity.RoleKbScope;
import io.kbrag.domain.entity.RolePermission;
import io.kbrag.domain.entity.UserRole;
import io.kbrag.domain.mapper.RoleKbScopeMapper;
import io.kbrag.domain.mapper.RoleMapper;
import io.kbrag.domain.mapper.RolePermissionMapper;
import io.kbrag.domain.mapper.UserRoleMapper;
import io.kbrag.domain.model.UserPrincipal;
import lombok.RequiredArgsConstructor;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 授权操作的边界：谁能把什么授给谁。
 *
 * <p>{@code user:manage} 与 {@code role:manage} 只回答“能不能打开授权界面”，不代表可以授出任意权限。
 * 没有本类时，只有 {@code user:manage} 的人可以给自己分配超级管理员，只有 {@code role:manage} 的人
 * 可以往自己的角色里勾选全部权限，两个受限的管理权限都等价于最高权限。三条规则：
 * <ol>
 *   <li><b>不能授出自己没有的权限和知识库范围。</b>只检查本次新增的部分，角色原有的权限不受影响，
 *       否则改个角色名称也会失败。</li>
 *   <li><b>不能操作权限高于自己的账号。</b>重置对方密码后就能以对方身份登录，与直接提权没有区别。</li>
 *   <li><b>不能取消自己的用户管理或角色管理权限。</b>停用和删除自己本来就被拒绝，加上这一条，
 *       执行操作的管理员始终保留管理能力，不会出现无人能管理的租户。</li>
 * </ol>
 *
 * <p>应用范围不在此检查：使用应用与管理授权是两种职责，角色管理员可以在自己不使用应用的情况下为员工
 * 分配应用范围，这是既有设计。没有控制台调用方时（系统初始化、目录登录自动开户）不检查，那些链路授予
 * 的角色来自配置而不是请求。
 *
 * @author owlzhangfq@gmail.com
 */
@Component
@RequiredArgsConstructor
public class RoleGrantGuard {

    /** 失去后无法自行恢复的管理权限。 */
    private static final Set<String> ADMINISTRATION_CODES =
            Set.of(PermissionCodes.USER_MANAGE, PermissionCodes.ROLE_MANAGE);

    private final RoleMapper roleMapper;
    private final RolePermissionMapper rolePermissionMapper;
    private final RoleKbScopeMapper roleKbScopeMapper;
    private final UserRoleMapper userRoleMapper;

    /**
     * 新建角色前检查提交的权限和知识库范围。
     *
     * @param permissionCodes 提交的权限码
     * @param kbScopeAll      是否覆盖全部知识库
     * @param kbIds           指定的知识库范围
     */
    public void requireCreatable(Collection<String> permissionCodes, boolean kbScopeAll, Collection<String> kbIds) {
        UserPrincipal caller = AccessGuard.currentUserOrNull();
        if (caller == null) {
            return;
        }
        requireHeld(caller, toSet(permissionCodes));
        requireScopeHeld(caller, kbScopeAll, toSet(kbIds));
    }

    /**
     * 修改角色前检查新增的权限和范围，以及是否会让调用方失去管理能力。
     *
     * @param role            修改前的角色
     * @param permissionCodes 提交的完整权限集合
     * @param kbScopeAll      是否覆盖全部知识库
     * @param kbIds           提交的完整知识库范围
     */
    public void requireUpdatable(Role role, Collection<String> permissionCodes, boolean kbScopeAll,
                                 Collection<String> kbIds) {
        UserPrincipal caller = AccessGuard.currentUserOrNull();
        if (caller == null) {
            return;
        }
        Set<String> submitted = toSet(permissionCodes);
        Set<String> added = new LinkedHashSet<>(submitted);
        added.removeAll(permissionsOf(Set.of(role.getRoleId())));
        requireHeld(caller, added);

        if (!role.kbScopeAll()) {
            Set<String> addedKbIds = toSet(kbIds);
            addedKbIds.removeAll(kbIdsOf(Set.of(role.getRoleId())));
            requireScopeHeld(caller, kbScopeAll, addedKbIds);
        }

        if (caller.roleIds() != null && caller.roleIds().contains(role.getRoleId())) {
            Set<String> otherRoleIds = new LinkedHashSet<>(caller.roleIds());
            otherRoleIds.remove(role.getRoleId());
            Set<String> remaining = permissionsOf(otherRoleIds);
            remaining.addAll(submitted);
            requireAdministrationKept(caller, remaining);
        }
    }

    /**
     * 替换账号角色前检查新增的角色，以及是否会让调用方失去管理能力。
     *
     * @param userId  被授权账号
     * @param roleIds 提交的完整角色集合
     */
    public void requireAssignable(String userId, Collection<String> roleIds) {
        UserPrincipal caller = AccessGuard.currentUserOrNull();
        if (caller == null) {
            return;
        }
        Set<String> submitted = toSet(roleIds);
        Set<String> added = new LinkedHashSet<>(submitted);
        added.removeAll(roleIdsOf(userId));
        if (!added.isEmpty()) {
            requireHeld(caller, permissionsOf(added));
            boolean kbScopeAll = roleMapper.selectList(new LambdaQueryWrapper<Role>().in(Role::getRoleId, added))
                    .stream().anyMatch(Role::kbScopeAll);
            requireScopeHeld(caller, kbScopeAll, kbIdsOf(added));
        }
        if (userId.equals(caller.userId())) {
            requireAdministrationKept(caller, permissionsOf(submitted));
        }
    }

    /**
     * 拒绝操作权限高于调用方的账号。
     *
     * @param userId 目标账号
     */
    public void requireNotOutranked(String userId) {
        UserPrincipal caller = AccessGuard.currentUserOrNull();
        if (caller == null || userId.equals(caller.userId())) {
            return;
        }
        Set<String> beyond = permissionsOf(roleIdsOf(userId));
        beyond.removeIf(caller::hasPermission);
        if (!beyond.isEmpty()) {
            throw BizException.forbidden("该账号拥有你没有的权限，不能由你操作：" + String.join("、", beyond));
        }
    }

    private void requireHeld(UserPrincipal caller, Collection<String> codes) {
        List<String> missing = codes.stream().filter(code -> !caller.hasPermission(code)).toList();
        if (CollectionUtils.isNotEmpty(missing)) {
            throw BizException.forbidden("不能授予自己没有的权限：" + String.join("、", missing));
        }
    }

    private void requireScopeHeld(UserPrincipal caller, boolean kbScopeAll, Set<String> kbIds) {
        if (caller.kbScopeAll()) {
            return;
        }
        if (kbScopeAll) {
            throw BizException.forbidden("不能授予全部知识库范围：你的账号只能访问部分知识库");
        }
        List<String> outside = kbIds.stream().filter(kbId -> !caller.canAccessKb(kbId)).toList();
        if (CollectionUtils.isNotEmpty(outside)) {
            throw BizException.forbidden("不能授予自己范围之外的知识库：" + String.join("、", outside));
        }
    }

    private void requireAdministrationKept(UserPrincipal caller, Set<String> remaining) {
        List<String> lost = ADMINISTRATION_CODES.stream()
                .filter(caller::hasPermission)
                .filter(code -> !remaining.contains(code))
                .sorted()
                .toList();
        if (CollectionUtils.isNotEmpty(lost)) {
            throw BizException.invalidParam("不能取消自己的管理权限，请由其他管理员操作：" + String.join("、", lost));
        }
    }

    private Set<String> roleIdsOf(String userId) {
        return userRoleMapper.selectList(new LambdaQueryWrapper<UserRole>().eq(UserRole::getUserId, userId))
                .stream().map(UserRole::getRoleId).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Set<String> permissionsOf(Set<String> roleIds) {
        if (roleIds.isEmpty()) {
            return new LinkedHashSet<>();
        }
        return rolePermissionMapper.selectList(new LambdaQueryWrapper<RolePermission>()
                        .in(RolePermission::getRoleId, roleIds))
                .stream().map(RolePermission::getPermissionCode)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Set<String> kbIdsOf(Set<String> roleIds) {
        return roleKbScopeMapper.selectList(new LambdaQueryWrapper<RoleKbScope>()
                        .in(RoleKbScope::getRoleId, roleIds))
                .stream().map(RoleKbScope::getKbId).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Set<String> toSet(Collection<String> values) {
        return values == null ? new LinkedHashSet<>() : new LinkedHashSet<>(values);
    }
}
