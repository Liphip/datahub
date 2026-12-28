import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '../stores/auth';
import api from '../services/api';
import { errorMessage } from '../lib/errorMessage';
import type { BackupOverview, BackupSchedule, SystemComponent, SystemStatus } from '../types';

const stateColors: Record<SystemComponent['state'], string> = {
  OK: 'bg-green-100 text-green-800', STARTING: 'bg-amber-100 text-amber-800', DOWN: 'bg-red-100 text-red-800', DONE: 'bg-gray-100 text-gray-700',
};
const stateLabels: Record<SystemComponent['state'], string> = { OK: 'system.stateOk', STARTING: 'system.stateStarting', DOWN: 'system.stateDown', DONE: 'system.stateDone' };
const POLL_MS = 5000;

const time = (value?: string | null) => (value ? new Date(value).toLocaleString() : '');
const size = (bytes: number) => {
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const step = bytes > 0 ? Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1) : 0;
  return `${(bytes / 1024 ** step).toLocaleString(undefined, { maximumFractionDigits: 1 })} ${units[step]}`;
};

/** Operation of the installation: state and versions of the components, and backups. */
export default function System() {
  const { t } = useTranslation();
  const { user } = useAuthStore();
  if (!user?.superadmin) return <div className="card text-center py-12"><p className="text-gray-500">{t('system.noPermission')}</p></div>;
  return (
    <div className="px-4 py-6 sm:px-0 space-y-8">
      <div>
        <h1 className="text-2xl font-bold text-gray-900">{t('system.title')}</h1>
        <p className="mt-1 text-sm text-slate-600">{t('system.intro')}</p>
      </div>
      <Components />
      <Backups />
    </div>
  );
}

function ErrorBox({ text }: { text: string }) {
  return text ? <div role="alert" className="bg-red-50 border border-red-200 text-red-700 px-4 py-3 rounded-sm text-sm break-words">{text}</div> : null;
}

function Components() {
  const { t } = useTranslation();
  const [status, setStatus] = useState<SystemStatus | null>(null);
  const [error, setError] = useState('');
  const load = useCallback(async () => {
    try { setStatus(await api.getSystemStatus()); setError(''); } catch (err) { setError(errorMessage(err, t('common.loadingFailed'))); }
  }, [t]);
  useEffect(() => { void load(); }, [load]);
  const down = status?.components.filter((c) => c.state === 'DOWN').length ?? 0;

  return (
    <section className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h2 className="text-lg font-semibold">{t('system.components')}</h2>
        <div className="flex items-center gap-3">
          {status?.monitoringUrl && <a className="text-sm text-primary-600" href={status.monitoringUrl} target="_blank" rel="noreferrer">{t('system.monitoring')}</a>}
          <button className="btn-secondary text-sm" onClick={() => void load()}>{t('common.refresh')}</button>
        </div>
      </div>
      <ErrorBox text={error} />
      {status && (
        <>
          <p className="text-sm text-slate-600">
            {t('system.versionLine', { version: status.version, platform: status.platform })}
            {status.components.length > 0 && ` · ${down === 0 ? t('system.allFine') : t('system.someDown', { count: down })}`}
          </p>
          {status.error && <ErrorBox text={t('system.inventoryFailed', { error: status.error })} />}
          {status.brokerUsers.enabled && status.brokerUsers.lastError && <ErrorBox text={t('system.brokerFailed', { error: status.brokerUsers.lastError })} />}
          {status.components.length > 0 && (
            <div className="card p-0! overflow-x-auto">
              <table className="min-w-full text-sm">
                <thead className="text-left text-slate-500"><tr>
                  <th className="px-4 py-2 font-medium">{t('system.component')}</th><th className="px-4 py-2 font-medium">{t('common.status')}</th>
                  <th className="px-4 py-2 font-medium">{t('common.version')}</th><th className="px-4 py-2 font-medium">{t('system.restarts')}</th>
                </tr></thead>
                <tbody>
                  {status.components.map((c) => (
                    <tr key={c.name} className="border-t border-slate-200">
                      <td className="px-4 py-2 font-medium">{c.name}</td>
                      <td className="px-4 py-2">
                        <span className={`px-2 py-0.5 rounded-full text-xs ${stateColors[c.state]}`}>{t(stateLabels[c.state])}</span>
                        {c.wanted > 1 && <span className="ml-2 text-xs text-slate-500">{c.ready}/{c.wanted}</span>}
                        {c.detail && <span className="ml-2 text-xs text-slate-500">{c.detail}</span>}
                      </td>
                      <td className="px-4 py-2 text-slate-600 break-all">{c.version}</td>
                      <td className="px-4 py-2 text-slate-600">{c.restarts ?? ''}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          <p className="text-xs text-slate-500">{t('system.upgradeHint')}</p>
        </>
      )}
    </section>
  );
}

function Backups() {
  const { t } = useTranslation();
  const [overview, setOverview] = useState<BackupOverview | null>(null);
  const [error, setError] = useState('');
  const [restoring, setRestoring] = useState<string | null>(null);
  const running = overview?.activity.status === 'RUNNING';
  const load = useCallback(async () => setOverview(await api.getBackups()), []);

  useEffect(() => { load().catch((err) => setError(errorMessage(err, t('common.loadingFailed')))); }, [load, t]);
  useEffect(() => {
    if (!running) return;
    // While a restore changes the databases over, requests fail for a moment.
    const timer = setInterval(() => { load().catch(() => undefined); }, POLL_MS);
    return () => clearInterval(timer);
  }, [running, load]);

  const run = async (action: () => Promise<unknown>) => {
    setError('');
    try { await action(); await load(); return true; } catch (err) { setError(errorMessage(err, t('common.saveFailed'))); return false; }
  };
  const remove = (id: string) => { if (window.confirm(t('system.deleteConfirm', { id }))) void run(() => api.deleteBackup(id)); };

  if (!overview) return <ErrorBox text={error} />;
  const { activity } = overview;
  return (
    <section className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h2 className="text-lg font-semibold">{t('system.backups')}</h2>
        {overview.destination && <button className="btn-primary text-sm" disabled={running} onClick={() => void run(() => api.startBackup())}>{t('system.backupNow')}</button>}
      </div>
      <ErrorBox text={error} />
      {!overview.destination ? <div className="card text-sm text-slate-600">{t('system.noDestination')}</div> : (
        <>
          <p className="text-sm text-slate-600">{t('system.destination', { destination: overview.destination })}</p>
          {overview.error && <ErrorBox text={t('system.destinationFailed', { error: overview.error })} />}
          {running && <div role="status" className="bg-blue-50 border border-blue-200 text-blue-800 px-4 py-3 rounded-sm text-sm">{t(activity.action === 'restore' ? 'system.restoreRunning' : 'system.backupRunning', { id: activity.backup })}</div>}
          {activity.status === 'FAILED' && <ErrorBox text={t(activity.action === 'restore' ? 'system.restoreFailed' : 'system.backupFailed', { id: activity.backup, error: activity.error })} />}
          {activity.status === 'SUCCEEDED' && activity.action === 'restore' && <div role="status" className="bg-green-50 border border-green-200 text-green-800 px-4 py-3 rounded-sm text-sm">{t('system.restoreDone', { id: activity.backup, time: time(activity.finishedAt) })}</div>}
          <ScheduleForm schedule={overview.schedule} onSave={(schedule) => run(() => api.saveBackupSchedule(schedule))} />
          {overview.items.length === 0 ? !overview.error && <div className="card text-center py-8 text-slate-500">{t('system.noBackups')}</div> : (
            <div className="card p-0! overflow-x-auto">
              <table className="min-w-full text-sm">
                <thead className="text-left text-slate-500"><tr>
                  <th className="px-4 py-2 font-medium">{t('common.created')}</th><th className="px-4 py-2 font-medium">{t('common.type')}</th>
                  <th className="px-4 py-2 font-medium">{t('system.size')}</th><th className="px-4 py-2 font-medium">{t('common.version')}</th><th className="px-4 py-2" />
                </tr></thead>
                <tbody>
                  {overview.items.map((item) => (
                    <tr key={item.id} className="border-t border-slate-200">
                      <td className="px-4 py-2">{time(item.createdAt)}</td>
                      <td className="px-4 py-2 text-slate-600">{t(item.scheduled ? 'system.scheduled' : 'system.manual')}</td>
                      <td className="px-4 py-2 text-slate-600">{size(item.size)}</td>
                      <td className="px-4 py-2 text-slate-600">{item.version}</td>
                      <td className="px-4 py-2 text-right whitespace-nowrap space-x-3">
                        <button className="text-primary-600 disabled:text-slate-400" disabled={running || !item.restorable} title={item.restorable ? undefined : t('system.otherStructure')} onClick={() => setRestoring(item.id)}>{t('system.restore')}</button>
                        <button className="text-red-600 disabled:text-slate-400" disabled={running} onClick={() => remove(item.id)}>{t('common.delete')}</button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </>
      )}
      {restoring && <RestoreDialog id={restoring} onClose={() => setRestoring(null)} onRestore={async () => { await run(() => api.restoreBackup(restoring)); setRestoring(null); }} />}
    </section>
  );
}

function ScheduleForm({ schedule, onSave }: { schedule: BackupSchedule; onSave: (schedule: BackupSchedule) => Promise<boolean> }) {
  const { t } = useTranslation();
  // A schedule that was never set offers the time zone of this browser.
  const [value, setValue] = useState<BackupSchedule>(schedule.enabled ? schedule : { ...schedule, zone: Intl.DateTimeFormat().resolvedOptions().timeZone || schedule.zone });
  const [saved, setSaved] = useState(false);
  const change = (part: Partial<BackupSchedule>) => { setValue((v) => ({ ...v, ...part })); setSaved(false); };
  const submit = async (e: FormEvent) => { e.preventDefault(); setSaved(await onSave(value)); };
  return (
    <form onSubmit={submit} className="card flex flex-wrap items-end gap-4 text-sm">
      <label className="flex items-center gap-2 pb-2"><input type="checkbox" checked={value.enabled} onChange={(e) => change({ enabled: e.target.checked })} />{t('system.daily')}</label>
      <label className="block">{t('system.time')}<input type="time" required className="input w-full" value={value.time} onChange={(e) => change({ time: e.target.value })} /></label>
      <label className="block">{t('system.zone')}<input required className="input w-full" value={value.zone} onChange={(e) => change({ zone: e.target.value })} /></label>
      <label className="block">{t('system.keep')}<input type="number" min={1} max={1000} required className="input w-full" value={value.keep} onChange={(e) => change({ keep: Number(e.target.value) })} /></label>
      <button type="submit" className="btn-secondary">{t('common.save')}</button>
      {saved && <span role="status" className="pb-2 text-green-700">{t('common.saved')}</span>}
    </form>
  );
}

function RestoreDialog({ id, onRestore, onClose }: { id: string; onRestore: () => Promise<void>; onClose: () => void }) {
  const { t } = useTranslation();
  const [typed, setTyped] = useState('');
  const [busy, setBusy] = useState(false);
  const submit = async (e: FormEvent) => { e.preventDefault(); setBusy(true); await onRestore(); };
  return (
    <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50 p-4">
      <form role="dialog" aria-modal="true" aria-label={t('system.restoreTitle')} onSubmit={submit} className="bg-white rounded-lg p-6 max-w-lg w-full space-y-4">
        <h2 className="text-xl font-bold">{t('system.restoreTitle')}</h2>
        <p className="text-sm text-slate-600">{t('system.restoreWarning')}</p>
        <label className="block text-sm">{t('system.restoreConfirm', { id })}<input autoFocus className="input w-full font-mono" value={typed} onChange={(e) => setTyped(e.target.value)} /></label>
        <div className="flex justify-end gap-2">
          <button type="button" className="btn-secondary" onClick={onClose}>{t('common.cancel')}</button>
          <button type="submit" className="btn-danger" disabled={busy || typed !== id}>{t('system.restore')}</button>
        </div>
      </form>
    </div>
  );
}
