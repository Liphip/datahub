import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import api from '../services/api';
import type { DeadLetter, Pipeline } from '../types';
import { errorMessage } from '../lib/errorMessage';

/** One record the executors could not process, with its ways out: requeue or delete (PIP-13). */
export default function DeadLetterItem({ letter, pipelines, onChanged }: { letter: DeadLetter; pipelines: Pipeline[]; onChanged: () => void }) {
  const { t } = useTranslation();
  const [target, setTarget] = useState('');
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState('');

  const run = async (action: () => Promise<unknown>) => {
    setBusy(true);
    setFailed('');
    try {
      await action();
      onChanged();
    } catch (err) {
      setFailed(errorMessage(err, t('deadLetter.failed')));
    } finally {
      setBusy(false);
      setConfirming(false);
    }
  };

  return (
    <li className="card p-4!">
      <div className="text-xs text-slate-500">{new Date(letter.createdAt).toLocaleString()} · {t('audit.channel')}: {letter.channel}</div>
      <div className="mt-1 text-sm text-red-700 break-words">{t('audit.error')}: {letter.error}</div>
      <pre className="mt-2 max-h-40 overflow-auto rounded-sm bg-gray-50 p-2 text-xs whitespace-pre-wrap break-all">{letter.payload}</pre>
      <div className="mt-3 flex flex-wrap items-center gap-2">
        {letter.requeuedAt && <span className="text-sm text-green-700">{t('deadLetter.requeued', { time: new Date(letter.requeuedAt).toLocaleString() })}</span>}
        {letter.requeueable && (
          <>
            <select className="input w-auto! text-sm" aria-label={t('deadLetter.target')} value={target} onChange={(e) => setTarget(e.target.value)}>
              <option value="">{t('deadLetter.original')}</option>
              {pipelines.map((p) => <option key={p.id} value={p.id}>{p.name}</option>)}
            </select>
            <button className="btn-secondary text-sm" disabled={busy} onClick={() => run(() => api.requeueDeadLetter(letter.id, target || undefined))}>{t('deadLetter.requeue')}</button>
          </>
        )}
        <button
          className="btn-secondary text-sm text-red-700"
          disabled={busy}
          onClick={() => (confirming ? run(() => api.deleteDeadLetter(letter.id)) : setConfirming(true))}
        >
          {t(confirming ? 'deadLetter.confirmDelete' : 'common.delete')}
        </button>
      </div>
      {failed && <p role="alert" className="mt-2 text-sm text-red-700">{failed}</p>}
    </li>
  );
}
