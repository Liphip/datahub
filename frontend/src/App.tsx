import { Component, lazy, Suspense, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import i18n from './i18n';
import type { ErrorInfo, ReactNode } from 'react';
import { BrowserRouter, Routes, Route, Navigate } from 'react-router';
import { useAuthStore } from './stores/auth';
import { API_STATUS_EVENT } from './services/api';

/**
 * Defines the class `ErrorBoundary`, the contract implemented by this source unit.
 */
class ErrorBoundary extends Component<
  { children: ReactNode },
  { hasError: boolean; error: Error | null }
> {
  /**
   * Implements `constructor` for this source unit.
   */
  constructor(props: { children: ReactNode }) {
    super(props);
    this.state = { hasError: false, error: null };
  }

  /**
   * Retrieves or enumerates the requested state.
   */
  static getDerivedStateFromError(error: Error) {
    return { hasError: true, error };
  }

  /**
   * Implements `componentDidCatch` for this source unit.
   */
  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error('ErrorBoundary caught:', error, info.componentStack);
  }

  /**
   * Implements `render` for this source unit.
   */
  render() {
    if (this.state.hasError) {
      return (
        <div className="min-h-screen flex items-center justify-center bg-gray-50">
          <div className="max-w-md text-center p-8">
            <h1 className="text-xl font-bold text-gray-900 mb-2">{i18n.t('app.somethingWentWrong')}</h1>
            <p className="text-sm text-gray-500 mb-4">{this.state.error?.message}</p>
            <button
              onClick={() => {
                this.setState({ hasError: false, error: null });
                window.location.href = '/';
              }}
              className="px-4 py-2 bg-primary-600 text-white rounded-sm hover:bg-primary-700 text-sm"
            >
              {i18n.t('app.goToDashboard')}
            </button>
          </div>
        </div>
      );
    }
    return this.props.children;
  }
}
import Login from './pages/Login';
import Setup from './pages/Setup';
const Dashboard = lazy(() => import('./pages/Dashboard'));
const Modules = lazy(() => import('./pages/Modules'));
const ModuleEditor = lazy(() => import('./pages/ModuleEditor'));
const Pipelines = lazy(() => import('./pages/Pipelines'));
const PipelineEditor = lazy(() => import('./pages/PipelineEditor'));
const Connectors = lazy(() => import('./pages/Connectors'));
const Tenants = lazy(() => import('./pages/Tenants'));
const Users = lazy(() => import('./pages/Users'));
const Alerts = lazy(() => import('./pages/Alerts'));
const Metadata = lazy(() => import('./pages/Metadata'));
const ApiKeys = lazy(() => import('./pages/ApiKeys'));
const Connections = lazy(() => import('./pages/Connections'));
const Dashboards = lazy(() => import('./pages/Dashboards'));
const System = lazy(() => import('./pages/System'));
const Audit = lazy(() => import('./pages/Audit'));
const Data = lazy(() => import('./pages/Data'));
const RunDetail = lazy(() => import('./pages/RunDetail'));
import Layout from './components/Layout';

/**
 * Implements `ProtectedRoute` for this source unit.
 */
function ProtectedRoute({ children }: { children: React.ReactNode }) {
  const { isAuthenticated, isLoading } = useAuthStore();

  if (isLoading) {
    return (
      <div className="min-h-screen flex items-center justify-center">
        <div className="animate-spin rounded-full h-12 w-12 border-b-2 border-primary-600"></div>
      </div>
    );
  }

  if (!isAuthenticated) {
    return <Navigate to="/login" replace />;
  }

  return <>{children}</>;
}

/**
 * Implements `App` for this source unit.
 */
function App() {
  const { t } = useTranslation();
  const [apiAvailable, setApiAvailable] = useState(true);
  const [apiStatusMessage, setApiStatusMessage] = useState('');
  const checkAuth = useAuthStore((state) => state.checkAuth);

  useEffect(() => { void checkAuth(); }, [checkAuth]);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    /**
     * Implements `onStatus` for this source unit.
     */
    const onStatus = (event: Event) => {
      const detail = (event as CustomEvent<{ available: boolean; message?: string }>).detail;
      if (!detail) return;
      setApiAvailable(detail.available);
      setApiStatusMessage(detail.message || t('app.apiConnectionIssueDetected'));
    };

    /**
     * Implements `onOffline` for this source unit.
     */
    const onOffline = () => {
      setApiAvailable(false);
      setApiStatusMessage(t('app.networkOfflineReconnectToContinue'));
    };

    /**
     * Implements `onOnline` for this source unit.
     */
    const onOnline = () => {
      setApiAvailable(true);
      setApiStatusMessage('');
    };

    window.addEventListener(API_STATUS_EVENT, onStatus as EventListener);
    window.addEventListener('offline', onOffline);
    window.addEventListener('online', onOnline);

    return () => {
      window.removeEventListener(API_STATUS_EVENT, onStatus as EventListener);
      window.removeEventListener('offline', onOffline);
      window.removeEventListener('online', onOnline);
    };
  }, [t]);

  return (
    <ErrorBoundary>
    <BrowserRouter>
      {!apiAvailable && (
        <div className="bg-amber-50 border-b border-amber-200 text-amber-900 px-4 py-2 text-sm flex items-center justify-between">
          <span>{apiStatusMessage || t('app.apiUnavailableSomeDataMayBeOutdated')}</span>
          <button
            onClick={() => window.location.reload()}
            className="ml-4 px-2 py-1 rounded-sm border border-amber-400 hover:bg-amber-100"
          >
            {t('common.retry')}
          </button>
        </div>
      )}
      <Routes>
        <Route path="/login" element={<Login />} />
        <Route path="/setup" element={<Setup />} />
        
        <Route
          path="/*"
          element={
            <ProtectedRoute>
              <Layout>
                <Suspense fallback={<div className="min-h-[16rem] flex items-center justify-center text-sm text-slate-500">{t('app.loadingWorkspace')}</div>}>
                <Routes>
                  <Route path="/" element={<Dashboard />} />
                  <Route path="/modules" element={<Modules />} />
                  <Route path="/modules/:id" element={<ModuleEditor />} />
                  <Route path="/pipelines" element={<Pipelines />} />
                  <Route path="/pipelines/:id" element={<PipelineEditor />} />
                  <Route path="/pipelines/:id/runs/:runId" element={<RunDetail />} />
                  <Route path="/connectors" element={<Connectors />} />
                  <Route path="/connections" element={<Connections />} />
                  <Route path="/dashboards" element={<Dashboards />} />
                  <Route path="/system" element={<System />} />
                  <Route path="/tenants" element={<Tenants />} />
                  <Route path="/users" element={<Users />} />
                  <Route path="/alerts" element={<Alerts />} />
                  <Route path="/data" element={<Data />} />
                  <Route path="/metadata" element={<Metadata />} />
                  <Route path="/api-keys" element={<ApiKeys />} />
                  <Route path="/audit" element={<Audit />} />
                </Routes>
                </Suspense>
              </Layout>
            </ProtectedRoute>
          }
        />
      </Routes>
    </BrowserRouter>
    </ErrorBoundary>
  );
}

export default App;
