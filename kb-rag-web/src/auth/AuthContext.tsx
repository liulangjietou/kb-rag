// Author: owlzhangfq@gmail.com
import { createContext, useCallback, useContext, useEffect, useMemo, useState } from 'react';
import type { ReactNode } from 'react';
import { isAxiosError } from 'axios';
import { getCurrentUser, logout as revokeSession } from '../api/auth';
import { clearToken, getToken, onSessionExpired, setToken as persistToken } from '../api/authStorage';
import type { CurrentUser } from '../api/types';

interface AuthState {
  token: string | null;
  user: CurrentUser | null;
  mustChangePassword: boolean;
  /** True while an existing token from localStorage is being validated against /auth/me. */
  initializing: boolean;
  /** 会话未被服务端否认，只是暂时没能读到账号信息（网络中断、服务重启）。 */
  verificationFailed: boolean;
}

interface AuthContextValue extends AuthState {
  username: string | null;
  /** Display label for the header: the directory's name when there is one, else the login name. */
  displayName: string | null;
  /** Flattened permission codes of the session; empty until /auth/me has answered. */
  permissions: string[];
  /** True when the session sees every knowledge base. */
  kbScopeAll: boolean;
  /** Knowledge bases in scope; only meaningful while kbScopeAll is false. */
  kbIds: string[];
  loginSuccess: (token: string, mustChangePassword: boolean) => void;
  passwordChanged: () => void;
  logout: () => void;
  /** 重新读取账号信息，用于 verificationFailed 之后的重试。 */
  retryVerification: () => void;
  /** Whether the session holds one code. */
  can: (code: string) => boolean;
  /** Whether the session holds at least one of several codes, matching the server's "any of" rule. */
  canAny: (codes: string[]) => boolean;
}

const AuthContext = createContext<AuthContextValue | null>(null);

const EMPTY_STATE: AuthState = {
  token: null,
  user: null,
  mustChangePassword: false,
  initializing: false,
  verificationFailed: false,
};

function rejectedByServer(error: unknown): boolean {
  return isAxiosError(error) && error.response?.status === 401;
}

export function AuthProvider({ children }: { children: ReactNode }) {
  const [state, setState] = useState<AuthState>({
    token: getToken(),
    user: null,
    mustChangePassword: false,
    initializing: true,
    verificationFailed: false,
  });

  /**
   * 读取会话对应的账号与权限。只有服务端明确返回 401 才算会话失效；网络错误和 5xx
   * 保留凭证并允许重试，否则服务重启的几秒钟里刷新页面的人都会被登出。
   */
  const verifySession = useCallback((token: string) => {
    getCurrentUser()
      .then((user) => {
        // 等待期间可能已退出或换了账号，迟到的结果不能覆盖当前会话。
        if (getToken() !== token) return;
        setState({
          token,
          user,
          mustChangePassword: user.must_change_password,
          initializing: false,
          verificationFailed: false,
        });
      })
      .catch((error: unknown) => {
        if (rejectedByServer(error)) {
          if (getToken() === token) clearToken();
          if (!getToken()) setState(EMPTY_STATE);
          return;
        }
        if (getToken() !== token) return;
        setState((prev) => ({ ...prev, initializing: false, verificationFailed: true }));
      });
  }, []);

  useEffect(() => onSessionExpired(() => setState(EMPTY_STATE)), []);

  // On app start, an existing token must be re-validated: it tells us the current account, the
  // permissions of the session and whether a forced password change is still pending after a refresh.
  useEffect(() => {
    const token = getToken();
    if (!token) {
      setState((prev) => ({ ...prev, initializing: false }));
      return;
    }
    verifySession(token);
  }, [verifySession]);

  const retryVerification = useCallback(() => {
    const token = getToken();
    if (!token) {
      setState(EMPTY_STATE);
      return;
    }
    setState((prev) => ({ ...prev, initializing: true, verificationFailed: false }));
    verifySession(token);
  }, [verifySession]);

  const loginSuccess = useCallback((token: string, mustChangePassword: boolean) => {
    persistToken(token);
    // Hydration is marked as initializing, not left to run in the background: /auth/login returns a
    // token and nothing else, and the screen the session lands on is chosen from its permissions. A
    // router that rendered before /auth/me answered would read "no permissions" and park a perfectly
    // entitled account on the no-access page. The guard's spinner covers the round trip instead.
    setState({ token, user: null, mustChangePassword, initializing: true, verificationFailed: false });
    verifySession(token);
  }, [verifySession]);

  const passwordChanged = useCallback(() => {
    setState((prev) => ({ ...prev, mustChangePassword: false }));
  }, []);

  const logout = useCallback(() => {
    // Revoke server-side first, while the token is still in storage for the interceptor to attach.
    // Local state is dropped regardless of the outcome: a failed revoke must not strand the
    // operator in a session they asked to leave, and the interceptor already surfaced the error.
    if (getToken()) {
      revokeSession().catch(() => undefined);
    }
    clearToken();
    setState(EMPTY_STATE);
  }, []);

  // A Set rather than repeated Array#includes: the menu and every guarded button ask on each render.
  const granted = useMemo(() => new Set(state.user?.permissions ?? []), [state.user]);

  const can = useCallback((code: string) => granted.has(code), [granted]);
  const canAny = useCallback(
    (codes: string[]) => codes.some((code) => granted.has(code)),
    [granted],
  );

  const value = useMemo<AuthContextValue>(
    () => ({
      ...state,
      username: state.user?.username ?? null,
      displayName: state.user?.display_name ?? state.user?.username ?? null,
      permissions: state.user?.permissions ?? [],
      kbScopeAll: state.user?.kb_scope_all ?? false,
      kbIds: state.user?.kb_ids ?? [],
      loginSuccess,
      passwordChanged,
      logout,
      retryVerification,
      can,
      canAny,
    }),
    [state, loginSuccess, passwordChanged, logout, retryVerification, can, canAny],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) {
    throw new Error('useAuth must be used within AuthProvider');
  }
  return ctx;
}
