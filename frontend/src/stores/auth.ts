import { create } from 'zustand';
import type { AuthResponse, User, TenantContext } from '../types';
import api from '../services/api';

/**
 * Who is logged in. The session itself is an HttpOnly cookie that script cannot read, so this
 * store holds no credential and asks the backend after every page load.
 */
interface AuthState {
  user: User | null;
  selectedTenantId: string | null;
  tenantContexts: TenantContext[];
  isAuthenticated: boolean;
  isLoading: boolean;
  login: (email: string, password: string, tenantId?: string) => Promise<void>;
  completeOidcLogin: (code: string) => Promise<void>;
  register: (email: string, password: string, tenantName?: string, setupCode?: string) => Promise<void>;
  switchTenant: (tenantId: string) => Promise<void>;
  logout: () => Promise<void>;
  checkAuth: () => Promise<void>;
}

const LOGGED_OUT = { user: null, selectedTenantId: null, tenantContexts: [], isAuthenticated: false, isLoading: false };

export const useAuthStore = create<AuthState>()((set) => {
  const enter = async ({ user }: Pick<AuthResponse, 'user'>) => {
    const tenantContexts = await api.getAuthTenants().catch(() => []);
    set({
      user,
      selectedTenantId: user.tenantId || tenantContexts[0]?.tenantId || null,
      tenantContexts,
      isAuthenticated: true,
      isLoading: false,
    });
  };

  return {
    ...LOGGED_OUT,
    isLoading: true,

    login: async (email, password, tenantId) => enter(await api.login(email, password, tenantId)),

    completeOidcLogin: async (code) => enter(await api.exchangeOidc(code)),

    register: async (email, password, tenantName, setupCode) => enter(await api.register(email, password, tenantName, setupCode)),

    switchTenant: async (tenantId) => {
      const { user } = await api.switchTenant(tenantId);
      set({ user, selectedTenantId: user.tenantId || tenantId, isAuthenticated: true });
    },

    logout: async () => {
      // If this fails the cookie is still valid: stay logged in rather than pretend otherwise.
      await api.logout();
      set(LOGGED_OUT);
    },

    checkAuth: async () => {
      // Versions before the cookie session left the token here.
      localStorage.removeItem('token');
      localStorage.removeItem('auth-storage');
      try {
        await enter({ user: await api.getCurrentUser() });
      } catch (err: unknown) {
        // Only a refusal ends the session. After a network error or a 5xx the
        // API-unavailable banner is shown and the user can retry.
        const status = (err as { response?: { status?: number } })?.response?.status;
        const refused = status === 401 || status === 403;
        // A login that completed while this question was under way wins.
        set((state) => (refused && !state.isAuthenticated ? LOGGED_OUT : { isLoading: false }));
      }
    },
  };
});
