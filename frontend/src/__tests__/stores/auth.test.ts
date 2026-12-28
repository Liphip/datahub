import { describe, it, expect, vi, beforeEach } from 'vitest';
import { useAuthStore } from '../../stores/auth';
import api from '../../services/api';
import type { User } from '../../types';

vi.mock('../../services/api', () => ({
  default: { login: vi.fn(), logout: vi.fn(), register: vi.fn(), exchangeOidc: vi.fn(), getCurrentUser: vi.fn(), getAuthTenants: vi.fn(), switchTenant: vi.fn() },
}));

const user: User = { id: '1', email: 'test@example.com', abilities: ['module:read'], superadmin: false, tenantId: 'tenant-1', roleName: 'Viewer' };
const loggedOut = { user: null, selectedTenantId: null, tenantContexts: [], isAuthenticated: false, isLoading: true };
const refused = Object.assign(new Error('Unauthorized'), { response: { status: 401 } });
const state = () => useAuthStore.getState();

describe('auth store', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    vi.mocked(api.getAuthTenants).mockResolvedValue([{ tenantId: 'tenant-1', tenantName: 'Tenant 1' }]);
    useAuthStore.setState(loggedOut);
  });

  it('logs in without ever storing a credential', async () => {
    vi.mocked(api.login).mockResolvedValue({ token: null, user });
    await state().login('test@example.com', 'password123');
    expect(api.login).toHaveBeenCalledWith('test@example.com', 'password123', undefined);
    expect(state()).toMatchObject({ isAuthenticated: true, isLoading: false, user, selectedTenantId: 'tenant-1' });
    expect(state()).not.toHaveProperty('token');
    expect(localStorage.setItem).not.toHaveBeenCalled();
  });

  it('stays logged out when the login is refused', async () => {
    vi.mocked(api.login).mockRejectedValue(refused);
    await expect(state().login('test@example.com', 'wrong')).rejects.toThrow();
    expect(state().isAuthenticated).toBe(false);
  });

  it('logs out only once the backend has deleted the cookie', async () => {
    useAuthStore.setState({ user, isAuthenticated: true });
    vi.mocked(api.logout).mockRejectedValueOnce(new Error('offline'));
    await expect(state().logout()).rejects.toThrow('offline');
    expect(state().isAuthenticated).toBe(true);
    vi.mocked(api.logout).mockResolvedValueOnce();
    await state().logout();
    expect(state()).toMatchObject({ user: null, isAuthenticated: false });
  });

  it('finds an existing session after a page load and removes tokens of older versions', async () => {
    vi.mocked(api.getCurrentUser).mockResolvedValue(user);
    await state().checkAuth();
    expect(state()).toMatchObject({ isAuthenticated: true, isLoading: false, user });
    expect(localStorage.removeItem).toHaveBeenCalledWith('token');
    expect(localStorage.removeItem).toHaveBeenCalledWith('auth-storage');
  });

  it('is logged out without a session', async () => {
    vi.mocked(api.getCurrentUser).mockRejectedValue(refused);
    await state().checkAuth();
    expect(state()).toMatchObject({ isAuthenticated: false, isLoading: false });
  });

  it('does not end a session because the backend is unreachable', async () => {
    useAuthStore.setState({ user, isAuthenticated: true });
    vi.mocked(api.getCurrentUser).mockRejectedValue(new Error('Network Error'));
    await state().checkAuth();
    expect(state()).toMatchObject({ isAuthenticated: true, isLoading: false });
  });

  it('keeps a login that completes while the initial check is still running', async () => {
    let refuse: (reason: unknown) => void = () => {};
    vi.mocked(api.getCurrentUser).mockReturnValue(new Promise((_, reject) => { refuse = reject; }));
    const check = state().checkAuth();
    vi.mocked(api.exchangeOidc).mockResolvedValue({ token: null, user });
    await state().completeOidcLogin('code');
    refuse(refused);
    await check;
    expect(state().isAuthenticated).toBe(true);
  });
});
