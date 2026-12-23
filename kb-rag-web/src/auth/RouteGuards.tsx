import { Button, Result, Space, Spin } from 'antd';
import { Navigate, Outlet, useLocation } from 'react-router-dom';
import { useAuth } from './AuthContext';

/** Blocks unauthenticated access to everything nested under it, redirecting to /login. */
export function RequireAuth() {
  const { token, initializing, verificationFailed, retryVerification, logout } = useAuth();
  const location = useLocation();

  if (initializing) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100vh' }}>
        <Spin size="large" />
      </div>
    );
  }
  if (!token) {
    return <Navigate to="/login" replace state={{ from: location }} />;
  }
  if (verificationFailed) {
    // 此时不知道账号有哪些权限，放行只会显示一片“无权访问”，所以停在这里等用户重试。
    return (
      <Result
        status="warning"
        title="暂时无法读取账号信息"
        subTitle="登录状态已保留。可能是网络中断或服务正在重启，请稍后重试。"
        extra={(
          <Space wrap>
            <Button type="primary" onClick={retryVerification}>重试</Button>
            <Button onClick={logout}>退出登录</Button>
          </Space>
        )}
      />
    );
  }
  return <Outlet />;
}

/** Forces a first-login admin straight to the change-password page (D: must_change_password). */
export function RequirePasswordChanged() {
  const { mustChangePassword } = useAuth();
  const location = useLocation();
  if (mustChangePassword) {
    return <Navigate to="/change-password" replace state={{ from: location }} />;
  }
  return <Outlet />;
}

interface RequirePermissionProps {
  /** Any one of these admits the route, matching the server's @RequiresPermission semantics. */
  anyOf: string[];
}

/**
 * Gates a route on function permissions.
 *
 * Denial renders in place rather than redirecting: the account did ask for this screen, and bouncing it
 * to its landing page would leave a URL somebody was sent silently swallowed. It also keeps this guard
 * from fighting the root redirect, which picks its target from the same permission set.
 *
 * The server checks again on every call behind these screens. Hiding a route only spares the operator a
 * page that would answer 403; it is not what keeps the data safe.
 */
export function RequirePermission({ anyOf }: RequirePermissionProps) {
  const { canAny } = useAuth();
  if (!canAny(anyOf)) {
    return (
      <Result
        status="403"
        title="403"
        subTitle="当前账号没有访问该页面的权限，如需开通请联系管理员。"
      />
    );
  }
  return <Outlet />;
}
