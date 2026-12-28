import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import api, { type ApiError } from '../services/api';
import type { Connector, RejectedDelivery } from '../types';

/** Records a lakehouse target refused, with the reason, and the choice to write them again or drop them. */
export default function RejectedRecords({ connector, canWrite, onClose }: { connector: Connector; canWrite: boolean; onClose: () => void }) {
  const { t } = useTranslation();
  const [items, setItems] = useState<RejectedDelivery[] | null>(null);
  const [error, setError] = useState('');
  const [confirming, setConfirming] = useState(false);

  const fail = useCallback((caught: unknown) => setError((caught as ApiError)?.response?.data?.error || t('rejected.failed')), [t]);
  const load = useCallback(() => api.getRejectedDeliveries(connector.id).then(setItems).catch(fail), [connector.id, fail]);
  useEffect(() => { void load(); }, [load]);

  const run = async (action: (id: string) => Promise<void>) => {
    setError('');
    setConfirming(false);
    try {
      await action.call(api, connector.id);
      await load();
    } catch (caught) {
      fail(caught);
    }
  };

  return (
    <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50" role="dialog" aria-modal="true" aria-labelledby="rejected-title">
      <div className="card w-full max-w-2xl max-h-[80vh] overflow-y-auto">
        <h2 id="rejected-title" className="text-xl font-bold mb-1">{t('rejected.title', { name: connector.name })}</h2>
        <p className="text-sm text-slate-600 dark:text-slate-300 mb-4">{t('rejected.intro')}</p>
        {error && <p role="alert" className="text-sm text-red-700 mb-3">{error}</p>}
        {items === null && !error && <p className="text-sm text-slate-500">{t('common.loading')}</p>}
        {items?.length === 0 && <p className="text-sm text-slate-500">{t('rejected.empty')}</p>}
        <ul className="space-y-2">
          {items?.map((item) => (
            <li key={item.id} className="rounded-sm border border-slate-200 dark:border-slate-700 p-3 text-sm">
              <div className="flex justify-between gap-3">
                <strong>{t('rejected.records', { count: item.records })}</strong>
                <span className="text-slate-500">{new Date(item.createdAt).toLocaleString()}</span>
              </div>
              <p className="mt-1 break-words">{item.error}</p>
            </li>
          ))}
        </ul>
        <div className="mt-4 flex justify-end gap-2">
          {canWrite && Boolean(items?.length) && (
            <>
              <button className="btn btn-secondary" onClick={() => (confirming ? void run(api.discardRejectedDeliveries) : setConfirming(true))}>
                {confirming ? t('rejected.confirmDiscard') : t('rejected.discard')}
              </button>
              <button className="btn btn-primary" onClick={() => void run(api.retryRejectedDeliveries)}>{t('rejected.retry')}</button>
            </>
          )}
          <button className="btn btn-secondary" onClick={onClose}>{t('common.close')}</button>
        </div>
      </div>
    </div>
  );
}
