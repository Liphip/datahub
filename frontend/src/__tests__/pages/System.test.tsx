import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from '@testing-library/react'
import System from '../../pages/System'
import { useAuthStore } from '../../stores/auth'
import api from '../../services/api'
import type { BackupOverview } from '../../types'

vi.mock('../../stores/auth', () => ({ useAuthStore: vi.fn() }))
vi.mock('../../services/api', () => ({
  default: {
    getSystemStatus: vi.fn(async () => ({
      version: '1.0.0', platform: 'Docker Compose', brokerUsers: { enabled: true }, monitoringUrl: '/monitoring/',
      components: [{ name: 'kafka', version: 'kafka:4', state: 'OK', ready: 1, wanted: 1, restarts: 0 }, { name: 'loki', version: 'loki:3', state: 'DOWN', detail: 'exited (137)', ready: 0, wanted: 1, restarts: 4 }],
    })),
    getBackups: vi.fn(), startBackup: vi.fn(async () => undefined), restoreBackup: vi.fn(async () => undefined), saveBackupSchedule: vi.fn(async () => undefined),
  },
}))

const as = (superadmin: boolean) => vi.mocked(useAuthStore).mockReturnValue({ user: { superadmin } } as unknown as ReturnType<typeof useAuthStore>)
const overview: BackupOverview = {
  destination: '/data/backups', schedule: { enabled: true, time: '02:00', zone: 'Europe/Berlin', keep: 14 }, activity: { status: 'IDLE' },
  items: [
    { id: '20260102T000000Z', createdAt: '2026-01-02T00:00:00Z', seconds: 3, version: '1.0.0', scheduled: true, size: 1536, restorable: true },
    { id: '20260101T000000Z', createdAt: '2026-01-01T00:00:00Z', seconds: 3, version: '0.9.0', scheduled: false, size: 10, restorable: false },
  ],
}

describe('System page', () => {
  beforeEach(() => { vi.clearAllMocks(); as(true); vi.mocked(api.getBackups).mockResolvedValue(overview) })

  it('is closed to everybody else', () => {
    as(false)
    render(<System />)
    expect(screen.getByText('Only system administrators can open this page.')).toBeInTheDocument()
    expect(api.getSystemStatus).not.toHaveBeenCalled()
  })

  it('shows what is not working', async () => {
    render(<System />)
    expect(await screen.findByText(/1 not working/)).toBeInTheDocument()
    expect(screen.getByText('exited (137)')).toBeInTheDocument()
  })

  it('restores only after the id was typed, and only backups of this structure', async () => {
    render(<System />)
    const [current, old] = await screen.findAllByRole('button', { name: 'Restore' })
    expect(old).toBeDisabled()
    fireEvent.click(current)
    const dialog = screen.getByRole('dialog')
    const restore = within(dialog).getByRole('button', { name: 'Restore' })
    expect(restore).toBeDisabled()
    fireEvent.change(within(dialog).getByRole('textbox'), { target: { value: '20260102T000000Z' } })
    fireEvent.click(restore)
    await waitFor(() => expect(api.restoreBackup).toHaveBeenCalledWith('20260102T000000Z'))
  })

  it('saves the schedule', async () => {
    render(<System />)
    fireEvent.change(await screen.findByLabelText('Scheduled backups to keep'), { target: { value: '7' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(api.saveBackupSchedule).toHaveBeenCalledWith({ enabled: true, time: '02:00', zone: 'Europe/Berlin', keep: 7 }))
  })
})
