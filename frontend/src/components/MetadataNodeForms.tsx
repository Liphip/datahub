import type { EnrichConfig, MetadataType, SaveMetadataMapping } from '../types';
import { useTranslation } from 'react-i18next';
import { splitList } from '../lib/metadataNodes';

const input = 'border rounded-sm px-2 py-1 text-sm w-full';
const labelCls = 'block text-xs font-medium text-gray-600 mb-1';
const hint = 'text-[10px] text-gray-400 mt-1';

const schemesOf = (types: MetadataType[]) =>
  types.flatMap((t) => t.identifierSchemes.map((s) => ({ scheme: s.scheme, label: `${s.name ?? s.scheme} (${t.name})` })));

export function EnrichForm({ config, types, disabled, onChange }: {
  config: EnrichConfig;
  types: MetadataType[];
  disabled: boolean;
  onChange: (config: EnrichConfig) => void;
}) {
  const { t } = useTranslation();
  const setOutput = (i: number, patch: Partial<EnrichConfig['outputs'][number]>) =>
    onChange({ ...config, outputs: config.outputs.map((o, j) => (j === i ? { ...o, ...patch } : o)) });

  return (
    <div className="space-y-3">
      <div>
        <label className={labelCls}>{t('metadataForms.findObjectBy')}</label>
        <select className={input} disabled={disabled} value={config.match.scheme} onChange={(e) => onChange({ ...config, match: { ...config.match, scheme: e.target.value } })}>
          <option value="">{t('metadataForms.identifierScheme')}</option>
          {schemesOf(types).map((s) => <option key={s.scheme} value={s.scheme}>{s.label}</option>)}
        </select>
      </div>
      <div>
        <label className={labelCls}>{t('metadataForms.recordFieldWithTheIdentifier')}</label>
        <input className={input} disabled={disabled} placeholder="devEUI" value={config.match.field}
          onChange={(e) => onChange({ ...config, match: { ...config.match, field: e.target.value } })} />
      </div>
      <div>
        <label className={labelCls}>{t('metadataForms.recordTimeFieldOptional')}</label>
        <input className={input} disabled={disabled} placeholder="time" value={config.timestampField ?? ''}
          onChange={(e) => onChange({ ...config, timestampField: e.target.value || undefined })} />
        <p className={hint}>{t('metadataForms.metadataValidAtThisTimeIsUsedSoA')}</p>
      </div>
      <div className="space-y-2">
        <span className={labelCls}>{t('metadataForms.addToEachRecord')}</span>
        {config.outputs.map((o, i) => (
          <div key={i} className="rounded-sm border border-gray-200 p-2 space-y-1">
            <span className="block text-[10px] text-gray-500">{t('metadataForms.recordField')}</span>
            <input className={input} disabled={disabled} placeholder="e.g. location" value={o.as} onChange={(e) => setOutput(i, { as: e.target.value })} />
            <span className="block text-[10px] text-gray-500">{t('metadataForms.followRelationsOptional')}</span>
            <input className={input} disabled={disabled} placeholder={t('metadataForms.eGMarketLocationLocation')} value={(o.path ?? []).join(', ')}
              onChange={(e) => setOutput(i, { path: splitList(e.target.value) })} />
            {config.outputs.length > 1 && (
              <button type="button" disabled={disabled} className="text-[11px] text-red-600" onClick={() => onChange({ ...config, outputs: config.outputs.filter((_, j) => j !== i) })}>{t('common.remove')}</button>
            )}
          </div>
        ))}
        <button type="button" disabled={disabled} className="text-xs text-primary-600" onClick={() => onChange({ ...config, outputs: [...config.outputs, { as: '' }] })}>{t('metadataForms.addOutput')}</button>
        <p className={hint}>{t('metadataForms.withoutRelationsTheMatchedObjectIs')}</p>
      </div>
      <div>
        <label className={labelCls}>{t('metadataForms.noMetadataFound')}</label>
        <select className={input} disabled={disabled} value={config.onMissing ?? 'keep'} onChange={(e) => onChange({ ...config, onMissing: e.target.value as EnrichConfig['onMissing'] })}>
          <option value="keep">{t('metadataForms.keepRecordWithoutMetadata')}</option>
          <option value="drop">{t('metadataForms.dropRecord')}</option>
          <option value="fail">{t('metadataForms.failTheRun')}</option>
        </select>
      </div>
    </div>
  );
}

export function SaveMetadataForm({ config, types, disabled, onChange }: {
  config: SaveMetadataMapping;
  types: MetadataType[];
  disabled: boolean;
  onChange: (config: SaveMetadataMapping) => void;
}) {
  const { t } = useTranslation();
  const type = types.find((t) => t.typeKey === config.type);
  const relations = config.relations ?? [];
  const setRelation = (relation: string, field: string) => {
    const r = type?.relationSchema.find((x) => x.relation === relation);
    const target = types.find((t) => t.typeKey === r?.targetType);
    const rest = relations.filter((x) => x.relation !== relation);
    onChange({
      ...config,
      relations: field && target
        ? [...rest, { relation, type: target.typeKey, scheme: target.identifierSchemes[0]?.scheme ?? '', field, create: true }]
        : rest,
    });
  };
  const allAttributes = config.attributes === '*';

  return (
    <div className="space-y-3">
      <div>
        <label className={labelCls}>{t('metadataForms.metadataType')}</label>
        <select className={input} disabled={disabled} value={config.type}
          onChange={(e) => {
            const next = types.find((t) => t.typeKey === e.target.value);
            onChange({ ...config, type: e.target.value, match: { ...config.match, scheme: next?.identifierSchemes[0]?.scheme ?? '' }, relations: [] });
          }}>
          <option value="">{t('metadataForms.type')}</option>
          {types.map((t) => <option key={t.id} value={t.typeKey}>{t.name}</option>)}
        </select>
        {types.length === 0 && <p className="text-xs text-amber-600 mt-1">{t('metadataForms.noMetadataTypesYetInstallATemplate')}</p>}
      </div>
      {type && (
        <>
          <div>
            <label className={labelCls}>{t('metadataForms.identifiedBy')}</label>
            <select className={input} disabled={disabled} value={config.match.scheme} onChange={(e) => onChange({ ...config, match: { ...config.match, scheme: e.target.value } })}>
              {type.identifierSchemes.map((s) => <option key={s.scheme} value={s.scheme}>{s.name ?? s.scheme}</option>)}
            </select>
            <input className={`${input} mt-1`} disabled={disabled} placeholder={t('metadataForms.recordFieldEGEqunr')} value={config.match.field}
              onChange={(e) => onChange({ ...config, match: { ...config.match, field: e.target.value } })} />
          </div>
          <div>
            <label className={labelCls}>{t('metadataForms.nameFieldOptional')}</label>
            <input className={input} disabled={disabled} value={config.nameField ?? ''} onChange={(e) => onChange({ ...config, nameField: e.target.value || undefined })} />
          </div>
          <div>
            <label className="flex items-center gap-2 text-xs text-gray-600">
              <input type="checkbox" disabled={disabled} checked={allAttributes}
                onChange={(e) => onChange({ ...config, attributes: e.target.checked ? '*' : Object.fromEntries(type.attributeSchema.map((a) => [a.name, a.name])) })} />
              {t('metadataForms.storeAllRecordFieldsAsAttributes')}
            </label>
            {!allAttributes && type.attributeSchema.map((a) => (
              <label key={a.name} className="grid grid-cols-[6rem_1fr] items-center gap-1 mt-1 text-xs">
                <span className="truncate text-gray-600" title={a.name}>{a.name}</span>
                <input className={input} disabled={disabled} placeholder={t('metadataForms.recordField2')}
                  value={(config.attributes as Record<string, string> | undefined)?.[a.name] ?? ''}
                  onChange={(e) => {
                    const next = { ...(config.attributes as Record<string, string>) };
                    if (e.target.value) next[a.name] = e.target.value; else delete next[a.name];
                    onChange({ ...config, attributes: next });
                  }} />
              </label>
            ))}
          </div>
          {type.relationSchema.length > 0 && (
            <div>
              <span className={labelCls}>{t('metadataForms.relationsRecordFieldWithTheTargets')}</span>
              {type.relationSchema.map((r) => (
                <label key={r.relation} className="grid grid-cols-[6rem_1fr] items-center gap-1 mt-1 text-xs">
                  <span className="truncate text-gray-600" title={`${r.relation} → ${r.targetType}`}>{r.relation}</span>
                  <input className={input} disabled={disabled || !types.some((t) => t.typeKey === r.targetType)} placeholder={t('metadataForms.recordField2')}
                    value={relations.find((x) => x.relation === r.relation)?.field ?? ''} onChange={(e) => setRelation(r.relation, e.target.value)} />
                </label>
              ))}
              <p className={hint}>{t('metadataForms.missingTargetsAreCreatedSoTheSapExport')}</p>
            </div>
          )}
          <div>
            <label className={labelCls}>{t('metadataForms.validFromFieldOptional')}</label>
            <input className={input} disabled={disabled} value={config.validFromField ?? ''} onChange={(e) => onChange({ ...config, validFromField: e.target.value || undefined })} />
            <p className={hint}>{t('metadataForms.changesApplyFromThisDateEarlierReadings')}</p>
          </div>
        </>
      )}
    </div>
  );
}
