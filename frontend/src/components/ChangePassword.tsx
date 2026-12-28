import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import api from '../services/api';

const MIN_LENGTH = 8;

/** Changes the password of the signed-in user, who has to know the current one. */
export default function ChangePassword({ onClose }: { onClose: () => void }) {
  const { t } = useTranslation();
  const [current, setCurrent] = useState('');
  const [next, setNext] = useState('');
  const [repeated, setRepeated] = useState('');
  const [busy, setBusy] = useState(false);
  const [done, setDone] = useState(false);
  const [error, setError] = useState('');

  const save = async (event: React.FormEvent) => {
    event.preventDefault();
    if (next !== repeated) return setError(t('ownPassword.different'));
    setError('');
    setBusy(true);
    try {
      await api.changePassword(current, next);
      setDone(true);
    } catch (e: unknown) {
      const status = (e as { response?: { status?: number } })?.response?.status;
      setError(t(status === 403 ? 'ownPassword.wrong' : status === 429 ? 'ownPassword.tooMany' : 'ownPassword.failed'));
    } finally {
      setBusy(false);
    }
  };

  const field = (label: string, value: string, change: (value: string) => void, autoComplete: string, minLength?: number) => (
    <label className="block">
      {label}
      <input className="input w-full" type="password" required autoComplete={autoComplete} minLength={minLength} value={value} onChange={(e) => change(e.target.value)} />
    </label>
  );

  return (
    <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
      <section role="dialog" aria-modal="true" aria-labelledby="own-password-title" className="bg-white dark:bg-slate-900 rounded-lg p-6 max-w-md w-full space-y-3">
        <h2 id="own-password-title" className="text-xl font-bold">{t('ownPassword.title')}</h2>
        {done ? (
          <>
            <p role="status">{t('ownPassword.done')}</p>
            <button type="button" className="btn-primary" onClick={onClose}>{t('common.close')}</button>
          </>
        ) : (
          <form className="space-y-3" onSubmit={save}>
            <p>{t('ownPassword.help')}</p>
            {error && <p role="alert" className="text-red-600 dark:text-red-400">{error}</p>}
            {field(t('ownPassword.current'), current, setCurrent, 'current-password')}
            {field(t('ownPassword.new', { count: MIN_LENGTH }), next, setNext, 'new-password', MIN_LENGTH)}
            {field(t('ownPassword.repeat'), repeated, setRepeated, 'new-password')}
            <button type="submit" disabled={busy} className="btn-primary">{t('common.save')}</button>
            <button type="button" className="btn-secondary ml-2" onClick={onClose}>{t('common.cancel')}</button>
          </form>
        )}
      </section>
    </div>
  );
}
