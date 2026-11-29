import axios from 'axios';

function resolveAdminApiBaseUrl(): string {
  const raw = (
    import.meta.env.VITE_ADMIN_API_URL ||
    import.meta.env.VITE_API_BASE_URL ||
    ''
  )
    .trim()
    .replace(/\/+$/, '');

  if (raw) {
    let url = raw.replace(/^wss:\/\//i, 'https://').replace(/^ws:\/\//i, 'http://');
    if (!/^https?:\/\//i.test(url)) {
      url = `https://${url.replace(/^\/+/, '')}`;
    }
    return /\/api\/admin$/i.test(url) ? url : `${url}/api/admin`;
  }

  if (import.meta.env.DEV && typeof window !== 'undefined') {
    return `http://${window.location.hostname}:5050/api/admin`;
  }

  if (typeof window !== 'undefined') {
    return `${window.location.origin}/api/admin`;
  }

  return 'http://localhost:5050/api/admin';
}

export const API_BASE_URL = resolveAdminApiBaseUrl();

export const api = axios.create({
  baseURL: API_BASE_URL,
  headers: {
    'Content-Type': 'application/json',
  },
});

api.interceptors.request.use((config) => {
  const token = localStorage.getItem('royal_admin_token');
  if (token) {
    config.headers.Authorization = `Bearer ${token}`;
  }
  return config;
});

api.interceptors.response.use(
  (response) => response,
  (error) => {
    if (error.response?.status === 401) {
      localStorage.removeItem('royal_admin_token');
      localStorage.removeItem('royal_admin_user');
      if (window.location.pathname !== '/login') {
        window.location.href = '/login';
      }
    }
    return Promise.reject(error);
  }
);
