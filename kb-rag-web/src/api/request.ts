import axios, { type AxiosError, type AxiosRequestConfig } from 'axios';
import { message } from 'antd';
import { SESSION_HEADER, expireSession, getToken } from './authStorage';
import type { ApiResult } from './types';

// The login endpoint must never trigger the 401 redirect loop (a wrong password
// legitimately returns 401 and should just surface as a form error).
const LOGIN_PATH = '/auth/login';

// 一个页面常同时发出多个请求，会话过期时它们会一起返回 401；用同一个 key 只保留一条提示。
const SESSION_EXPIRED_MESSAGE = { key: 'session-expired', content: '登录已过期，请重新登录' };

// Probes the login page fires on its own initiative, before anybody asked for anything. A red toast
// here would blame the visitor for a capability check they never requested; the caller degrades
// gracefully instead.
const SILENT_PATHS = ['/auth/sso-available', '/auth/sso/providers'];

function isSilent(url: string | undefined): boolean {
  return SILENT_PATHS.some((path) => url?.includes(path) ?? false);
}

const client = axios.create({
  baseURL: '/api/v1',
  timeout: 30_000,
});

// 同步读取请求发起时的凭证，避免退出登录清空存储后，异步拦截器才读取凭证。
client.interceptors.request.use(
  (config) => {
    const token = getToken();
    if (token) {
      config.headers.set(SESSION_HEADER, token);
    }
    return config;
  },
  undefined,
  { synchronous: true },
);

client.interceptors.response.use(
  (response) => response,
  (error: AxiosError<ApiResult<unknown>>) => {
    const status = error.response?.status;
    const requestId = error.response?.data?.request_id;
    const isLoginRequest = error.config?.url?.includes(LOGIN_PATH) ?? false;

    const sentToken = error.config?.headers.get(SESSION_HEADER);

    if (status === 401 && !isLoginRequest && sentToken) {
      // 用旧凭证发出的请求可能在重新登录之后才返回，不能让它清掉新会话。
      if (sentToken === getToken()) {
        expireSession();
        message.error(SESSION_EXPIRED_MESSAGE);
      }
      return Promise.reject(error);
    }

    const backendMessage = error.response?.data?.message || error.message || '网络请求失败';
    const suffix = requestId ? ` (request_id: ${requestId})` : '';
    if (!isSilent(error.config?.url)) {
      message.error(`${backendMessage}${suffix}`);
    }
    return Promise.reject(error);
  },
);

/** Unwraps the `{code, message, data, request_id}` envelope and rejects on business errors. */
async function unwrap<T>(config: AxiosRequestConfig): Promise<T> {
  const response = await client.request<ApiResult<T>>(config);
  const body = response.data;
  if (body.code !== 'OK') {
    const suffix = body.request_id ? ` (request_id: ${body.request_id})` : '';
    if (!isSilent(config.url)) {
      message.error(`${body.message}${suffix}`);
    }
    throw new Error(`${body.code}: ${body.message}`);
  }
  return body.data;
}

export function apiGet<T>(url: string, params?: object): Promise<T> {
  return unwrap<T>({ url, method: 'GET', params });
}

export function apiPost<T>(url: string, data?: unknown): Promise<T> {
  return unwrap<T>({ url, method: 'POST', data });
}

export function apiPut<T>(url: string, data?: unknown): Promise<T> {
  return unwrap<T>({ url, method: 'PUT', data });
}

export function apiDelete<T>(url: string): Promise<T> {
  return unwrap<T>({ url, method: 'DELETE' });
}

/** Multipart upload helper; the browser sets the multipart boundary automatically. */
export function apiUpload<T>(url: string, formData: FormData): Promise<T> {
  return unwrap<T>({ url, method: 'POST', data: formData });
}

export default client;
