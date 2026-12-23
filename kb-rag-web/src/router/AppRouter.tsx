// Author: owlzhangfq@gmail.com
import { Navigate, Outlet, Route, Routes, useLocation } from 'react-router-dom';
import { lazy, Suspense } from 'react';
import { Spin } from 'antd';
import { useAuth } from '../auth/AuthContext';
import { PERMISSIONS } from '../auth/permissions';
import { RequireAuth, RequirePasswordChanged, RequirePermission } from '../auth/RouteGuards';
import PageErrorBoundary from '../components/PageErrorBoundary';
import { ModelStatusProvider } from '../context/ModelStatusContext';
import MainLayout from '../layout/MainLayout';
import { NO_ACCESS_PATH, landingPath } from '../layout/navigation';
import ChangePasswordPage from '../pages/ChangePasswordPage';
import HomePage from '../pages/HomePage';
import LoginPage from '../pages/LoginPage';
import NoAccessPage from '../pages/NoAccessPage';
import RegisterPage from '../pages/RegisterPage';

// 登录、注册和首页随入口加载；其余页面按需下载，首屏不必等待管理台的表格、图表等依赖。
const AppDetailPage = lazy(() => import('../pages/apps/AppDetailPage'));
const AppListPage = lazy(() => import('../pages/apps/AppListPage'));
const ChatDebugPage = lazy(() => import('../pages/chat/ChatDebugPage'));
const EvalCenterPage = lazy(() => import('../pages/eval/EvalCenterPage'));
const KbDetailPage = lazy(() => import('../pages/kb/KbDetailPage'));
const KbListPage = lazy(() => import('../pages/kb/KbListPage'));
const McpDebugPage = lazy(() => import('../pages/mcp/McpDebugPage'));
const MemoryLibraryDetailPage = lazy(() => import('../pages/memory/MemoryLibraryDetailPage'));
const MemoryLibraryListPage = lazy(() => import('../pages/memory/MemoryLibraryListPage'));
const SearchPage = lazy(() => import('../pages/search/SearchPage'));
const OperationAuditPage = lazy(() => import('../pages/settings/OperationAuditPage'));
const RegistrationReviewPage = lazy(() => import('../pages/settings/RegistrationReviewPage'));
const RoleManagePage = lazy(() => import('../pages/settings/RoleManagePage'));
const SettingsPage = lazy(() => import('../pages/settings/SettingsPage'));
const TenantManagePage = lazy(() => import('../pages/settings/TenantManagePage'));
const UserManagePage = lazy(() => import('../pages/settings/UserManagePage'));
const EmployeeWorkspacePage = lazy(() => import('../pages/workspace/EmployeeWorkspacePage'));

/** Wraps the authenticated app shell with the model-status fetch (needs a valid token). */
function AuthenticatedShell() {
  return (
    <ModelStatusProvider>
      <MainLayout />
    </ModelStatusProvider>
  );
}

/** 页面区域：分包下载和渲染异常都限制在这里，导航栏始终可用。 */
function PageOutlet() {
  const { pathname } = useLocation();
  return (
    <PageErrorBoundary resetKey={pathname}>
      <Suspense fallback={<div role="status" aria-label="正在打开页面" className="page-loading"><Spin /></div>}>
        <Outlet />
      </Suspense>
    </PageErrorBoundary>
  );
}

/** 未指定页面的会话进入登录后首页；深链接不会经过此处。 */
function LandingRedirect() {
  const { canAny } = useAuth();
  return <Navigate to={landingPath(canAny)} replace />;
}

export default function AppRouter() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route path="/register" element={<RegisterPage />} />

      <Route element={<RequireAuth />}>
        <Route path="/change-password" element={<ChangePasswordPage />} />

        <Route element={<RequirePasswordChanged />}>
          <Route path={NO_ACCESS_PATH} element={<NoAccessPage />} />

          <Route element={<AuthenticatedShell />}>
           <Route element={<PageOutlet />}>
            <Route path="/home" element={<HomePage />} />
            <Route element={<RequirePermission anyOf={[PERMISSIONS.APP_USE]} />}>
              <Route path="/workspace" element={<Suspense fallback={<div role="status">正在打开知识问答…</div>}>
                <EmployeeWorkspacePage />
              </Suspense>} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.KB_READ]} />}>
              <Route path="/kb" element={<KbListPage />} />
              <Route path="/kb/:kbId" element={<KbDetailPage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.SEARCH_DEBUG]} />}>
              <Route path="/search" element={<SearchPage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.APP_READ, PERMISSIONS.SEARCH_DEBUG]} />}>
              <Route path="/chat" element={<ChatDebugPage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.APP_READ]} />}>
              <Route path="/apps" element={<AppListPage />} />
              <Route path="/apps/:appId" element={<AppDetailPage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.MEMORY_READ]} />}>
              <Route path="/memory" element={<MemoryLibraryListPage />} />
              <Route path="/memory/:libraryId" element={<MemoryLibraryDetailPage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.APP_READ, PERMISSIONS.MEMORY_READ]} />}>
              <Route path="/mcp" element={<McpDebugPage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.EVAL_READ]} />}>
              <Route path="/eval" element={<EvalCenterPage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.USER_MANAGE]} />}>
              <Route path="/users" element={<UserManagePage />} />
              <Route element={<RequirePermission anyOf={[PERMISSIONS.TENANT_MANAGE]} />}>
                <Route path="/users/registration-reviews" element={<RegistrationReviewPage />} />
              </Route>
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.ROLE_MANAGE]} />}>
              <Route path="/roles" element={<RoleManagePage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.TENANT_MANAGE]} />}>
              <Route path="/settings/tenants" element={<TenantManagePage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.AUDIT_READ]} />}>
              <Route path="/settings/operation-audits" element={<OperationAuditPage />} />
            </Route>
            <Route element={<RequirePermission anyOf={[PERMISSIONS.SYSTEM_CONFIG]} />}>
              <Route path="/settings" element={<SettingsPage />} />
            </Route>
           </Route>
          </Route>

          <Route path="/" element={<LandingRedirect />} />
          <Route path="*" element={<LandingRedirect />} />
        </Route>
      </Route>
    </Routes>
  );
}
