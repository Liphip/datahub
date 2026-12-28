import { describe, it, expect, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import Dashboards from '../../pages/Dashboards'
import api from '../../services/api'

vi.mock('../../stores/auth', () => ({ useAuthStore: () => ({ user: {}, selectedTenantId: 't1', tenantContexts: [] }) }))
vi.mock('../../services/api', () => ({ default: { getDashboardUrl: vi.fn() } }))

describe('Dashboards page', () => {
  it('shows the organisation of the selected tenant', async () => {
    vi.mocked(api.getDashboardUrl).mockResolvedValue('/dashboard/?orgId=7')
    render(<Dashboards />)
    expect(await screen.findByTitle('Dashboards')).toHaveAttribute('src', '/dashboard/?orgId=7')
    expect(api.getDashboardUrl).toHaveBeenCalledWith('t1')
  })

  it('says so while Grafana does not know the tenant', async () => {
    vi.mocked(api.getDashboardUrl).mockResolvedValue(null)
    render(<Dashboards />)
    expect(await screen.findByText(/not set up yet/)).toBeInTheDocument()
  })
})
