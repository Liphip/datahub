import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from '@testing-library/react'
import Connections from '../../pages/Connections'
import { useAuthStore } from '../../stores/auth'
import api from '../../services/api'

vi.mock('../../stores/auth', () => ({ useAuthStore: vi.fn() }))
vi.mock('../../services/api', () => ({
  default: {
    getConnections: vi.fn(), getConnectionTypes: vi.fn(async () => ({ REST: ['method', 'path'] })), getConnectionRequests: vi.fn(async () => []),
    getTenantsRecursive: vi.fn(async () => [{ id: 't2', name: 'Heating' }]), getGrantedConnections: vi.fn(async () => ({ required: false, items: [] })),
    saveConnection: vi.fn(async () => ({})), grantConnection: vi.fn(async () => ({})), requestConnection: vi.fn(async () => ({})),
  },
}))

const as = (user: object) => vi.mocked(useAuthStore).mockReturnValue({ user, selectedTenantId: 't1', tenantContexts: [] } as unknown as ReturnType<typeof useAuthStore>)

describe('Connections page', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(api.getConnections).mockResolvedValue([{
      id: 'c1', name: 'ERP', connectorType: 'REST', isActive: true, config: { baseUrl: 'https://erp.example.com', timeoutSeconds: 9 }, storedSecrets: ['authToken'], connectorCount: 0, grants: [],
    }])
  })

  it('keeps stored credentials and settings the form does not show when a connection is edited', async () => {
    as({ superadmin: true })
    render(<Connections />)
    fireEvent.click(await screen.findByRole('button', { name: 'Edit' }))
    const dialog = screen.getByRole('dialog')
    expect(within(dialog).queryByLabelText('Path')).toBeNull()
    expect(within(dialog).getByLabelText('Auth token', { exact: false })).toHaveValue('')
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(api.saveConnection).toHaveBeenCalledWith('c1', expect.objectContaining({
      config: { baseUrl: 'https://erp.example.com', timeoutSeconds: 9, authToken: '' },
    })))
  })

  it('grants a connection to a tenant within a scope', async () => {
    as({ superadmin: true })
    render(<Connections />)
    fireEvent.click(await screen.findByRole('button', { name: 'Grant to a tenant' }))
    const dialog = screen.getByRole('dialog')
    fireEvent.change(within(dialog).getByLabelText('Tenant'), { target: { value: 't2' } })
    fireEvent.change(within(dialog).getByLabelText('Allowed path', { exact: false }), { target: { value: 'v1/meters' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Grant' }))
    await waitFor(() => expect(api.grantConnection).toHaveBeenCalledWith('c1', 't2', expect.objectContaining({ scopePrefix: 'v1/meters' })))
  })

  it('lets a tenant administrator request a connection, but not manage them', async () => {
    as({ abilities: ['tenant:manage'] })
    render(<Connections />)
    fireEvent.click(await screen.findByRole('button', { name: 'Request a connection' }))
    expect(api.getConnections).not.toHaveBeenCalled()
    const dialog = screen.getByRole('dialog')
    fireEvent.change(within(dialog).getByLabelText('What should be connected?'), { target: { value: 'Meter API' } })
    fireEvent.change(within(dialog).getByLabelText('Details for the system administrator', { exact: false }), { target: { value: 'Daily values' } })
    fireEvent.click(within(dialog).getByRole('button', { name: 'Send request' }))
    await waitFor(() => expect(api.requestConnection).toHaveBeenCalledWith('t1', { connectorType: 'REST', subject: 'Meter API', details: 'Daily values' }))
  })
})
