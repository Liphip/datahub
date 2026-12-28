import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '../stores/auth';
import api from '../services/api';
import { errorMessage } from '../lib/errorMessage';

/** The dashboards of the selected tenant in the bundled Grafana, which uses the session of the platform. */
export default function Dashboards() {
  const { user, selectedTenantId, tenantContexts } = useAuthStore();
  const tenantId = selectedTenantId || user?.tenantId || tenantContexts[0]?.tenantId;
  return tenantId ? <TenantDashboards key={tenantId} tenantId={tenantId} /> : null;
}

function TenantDashboards({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  /** Undefined while loading, null when Grafana does not know the tenant yet. */
  const [url, setUrl] = useState<string | null>();
  const [error, setError] = useState('');
  useEffect(() => {
    let current = true;
    api.getDashboardUrl(tenantId).then((value) => { if (current) setUrl(value); }).catch((err) => { if (current) setError(errorMessage(err, t('common.loadingFailed'))); });
    return () => { current = false; };
  }, [tenantId, t]);

  return (
    <div className="px-4 py-6 sm:px-0 flex flex-col gap-4 h-[calc(100vh-4rem)]">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="text-2xl font-bold text-gray-900">{t('dashboards.title')}</h1>
          <p className="mt-1 text-sm text-slate-600">{t('dashboards.intro')}</p>
        </div>
        {url && <a className="text-sm text-primary-600" href={url} target="_blank" rel="noreferrer">{t('dashboards.newTab')}</a>}
      </div>
      {error && <div role="alert" className="bg-red-50 border border-red-200 text-red-700 px-4 py-3 rounded-sm text-sm">{error}</div>}
      {url === null && <div className="card text-sm text-slate-600">{t('dashboards.notReady')}</div>}
      {url && <iframe src={url} title={t('dashboards.title')} className="w-full flex-1 min-h-96 rounded-lg border border-slate-200" />}
    </div>
  );
}
