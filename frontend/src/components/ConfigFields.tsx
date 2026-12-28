import { useTranslation } from 'react-i18next';
import type { ConnectorConfigField } from '../lib/connectorFields';

/** The settings of a connector or a connection as form fields. */
export default function ConfigFields({ fields, values, onChange, isStored, isLocked, idPrefix, enforceRequired = false }: {
  fields: ConnectorConfigField[];
  values: Record<string, string>;
  onChange: (key: string, value: string) => void;
  /** Whether a credential is stored; its value is never shown. */
  isStored: (key: string) => boolean;
  isLocked?: (key: string) => boolean;
  idPrefix: string;
  /** Let the browser refuse empty required fields; off while editing, where credentials stay empty. */
  enforceRequired?: boolean;
}) {
  const { t } = useTranslation();
  const text = (value?: string) => (value?.startsWith('connectors.') || value?.startsWith('common.') ? t(value) : value);
  return (
    <div className="grid grid-cols-1 gap-3">
      {fields.map((field) => {
        const stored = Boolean(field.sensitive) && isStored(field.key);
        const common = {
          id: `${idPrefix}-${field.key}`,
          value: values[field.key] || '',
          disabled: isLocked?.(field.key),
          onChange: (e: { target: { value: string } }) => onChange(field.key, e.target.value),
        };
        const placeholder = stored ? t('connectors.leaveEmptyToKeep') : text(field.placeholder);
        return (
          <div key={field.key}>
            <div className="flex items-baseline gap-1 mb-1">
              <label htmlFor={common.id} className="block text-sm text-slate-600 dark:text-slate-300">{text(field.label)}</label>
              {field.required && <span className="text-sm text-red-600" title={t('common.required')}>*</span>}
              {stored && <span className="text-xs text-emerald-700">{t('connectors.secretStored')}</span>}
            </div>
            {field.type === 'select' ? (
              <select {...common} className="input">
                <option value="">{t('connectors.platformDefault')}</option>
                {(field.options || []).map((option) => <option key={option} value={option}>{option}</option>)}
              </select>
            ) : field.type === 'textarea' ? (
              <textarea {...common} rows={4} className="input font-mono text-xs" placeholder={placeholder} />
            ) : (
              <input {...common} type={field.type || 'text'} className="input" placeholder={placeholder} required={enforceRequired && field.required} autoComplete={field.sensitive ? 'new-password' : undefined} />
            )}
            {field.hint && <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">{text(field.hint)}</p>}
          </div>
        );
      })}
    </div>
  );
}
