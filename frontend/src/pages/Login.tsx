import { useEffect, useRef, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { useTranslation } from 'react-i18next';
import api from '../services/api';
import { useAuthStore } from '../stores/auth';

export default function Login() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { login, completeOidcLogin } = useAuthStore();
  const [oidcEnabled, setOidcEnabled] = useState(false);
  const handoffStarted = useRef(false);
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    api.oidcStatus().then(status => setOidcEnabled(status.enabled)).catch(() => {});
    const params = new URLSearchParams(window.location.search);
    if (params.get('oidcError')) {
      setError(t('auth.oidcNotLinked'));
      window.history.replaceState(null, '', window.location.pathname);
    }
    const code = params.get('oidcCode');
    if (!code || handoffStarted.current) return;
    handoffStarted.current = true;
    window.history.replaceState(null, '', window.location.pathname);
    setLoading(true);
    completeOidcLogin(code).then(() => navigate('/')).catch(() => setError(t('auth.oidcFailed'))).finally(() => setLoading(false));
  }, [completeOidcLogin, navigate, t]);

  /**
   * Processes the named request, event, or operation.
   */
  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError('');
    setLoading(true);

    try {
      await login(email, password);
      navigate('/');
    } catch (err) {
      const status = (err as { response?: { status?: number } }).response?.status;
      setError(t(status === 429 ? 'auth.tooManyAttempts' : status === 401 ? 'auth.invalidCredentials' : 'auth.loginUnavailable'));
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="min-h-screen flex items-center justify-center bg-gray-100">
      <div className="max-w-md w-full space-y-8 p-8 bg-white rounded-lg shadow-sm">
        <div>
          <h2 className="text-center text-3xl font-extrabold text-gray-900">
            {t('auth.signIn')} {t('common.appName')}
          </h2>
        </div>
        
        {oidcEnabled && <a href="/api/internal/v1/auth/oidc/login" className="btn-secondary block text-center">{t('auth.oidcLogin')}</a>}
        <form className="mt-8 space-y-6" onSubmit={handleSubmit}>
          {error && (
            <div className="bg-red-50 border border-red-200 text-red-700 px-4 py-3 rounded-sm">
              {error}
            </div>
          )}
          
          <div className="rounded-md shadow-xs -space-y-px">
            <div>
              <label htmlFor="email" className="sr-only">
                {t('auth.emailAddress')}
              </label>
              <input
                id="email"
                name="email"
                type="email"
                autoComplete="email"
                required
                value={email}
                onChange={(e) => setEmail(e.target.value)}
                className="input rounded-t-md"
                placeholder={t('auth.emailAddress')}
              />
            </div>
            <div>
              <label htmlFor="password" className="sr-only">
                {t('auth.password')}
              </label>
              <input
                id="password"
                name="password"
                type="password"
                autoComplete="current-password"
                required
                value={password}
                onChange={(e) => setPassword(e.target.value)}
                className="input rounded-b-md"
                placeholder={t('auth.password')}
              />
            </div>
          </div>

          <div>
            <button
              type="submit"
              disabled={loading}
              className="btn-primary w-full flex justify-center"
            >
              {loading ? t('common.loading') : t('auth.login')}
            </button>
          </div>

          <div className="text-center text-sm text-gray-500">
            {t('auth.firstDeployment')}{' '}
            <Link to="/setup" className="text-primary-600 hover:text-primary-700">
              {t('auth.runInitialSetup')}
            </Link>
          </div>
        </form>
      </div>
    </div>
  );
}
