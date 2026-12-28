import { type ChangeEvent, useEffect, useEffectEvent, useRef, useState } from 'react';
import { useNow } from '../hooks/useNow';
import { Link, useNavigate, useSearchParams } from 'react-router';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '../stores/auth';
import api, { type ApiError } from '../services/api';
import type { Pipeline, PipelineRun, PipelineRunLineage, PipelineRunSummary, TenantLineageDefaults, TenantLineageDefaultsConfig, TenantLineageDefaultsDiagnostics, TenantPipelineRun } from '../types';

/**
 * Defines the type `RunMap`, the contract implemented by this source unit.
 */
type RunMap = Record<string, PipelineRun[]>;
/**
 * Defines the type `PipelineRunDetailFilter`, the contract implemented by this source unit.
 */
type PipelineRunDetailFilter = {
  startedFrom?: string;
  startedTo?: string;
  runStatus?: 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED';
  label?: string;
};
/**
 * Defines the type `HealthFilter`, the contract implemented by this source unit.
 */
type HealthFilter = 'ALL' | 'PROBLEMATIC' | 'RUNNING' | 'FAILED' | 'HEALTHY';
/**
 * Defines the type `SortMode`, the contract implemented by this source unit.
 */
type SortMode = 'RECENT_RUN' | 'NAME';
/**
 * Defines the type `SinceHoursFilter`, the contract implemented by this source unit.
 */
type SinceHoursFilter = 1 | 24 | 168 | null;
/**
 * Defines the type `BucketSortMode`, the contract implemented by this source unit.
 */
type BucketSortMode = 'NEWEST' | 'FAILED_FIRST';
/**
 * Defines the type `BucketRunStatusFilter`, the contract implemented by this source unit.
 */
type BucketRunStatusFilter = 'ALL' | 'RUNNING' | 'PENDING' | 'SUCCESS' | 'FAILED' | 'CANCELLED';
/**
 * Defines the type `LineageDirection`, the contract implemented by this source unit.
 */
type LineageDirection = 'both' | 'ancestors' | 'descendants';
/**
 * Defines the type `LineageStatusFilter`, the contract implemented by this source unit.
 */
type LineageStatusFilter = 'ALL' | 'INFLIGHT' | 'TERMINAL' | 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED' | 'CANCELLED';
/**
 * Defines the type `LineageFetchMode`, the contract implemented by this source unit.
 */
type LineageFetchMode = 'SUMMARY' | 'DETAILS';
/**
 * Defines the type `LineageSafeScopePolicy`, the contract implemented by this source unit.
 */
type LineageSafeScopePolicy = 'AUTO' | 'RUN' | 'PIPELINE';
/**
 * Defines the type `LineagePerfSample`, the contract implemented by this source unit.
 */
type LineagePerfSample = { totalMs: number; payloadBytes: number; measuredAt?: string };
/**
 * Defines the type `LineageSafeScope`, the contract implemented by this source unit.
 */
type LineageSafeScope = 'RUN' | 'PIPELINE';
/**
 * Defines the type `LineageSafeDefault`, the contract implemented by this source unit.
 */
type LineageSafeDefault = { scope: LineageSafeScope; targetId: string; mode: LineageFetchMode; depth: number; updatedAt: string; reason?: string; expiresAt?: string };
/**
 * Defines the type `TenantLineageDefaultsField`, the contract implemented by this source unit.
 */
type TenantLineageDefaultsField = 'safeScopePolicy' | 'defaultFetchMode' | 'defaultDepth' | 'maxDepthCap';
/**
 * Defines the type `TenantLineageMergeChoice`, the contract implemented by this source unit.
 */
type TenantLineageMergeChoice = Record<TenantLineageDefaultsField, 'MINE' | 'LATEST'>;
/**
 * Defines the type `TenantLineageDefaultsConflict`, the contract implemented by this source unit.
 */
type TenantLineageDefaultsConflict = {
  pipelineId: string;
  runId: string;
  pending: TenantLineageDefaultsConfig;
  latest: TenantLineageDefaults;
  mergeChoice: TenantLineageMergeChoice;
};
/**
 * Defines the type `TenantDefaultsConflictTelemetry`, the contract implemented by this source unit.
 */
type TenantDefaultsConflictTelemetry = Record<string, { count: number; lastConflictAt?: string }>;
/**
 * Defines the type `TenantDefaultsPollStatus`, the contract implemented by this source unit.
 */
type TenantDefaultsPollStatus = 'IDLE' | 'FRESH' | 'STALE' | 'OFFLINE';

/**
 * Defines the type `TriagePreset`, the contract implemented by this source unit.
 */
type TriagePreset = {
  name: string;
  query: string;
  tag?: string;
  favorite?: boolean;
  useCount?: number;
  lastUsedAt?: string;
};

const TRIAGE_PRESETS_KEY = 'pipelines.triage.presets.v1';
const LINEAGE_SAFE_DEFAULTS_KEY = 'pipelines.lineage.safe-defaults.v1';
const TENANT_DEFAULTS_CONFLICT_TELEMETRY_KEY = 'tenant.lineageDefaults.conflicts.v1';
const LINEAGE_SAFE_DEFAULT_TTL_HOURS = 168;
const DEFAULT_TENANT_LINEAGE_DEFAULTS: TenantLineageDefaults = {
  safeScopePolicy: 'AUTO',
  defaultFetchMode: 'SUMMARY',
  defaultDepth: 20,
  maxDepthCap: 200,
};
const LINEAGE_STATUS_OPTIONS: LineageStatusFilter[] = ['ALL', 'INFLIGHT', 'TERMINAL', 'FAILED', 'RUNNING', 'PENDING', 'SUCCESS', 'CANCELLED'];
const TENANT_LINEAGE_FIELDS: TenantLineageDefaultsField[] = ['safeScopePolicy', 'defaultFetchMode', 'defaultDepth', 'maxDepthCap'];

export default function Pipelines() {
  const now = useNow();
  const { t } = useTranslation();
  const { user, selectedTenantId, tenantContexts } = useAuthStore();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const [pipelines, setPipelines] = useState<Pipeline[]>([]);
  const [runsMap, setRunsMap] = useState<RunMap>({});
  const [detailedRunsMap, setDetailedRunsMap] = useState<RunMap>({});
  const [pipelineSummaries, setPipelineSummaries] = useState<Record<string, PipelineRunSummary>>({});
  const [summaryWindowByPipeline, setSummaryWindowByPipeline] = useState<Record<string, 1 | 24 | 168>>({});
  const [detailFiltersByPipeline, setDetailFiltersByPipeline] = useState<Record<string, PipelineRunDetailFilter>>({});
  const [loading, setLoading] = useState(true);
  const [showCreateModal, setShowCreateModal] = useState(false);
  const [newPipelineName, setNewPipelineName] = useState('');
  const [newPipelineDescription, setNewPipelineDescription] = useState('');
  const [creating, setCreating] = useState(false);
  const [triggeringId, setTriggeringId] = useState<string | null>(null);
  const [cancellingRunId, setCancellingRunId] = useState<string | null>(null);
  const [retryingRunId, setRetryingRunId] = useState<string | null>(null);
  const [refreshingRunId, setRefreshingRunId] = useState<string | null>(null);
  const [lineageByRunId, setLineageByRunId] = useState<Record<string, PipelineRunLineage>>({});
  const [loadingLineageRunId, setLoadingLineageRunId] = useState<string | null>(null);
  const [lineageDepthByRunId, setLineageDepthByRunId] = useState<Record<string, number>>({});
  const [lineageDirectionByRunId, setLineageDirectionByRunId] = useState<Record<string, LineageDirection>>({});
  const [lineageStatusFilterByRunId, setLineageStatusFilterByRunId] = useState<Record<string, LineageStatusFilter>>({});
  const [lineageFetchModeByRunId, setLineageFetchModeByRunId] = useState<Record<string, LineageFetchMode>>({});
  const [lineageSafeScopePolicyByRunId, setLineageSafeScopePolicyByRunId] = useState<Record<string, LineageSafeScopePolicy>>({});
  const [lineagePerfHistoryByRunId, setLineagePerfHistoryByRunId] = useState<Record<string, LineagePerfSample[]>>({});
  const [tenantLineageDefaults, setTenantLineageDefaults] = useState<TenantLineageDefaults>(DEFAULT_TENANT_LINEAGE_DEFAULTS);
  const [tenantLineageDefaultsEtag, setTenantLineageDefaultsEtag] = useState<string | undefined>(undefined);
  const [savingTenantLineageDefaults, setSavingTenantLineageDefaults] = useState(false);
  const [tenantDefaultsConflict, setTenantDefaultsConflict] = useState<TenantLineageDefaultsConflict | null>(null);
  const [tenantDefaultsStaleLatest, setTenantDefaultsStaleLatest] = useState<TenantLineageDefaults | null>(null);
  const [tenantDefaultsDiagnostics, setTenantDefaultsDiagnostics] = useState<TenantLineageDefaultsDiagnostics | null>(null);
  const [loadingTenantDefaultsDiagnostics, setLoadingTenantDefaultsDiagnostics] = useState(false);
  const [resettingTenantDefaultsDiagnostics, setResettingTenantDefaultsDiagnostics] = useState(false);
  const [showTenantDefaultsResetConfirm, setShowTenantDefaultsResetConfirm] = useState(false);
  const [tenantDefaultsResetReason, setTenantDefaultsResetReason] = useState('');
  const [tenantDefaultsPollStatus, setTenantDefaultsPollStatus] = useState<TenantDefaultsPollStatus>('IDLE');
  const [tenantDefaultsPollCheckedAt, setTenantDefaultsPollCheckedAt] = useState<string | null>(null);
  const [tenantDefaultsPollIntervalMs, setTenantDefaultsPollIntervalMs] = useState(30000);
  const [tenantDefaultsPollOfflineFailures, setTenantDefaultsPollOfflineFailures] = useState(0);
  const [tenantDefaultsPollPausedUntil, setTenantDefaultsPollPausedUntil] = useState<number>(0);
  const [checkingTenantDefaultsNow, setCheckingTenantDefaultsNow] = useState(false);
  const [tenantDefaultsPollCooldownUntil, setTenantDefaultsPollCooldownUntil] = useState<number>(0);
  const [showTenantPollDebug, setShowTenantPollDebug] = useState(false);
  const [tenantDefaultsConflictTelemetry, setTenantDefaultsConflictTelemetry] = useState<TenantDefaultsConflictTelemetry>(() => {
    try {
      const raw = localStorage.getItem(TENANT_DEFAULTS_CONFLICT_TELEMETRY_KEY);
      if (!raw) return {};
      const parsed = JSON.parse(raw) as TenantDefaultsConflictTelemetry;
      return parsed && typeof parsed === 'object' ? parsed : {};
    } catch {
      return {};
    }
  });
  const [lineageSafeDefaultsByRunId, setLineageSafeDefaultsByRunId] = useState<Record<string, LineageSafeDefault>>(() => {
    try {
      const raw = localStorage.getItem(LINEAGE_SAFE_DEFAULTS_KEY);
      if (!raw) return {};
      const parsed = JSON.parse(raw) as Record<string, Partial<LineageSafeDefault>>;
      if (!parsed || typeof parsed !== 'object') return {};
      const now = Date.now();
      const filtered = Object.fromEntries(
        Object.entries(parsed).flatMap(([key, value]) => {
          const scope = value?.scope === 'PIPELINE' ? 'PIPELINE' : 'RUN';
          const targetId = value?.targetId || key.replace(/^RUN:/, '').replace(/^PIPELINE:/, '') || key;
          const normalized: LineageSafeDefault = {
            scope,
            targetId,
            mode: value?.mode === 'DETAILS' ? 'DETAILS' : 'SUMMARY',
            depth: typeof value?.depth === 'number' ? value.depth : 20,
            updatedAt: value?.updatedAt || new Date().toISOString(),
            reason: value?.reason,
            expiresAt: value?.expiresAt,
          };
          if (!value?.expiresAt) return [[`${normalized.scope}:${normalized.targetId}`, normalized]];
          const expiresAtMs = Date.parse(value.expiresAt);
          if (!Number.isFinite(expiresAtMs) || expiresAtMs <= now) return [];
          return [[`${normalized.scope}:${normalized.targetId}`, normalized]];
        })
      ) as Record<string, LineageSafeDefault>;
      return filtered;
    } catch {
      return {};
    }
  });
  const [deletingId, setDeletingId] = useState<string | null>(null);
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);
  const [expandedPipelineId, setExpandedPipelineId] = useState<string | null>(null);
  const [selectedRunIdByPipeline, setSelectedRunIdByPipeline] = useState<Record<string, string>>({});
  /**
   * Initializes, connects, or acquires the named runtime resource.
   */
  const initialHealth = (() => {
    const raw = (searchParams.get('health') || '').toUpperCase();
    return (['ALL', 'PROBLEMATIC', 'RUNNING', 'FAILED', 'HEALTHY'] as const).includes(raw as HealthFilter)
      ? (raw as HealthFilter)
      : 'ALL';
  })();
  /**
   * Initializes, connects, or acquires the named runtime resource.
   */
  const initialSinceHours = (() => {
    const raw = Number(searchParams.get('sinceHours'));
    return raw === 1 || raw === 24 || raw === 168 ? (raw as 1 | 24 | 168) : null;
  })();
  const [healthFilter, setHealthFilter] = useState<HealthFilter>(initialHealth);
  const [sinceHoursFilter, setSinceHoursFilter] = useState<SinceHoursFilter>(initialSinceHours);
  const [sortMode, setSortMode] = useState<SortMode>('RECENT_RUN');
  /**
   * Initializes, connects, or acquires the named runtime resource.
   */
  const initialBucketSort = (() => {
    const raw = (searchParams.get('bucketSort') || '').toUpperCase();
    return raw === 'FAILED_FIRST' ? 'FAILED_FIRST' : 'NEWEST';
  })();
  /**
   * Initializes, connects, or acquires the named runtime resource.
   */
  const initialBucketStatus = (() => {
    const raw = (searchParams.get('bucketStatus') || '').toUpperCase();
    return (['ALL', 'RUNNING', 'PENDING', 'SUCCESS', 'FAILED', 'CANCELLED'] as const).includes(raw as BucketRunStatusFilter)
      ? (raw as BucketRunStatusFilter)
      : 'ALL';
  })();
  const [bucketSortMode, setBucketSortMode] = useState<BucketSortMode>(initialBucketSort);
  const [bucketStatusFilter, setBucketStatusFilter] = useState<BucketRunStatusFilter>(initialBucketStatus);
  const [bucketPipelineQuery, setBucketPipelineQuery] = useState(searchParams.get('bucketQ') || '');
  const [bucketPipelineIdFilter, setBucketPipelineIdFilter] = useState<string | null>(searchParams.get('bucketPipelineId'));
  const bucketQueryInputRef = useRef<HTMLInputElement | null>(null);
  const triagePresetNameInputRef = useRef<HTMLInputElement | null>(null);
  const [triagePresets, setTriagePresets] = useState<TriagePreset[]>([]);
  const [triagePresetName, setTriagePresetName] = useState('');
  const [triagePresetTag, setTriagePresetTag] = useState('');
  const [triagePresetTagFilter, setTriagePresetTagFilter] = useState('ALL');
  const [triagePresetSortMode, setTriagePresetSortMode] = useState<'MANUAL' | 'RECENT_USED' | 'MOST_USED'>('MANUAL');
  const [editingPresetName, setEditingPresetName] = useState<string | null>(null);
  const [editingPresetNextName, setEditingPresetNextName] = useState('');
  const [confirmPresetActions, setConfirmPresetActions] = useState(() => localStorage.getItem('pipelines.presets.confirm') !== 'false');
  const [pendingPresetAction, setPendingPresetAction] = useState<null | { type: 'delete' | 'resetOne' | 'resetAll'; name?: string }>(null);
  const importPresetInputRef = useRef<HTMLInputElement | null>(null);
  const handledFocusRef = useRef<string | null>(null);
  const handledLineageFocusRef = useRef<string | null>(null);
  const [showShortcutHints, setShowShortcutHints] = useState(() => {
    const stored = localStorage.getItem('pipelines.bucket.shortcuts.hidden');
    return stored !== 'true';
  });
  const [toast, setToast] = useState<{ message: string; type: 'success' | 'error' } | null>(null);
  const [error, setError] = useState('');
  const [bucketRuns, setBucketRuns] = useState<TenantPipelineRun[]>([]);
  const [loadingBucketRuns, setLoadingBucketRuns] = useState(false);
  const [autoRefreshBucket, setAutoRefreshBucket] = useState(false);
  const [bucketLastRefreshedAt, setBucketLastRefreshedAt] = useState<string | null>(null);
  const [refreshNowTick, setRefreshNowTick] = useState(() => Date.now());

  const bucketStartParam = searchParams.get('bucketStart');
  const focusPipelineIdParam = searchParams.get('focusPipelineId');
  const focusRunIdParam = searchParams.get('focusRunId');
  const lineageRunIdParam = searchParams.get('lineageRunId');
  const lineageDepthRaw = Number(searchParams.get('lineageDepth') || '');
  const lineageDepthParam = Number.isFinite(lineageDepthRaw) && lineageDepthRaw > 0 ? Math.min(200, Math.max(1, Math.floor(lineageDepthRaw))) : null;
  const lineageDirectionRaw = (searchParams.get('lineageDirection') || '').toLowerCase();
  const lineageDirectionParam: LineageDirection | null = (['both', 'ancestors', 'descendants'] as const).includes(lineageDirectionRaw as LineageDirection)
    ? (lineageDirectionRaw as LineageDirection)
    : null;
  const lineageStatusRaw = (searchParams.get('lineageStatus') || '').toUpperCase();
  const lineageStatusParam: LineageStatusFilter | null = (['ALL', 'INFLIGHT', 'TERMINAL', 'FAILED', 'RUNNING', 'PENDING', 'SUCCESS', 'CANCELLED'] as const).includes(lineageStatusRaw as LineageStatusFilter)
    ? (lineageStatusRaw as LineageStatusFilter)
    : null;
  const lineageModeRaw = (searchParams.get('lineageMode') || '').toUpperCase();
  const lineageModeParam: LineageFetchMode | null = (['SUMMARY', 'DETAILS'] as const).includes(lineageModeRaw as LineageFetchMode)
    ? (lineageModeRaw as LineageFetchMode)
    : null;
  const lineageSafeScopePolicyRaw = (searchParams.get('lineageSafeScopePolicy') || '').toUpperCase();
  const lineageSafeScopePolicyParam: LineageSafeScopePolicy | null = (['AUTO', 'RUN', 'PIPELINE'] as const).includes(lineageSafeScopePolicyRaw as LineageSafeScopePolicy)
    ? (lineageSafeScopePolicyRaw as LineageSafeScopePolicy)
    : null;
  const bucketSecondsParam = Number(searchParams.get('bucketSeconds') || '');
  const bucketStart = bucketStartParam ? new Date(bucketStartParam) : null;
  const bucketSeconds = Number.isFinite(bucketSecondsParam) && bucketSecondsParam > 0 ? bucketSecondsParam : null;
  const bucketEnd = bucketStart && bucketSeconds ? new Date(bucketStart.getTime() + bucketSeconds * 1000) : null;

  const tenantId = selectedTenantId || user?.tenantId || tenantContexts[0]?.tenantId;
  const abilities = user?.abilities || [];
  /**
   * Evaluates the named capability or state predicate.
   */
  const hasAbility = (ability: string) => Boolean(user?.superadmin || abilities.includes('*') || abilities.includes(ability));
  const canReadPipelines = hasAbility('pipeline:read') || hasAbility('pipeline:write') || hasAbility('pipeline:execute') || hasAbility('tenant:manage');
  const canWritePipelines = hasAbility('pipeline:write') || hasAbility('tenant:manage');
  const canExecutePipelines = hasAbility('pipeline:execute') || canWritePipelines;
  const canManageTenantSettings = hasAbility('tenant:manage');

  /**
   * Implements `showToast` for this source unit.
   */
  const showToast = (message: string, type: 'success' | 'error') => {
    setToast({ message, type });
    setTimeout(() => setToast(null), 3500);
  };

  /**
   * Implements `trackTenantDefaultsConflict` for this source unit.
   */
  const trackTenantDefaultsConflict = (tid: string) => {
    setTenantDefaultsConflictTelemetry((prev) => {
      const current = prev[tid] ?? { count: 0 };
      return {
        ...prev,
        [tid]: {
          count: current.count + 1,
          lastConflictAt: new Date().toISOString(),
        },
      };
    });
  };

  /**
   * Implements `clearTenantDefaultsConflictTelemetry` for this source unit.
   */
  const clearTenantDefaultsConflictTelemetry = (tid: string) => {
    setTenantDefaultsConflictTelemetry((prev) => {
      const next = { ...prev };
      delete next[tid];
      return next;
    });
  };

  /**
   * Implements `refreshTenantDefaultsDiagnostics` for this source unit.
   */
  const refreshTenantDefaultsDiagnostics = async (tid: string) => {
    setLoadingTenantDefaultsDiagnostics(true);
    try {
      const diagnostics = await api.getTenantLineageDefaultsDiagnostics(tid);
      setTenantDefaultsDiagnostics(diagnostics);
    } catch {
      setTenantDefaultsDiagnostics(null);
    } finally {
      setLoadingTenantDefaultsDiagnostics(false);
    }
  };

  /**
   * Implements `resetTenantDefaultsDiagnostics` for this source unit.
   */
  const resetTenantDefaultsDiagnostics = async (tid: string) => {
    if (resettingTenantDefaultsDiagnostics) return;
    setResettingTenantDefaultsDiagnostics(true);
    setShowTenantDefaultsResetConfirm(false);
    try {
      const reason = tenantDefaultsResetReason.trim() || undefined;
      const diagnostics = await api.resetTenantLineageDefaultsDiagnostics(tid, reason);
      setTenantDefaultsDiagnostics(diagnostics);
      setTenantDefaultsResetReason('');
      showToast(t('pipelines.tenantDiagnosticsReset'), 'success');
    } catch {
      showToast(t('pipelines.failedResetTenantDiagnostics'), 'error');
    } finally {
      setResettingTenantDefaultsDiagnostics(false);
    }
  };

  /**
   * Implements `copyTenantDefaultsDiagnostics` for this source unit.
   */
  const copyTenantDefaultsDiagnostics = async (pipelineId: string, runId: string) => {
    if (!tenantId) return;
    const telemetry = tenantDefaultsConflictTelemetry[tenantId];
    const payload = {
      tenantId,
      pipelineId,
      runId,
      pollStatus: tenantDefaultsPollStatus,
      pollCheckedAt: tenantDefaultsPollCheckedAt,
      pollIntervalMs: tenantDefaultsPollIntervalMs,
      pollOfflineFailures: tenantDefaultsPollOfflineFailures,
      pollPausedUntil: tenantDefaultsPollPausedUntil > Date.now() ? new Date(tenantDefaultsPollPausedUntil).toISOString() : null,
      checkCooldownSeconds: tenantDefaultsPollCooldownUntil > Date.now() ? Math.ceil((tenantDefaultsPollCooldownUntil - Date.now()) / 1000) : 0,
      defaultsVersion: tenantLineageDefaults.version,
      defaultsEtag: tenantLineageDefaultsEtag,
      staleLatestVersion: tenantDefaultsStaleLatest?.version,
      conflictCount: telemetry?.count ?? 0,
      lastConflictAt: telemetry?.lastConflictAt,
      backendRead200: tenantDefaultsDiagnostics?.get200Count,
      backendRead304: tenantDefaultsDiagnostics?.get304Count,
      backendPatchSuccess: tenantDefaultsDiagnostics?.patchSuccessCount,
      backendPatchConflict: tenantDefaultsDiagnostics?.patchConflictCount,
      backendResetCount: tenantDefaultsDiagnostics?.resetCount,
      backendLastResetAt: tenantDefaultsDiagnostics?.lastResetAt,
      backendWindow1h: tenantDefaultsDiagnostics?.windows?.h1,
      backendWindow24h: tenantDefaultsDiagnostics?.windows?.h24,
      backendAdvisory: tenantDefaultsDiagnostics?.advisory,
      generatedAt: new Date().toISOString(),
    };
    try {
      await navigator.clipboard.writeText(JSON.stringify(payload, null, 2));
      showToast(t('pipelines.tenantDefaultsCopied'), 'success');
    } catch {
      showToast(t('pipelines.failedCopyDiagnostics'), 'error');
    }
  };

  const buildTenantDefaultsConflict = (
    pipelineId: string,
    runId: string,
    pending: TenantLineageDefaultsConfig,
    latest: TenantLineageDefaults
  ): TenantLineageDefaultsConflict => {
    const mergeChoice = TENANT_LINEAGE_FIELDS.reduce((acc, field) => {
      acc[field] = pending[field] === latest[field] ? 'LATEST' : 'MINE';
      return acc;
    }, {} as TenantLineageMergeChoice);
    return { pipelineId, runId, pending, latest, mergeChoice };
  };

  /**
   * Processes the named request, event, or operation.
   */
  const runTenantDefaultsPollCheck = async () => {
    if (!tenantId) return;
    try {
      const latestResponse = await api.getTenantLineageDefaultsIfChanged(tenantId, tenantLineageDefaultsEtag);
      if (!latestResponse.notModified && latestResponse.data) {
        setTenantLineageDefaultsEtag(latestResponse.etag);
        const latest = latestResponse.data;
        if (latest.version && tenantLineageDefaults.version && latest.version !== tenantLineageDefaults.version) {
          setTenantDefaultsStaleLatest(latest);
          setTenantDefaultsPollStatus('STALE');
        } else {
          setTenantDefaultsStaleLatest(null);
          setTenantDefaultsPollStatus('FRESH');
        }
      } else if (latestResponse.notModified) {
        setTenantDefaultsPollStatus((prev) => (prev === 'STALE' ? 'STALE' : 'FRESH'));
      }
      setTenantDefaultsPollOfflineFailures(0);
      setTenantDefaultsPollPausedUntil(0);
      setTenantDefaultsPollIntervalMs(tenantDefaultsStaleLatest ? 15000 : 45000);
      setTenantDefaultsPollCheckedAt(new Date().toISOString());
    } catch {
      setTenantDefaultsPollStatus('OFFLINE');
      setTenantDefaultsPollOfflineFailures((prev) => {
        const next = prev + 1;
        const nextInterval = Math.min(120000, 15000 * Math.pow(2, Math.max(0, next - 1)));
        setTenantDefaultsPollIntervalMs(nextInterval);
        if (next >= 3) {
          setTenantDefaultsPollPausedUntil(Date.now() + 60000);
        }
        return next;
      });
      setTenantDefaultsPollCheckedAt(new Date().toISOString());
    }
  };

  /**
   * Implements `formatApproxBytes` for this source unit.
   */
  const formatApproxBytes = (bytes?: number) => {
    if (!bytes || bytes <= 0) return '0 B';
    if (bytes < 1024) return `${bytes} B`;
    const kb = bytes / 1024;
    if (kb < 1024) return `${kb.toFixed(kb >= 100 ? 0 : 1)} KB`;
    const mb = kb / 1024;
    return `${mb.toFixed(mb >= 100 ? 0 : 1)} MB`;
  };

  /**
   * Implements `median` for this source unit.
   */
  const median = (values: number[]) => {
    if (values.length === 0) return 0;
    const sorted = [...values].sort((a, b) => a - b);
    const mid = Math.floor(sorted.length / 2);
    return sorted.length % 2 === 0 ? (sorted[mid - 1] + sorted[mid]) / 2 : sorted[mid];
  };

  /**
   * Creates or persists the requested state.
   */
  const addHoursIso = (baseIso: string, hours: number) => {
    const baseMs = Date.parse(baseIso);
    const safeBase = Number.isFinite(baseMs) ? baseMs : now;
    return new Date(safeBase + hours * 60 * 60 * 1000).toISOString();
  };

  /**
   * Evaluates the named capability or state predicate.
   */
  const isSafeDefaultExpired = (safe?: LineageSafeDefault) => {
    if (!safe?.expiresAt) return false;
    const expiresAtMs = Date.parse(safe.expiresAt);
    return Number.isFinite(expiresAtMs) ? expiresAtMs <= now : false;
  };

  /**
   * Implements `safeDefaultKey` for this source unit.
   */
  const safeDefaultKey = (scope: LineageSafeScope, targetId: string) => `${scope}:${targetId}`;

  /**
   * Retrieves or enumerates the requested state.
   */
  const getActiveSafeDefault = (pipelineId: string, runId: string) => {
    const runScoped = lineageSafeDefaultsByRunId[safeDefaultKey('RUN', runId)];
    if (runScoped && !isSafeDefaultExpired(runScoped)) return runScoped;
    const pipelineScoped = lineageSafeDefaultsByRunId[safeDefaultKey('PIPELINE', pipelineId)];
    if (pipelineScoped && !isSafeDefaultExpired(pipelineScoped)) return pipelineScoped;
    return undefined;
  };

  /**
   * Creates or persists the requested state.
   */
  const persistTriagePresets = (presets: TriagePreset[]) => {
    localStorage.setItem(TRIAGE_PRESETS_KEY, JSON.stringify(presets));
    setTriagePresets(presets);
  };

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    localStorage.setItem(LINEAGE_SAFE_DEFAULTS_KEY, JSON.stringify(lineageSafeDefaultsByRunId));
  }, [lineageSafeDefaultsByRunId]);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    localStorage.setItem(TENANT_DEFAULTS_CONFLICT_TELEMETRY_KEY, JSON.stringify(tenantDefaultsConflictTelemetry));
  }, [tenantDefaultsConflictTelemetry]);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    /**
     * Retrieves or enumerates the requested state.
     */
    const loadTenantLineageDefaults = async () => {
      if (!tenantId || !canReadPipelines) {
        setTenantLineageDefaults(DEFAULT_TENANT_LINEAGE_DEFAULTS);
        setTenantDefaultsDiagnostics(null);
        setTenantLineageDefaultsEtag(undefined);
        setTenantDefaultsPollStatus('IDLE');
        setTenantDefaultsPollCheckedAt(null);
        setTenantDefaultsPollIntervalMs(30000);
        setTenantDefaultsPollOfflineFailures(0);
        setTenantDefaultsPollPausedUntil(0);
        setTenantDefaultsStaleLatest(null);
        return;
      }
      try {
        const response = await api.getTenantLineageDefaultsIfChanged(tenantId);
        if (!response.notModified && response.data) {
          const defaults = response.data;
          setTenantLineageDefaults({
            ...defaults,
            safeScopePolicy: defaults.safeScopePolicy ?? 'AUTO',
            defaultFetchMode: defaults.defaultFetchMode ?? 'SUMMARY',
            defaultDepth: defaults.defaultDepth ?? 20,
            maxDepthCap: defaults.maxDepthCap ?? 200,
          });
          setTenantLineageDefaultsEtag(response.etag);
        }
        await refreshTenantDefaultsDiagnostics(tenantId);
        setTenantDefaultsPollStatus('FRESH');
        setTenantDefaultsPollCheckedAt(new Date().toISOString());
        setTenantDefaultsPollIntervalMs(45000);
        setTenantDefaultsPollOfflineFailures(0);
        setTenantDefaultsPollPausedUntil(0);
        setTenantDefaultsStaleLatest(null);
      } catch {
        setTenantLineageDefaults(DEFAULT_TENANT_LINEAGE_DEFAULTS);
        setTenantDefaultsDiagnostics(null);
        setTenantLineageDefaultsEtag(undefined);
        setTenantDefaultsPollStatus('OFFLINE');
        setTenantDefaultsPollCheckedAt(new Date().toISOString());
        setTenantDefaultsPollIntervalMs(30000);
        setTenantDefaultsPollOfflineFailures(1);
        setTenantDefaultsPollPausedUntil(0);
        setTenantDefaultsStaleLatest(null);
      }
    };
    void loadTenantLineageDefaults();
  }, [tenantId, canReadPipelines]);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    setTenantDefaultsConflict(null);
    setTenantDefaultsDiagnostics(null);
    setTenantLineageDefaultsEtag(undefined);
    setTenantDefaultsPollStatus('IDLE');
    setTenantDefaultsPollCheckedAt(null);
    setTenantDefaultsPollIntervalMs(30000);
    setTenantDefaultsPollOfflineFailures(0);
    setTenantDefaultsPollPausedUntil(0);
  }, [tenantId]);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    if (!tenantId || !canManageTenantSettings) return;
    const now = Date.now();
    const delay = tenantDefaultsPollPausedUntil > now
      ? Math.max(1000, tenantDefaultsPollPausedUntil - now)
      : tenantDefaultsPollIntervalMs;
    const timer = window.setTimeout(() => {
      void runTenantDefaultsPollCheck();
    }, delay);
    return () => window.clearTimeout(timer);
  }, [
    tenantId,
    canManageTenantSettings,
    tenantLineageDefaults.version,
    tenantLineageDefaultsEtag,
    tenantDefaultsPollIntervalMs,
    tenantDefaultsPollPausedUntil,
    tenantDefaultsPollCheckedAt,
  ]);

  /**
   * Implements `checkTenantDefaultsNow` for this source unit.
   */
  const checkTenantDefaultsNow = async () => {
    if (!tenantId || checkingTenantDefaultsNow) return;
    if (Date.now() < tenantDefaultsPollCooldownUntil) return;
    setCheckingTenantDefaultsNow(true);
    setTenantDefaultsPollCooldownUntil(Date.now() + 5000);
    await runTenantDefaultsPollCheck();
    setCheckingTenantDefaultsNow(false);
  };

  /**
   * Implements `refreshBucketRuns` for this source unit.
   */
  const refreshBucketRuns = async (tid: string, fromDate: Date, toDate: Date, silent = false) => {
    if (!silent) setLoadingBucketRuns(true);
    try {
      const runs = await api.getTenantPipelineRuns(tid, {
        from: fromDate.toISOString(),
        to: toDate.toISOString(),
        limit: 40,
        runStatus: bucketStatusFilter === 'ALL' ? undefined : bucketStatusFilter,
        pipelineId: bucketPipelineIdFilter || undefined,
      });
      setBucketRuns(runs);
      setBucketLastRefreshedAt(new Date().toISOString());
    } catch {
      if (!silent) setBucketRuns([]);
    } finally {
      if (!silent) setLoadingBucketRuns(false);
    }
  };

  /**
   * Retrieves or enumerates the requested state.
   */
  const loadPipelines = async (tid: string, filter: HealthFilter = healthFilter) => {
    const data = await api.getPipelines(tid, {
      includeRunSummary: true,
      runHealth: filter,
      latestSinceHours: sinceHoursFilter ?? undefined,
      latestFrom: bucketStart ? bucketStart.toISOString() : undefined,
      latestTo: bucketEnd ? bucketEnd.toISOString() : undefined,
    });
    setPipelines(data);
    return data;
  };

  /**
   * Retrieves or enumerates the requested state.
   */
  const loadPipelineSummary = async (pipelineId: string, sinceHours?: 1 | 24 | 168) => {
    const window = sinceHours ?? summaryWindowByPipeline[pipelineId] ?? 24;
    const summary = await api.getPipelineRunSummaryByPipeline(pipelineId, window);
    setPipelineSummaries((prev) => ({ ...prev, [pipelineId]: summary }));
    setSummaryWindowByPipeline((prev) => ({ ...prev, [pipelineId]: window }));
  };

  /**
   * Retrieves or enumerates the requested state.
   */
  const loadDetailedPipelineRuns = async (pipelineId: string, filter?: PipelineRunDetailFilter) => {
    const runs = await api.getPipelineRuns(pipelineId, {
      limit: 24,
      includeDetails: true,
      startedFrom: filter?.startedFrom,
      startedTo: filter?.startedTo,
      runStatus: filter?.runStatus,
    });
    setDetailedRunsMap((prev) => ({ ...prev, [pipelineId]: runs }));
  };

  /**
   * Implements `bucketRangeForSummary` for this source unit.
   */
  const bucketRangeForSummary = (summary: PipelineRunSummary, index: number) => {
    const bucket = summary.trendBuckets[index];
    const start = new Date(bucket.bucketStart);
    const end = new Date(start.getTime() + summary.bucketSeconds * 1000);
    return { start, end, bucket };
  };

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    /**
     * Implements `fetchAll` for this source unit.
     */
    const fetchAll = async () => {
      if (!tenantId) { setLoading(false); return; }
      if (!canReadPipelines) {
        setPipelines([]);
        setRunsMap({});
        setDetailedRunsMap({});
        setError('');
        setLoading(false);
        return;
      }
      try {
        const data = await loadPipelines(tenantId, healthFilter);
        // Fetch latest 3 runs for each pipeline concurrently
        const runsEntries = await Promise.all(
          data.map(async (p) => {
            try {
              const runs = await api.getPipelineRuns(p.id, { limit: 3, includeDetails: false });
              return [p.id, runs] as [string, PipelineRun[]];
            } catch {
              return [p.id, []] as [string, PipelineRun[]];
            }
          })
        );
        setRunsMap(Object.fromEntries(runsEntries));

        if (bucketStart && bucketEnd) {
          await refreshBucketRuns(tenantId, bucketStart, bucketEnd);
        } else {
          setBucketRuns([]);
          setBucketLastRefreshedAt(null);
        }

        setError('');
      } catch (e) {
        console.error('Error fetching pipelines:', e);
        setError(t('pipelines.failedLoadPipelines'));
      } finally {
        setLoading(false);
      }
    };
    fetchAll();
  }, [tenantId, canReadPipelines, healthFilter, sinceHoursFilter, bucketStartParam, bucketSeconds, bucketStatusFilter, bucketPipelineIdFilter, t]);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    if (!focusPipelineIdParam || !canReadPipelines) return;
    const signature = `${focusPipelineIdParam}:${focusRunIdParam || ''}`;
    if (handledFocusRef.current === signature) return;
    const pipelineExists = pipelines.some((pipeline) => pipeline.id === focusPipelineIdParam);
    if (!pipelineExists) return;

    handledFocusRef.current = signature;
    /**
     * Implements `applyFocus` for this source unit.
     */
    const applyFocus = async () => {
      setExpandedPipelineId(focusPipelineIdParam);
      try {
        await loadDetailedPipelineRuns(focusPipelineIdParam);
      } catch {
        // keep current runs rendering
      }
      try {
        await loadPipelineSummary(focusPipelineIdParam);
      } catch {
        // summary is optional for deep-link focus
      }

      const fallbackRunId = runsMap[focusPipelineIdParam]?.[0]?.id;
      const runIdToSelect = focusRunIdParam || fallbackRunId;
      if (runIdToSelect) {
        setSelectedRunIdByPipeline((prev) => ({ ...prev, [focusPipelineIdParam]: runIdToSelect }));
      }
    };

    void applyFocus();
  }, [focusPipelineIdParam, focusRunIdParam, canReadPipelines, pipelines, runsMap]);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    try {
      const parsed = JSON.parse(localStorage.getItem(TRIAGE_PRESETS_KEY) || '[]') as TriagePreset[];
      setTriagePresets(Array.isArray(parsed) ? parsed : []);
    } catch {
      setTriagePresets([]);
    }
  }, []);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    if (!autoRefreshBucket || !tenantId || !bucketStart || !bucketEnd) return;

    const intervalId = window.setInterval(async () => {
      if (document.hidden) return;
      try {
        await refreshBucketRuns(tenantId, bucketStart, bucketEnd, true);
      } catch {
        // keep last rendered bucket data
      }
    }, 10000);

    return () => window.clearInterval(intervalId);
  }, [autoRefreshBucket, tenantId, bucketStartParam, bucketSeconds, bucketStatusFilter, bucketPipelineIdFilter]);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    if (!bucketStart || !bucketEnd || !bucketLastRefreshedAt) return;

    const intervalId = window.setInterval(() => {
      if (document.hidden) return;
      setRefreshNowTick(Date.now());
    }, 1000);

    return () => window.clearInterval(intervalId);
  }, [bucketStartParam, bucketSeconds, bucketLastRefreshedAt]);

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    if (!tenantId || pipelines.length === 0) return;

    const hasActiveRuns = Object.values(runsMap).some((runs) =>
      runs.some((run) => run.status === 'RUNNING' || run.status === 'PENDING')
    );
    if (!hasActiveRuns) return;

    const intervalId = window.setInterval(async () => {
      const entries = await Promise.all(
        pipelines.map(async (p) => {
          try {
            const runs = await api.getPipelineRuns(p.id, { limit: 3, includeDetails: false });
            return [p.id, runs] as [string, PipelineRun[]];
          } catch {
            return [p.id, runsMap[p.id] ?? []] as [string, PipelineRun[]];
          }
        })
      );
      setRunsMap(Object.fromEntries(entries));
    }, 8000);

    return () => window.clearInterval(intervalId);
  }, [tenantId, pipelines, runsMap]);

  /**
   * Processes the named request, event, or operation.
   */
  const handleCreatePipeline = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!tenantId || !newPipelineName || !canWritePipelines) return;
    setCreating(true);
    try {
      const newPipeline = await api.createPipeline(tenantId, newPipelineName, { description: newPipelineDescription });
      setShowCreateModal(false);
      setNewPipelineName('');
      setNewPipelineDescription('');
      navigate(`/pipelines/${newPipeline.id}`);
    } catch {
      showToast(t('pipelines.failedCreatePipeline'), 'error');
    } finally {
      setCreating(false);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleRunPipeline = async (pipelineId: string, e: React.MouseEvent) => {
    e.preventDefault();
    e.stopPropagation();
    if (!canExecutePipelines) {
      showToast(t('pipelines.permissionRunPipeline'), 'error');
      return;
    }
    setTriggeringId(pipelineId);
    try {
      await api.triggerPipeline(pipelineId);
      showToast(t('pipelines.pipelineTriggered'), 'success');
      // Refresh runs for this pipeline
      const runs = await api.getPipelineRuns(pipelineId, { limit: 3, includeDetails: false });
      setRunsMap((prev) => ({ ...prev, [pipelineId]: runs }));
      if (expandedPipelineId === pipelineId) {
        await loadDetailedPipelineRuns(pipelineId, detailFiltersByPipeline[pipelineId]);
        try {
          await loadPipelineSummary(pipelineId);
        } catch {
          // keep run details available even if summary refresh fails
        }
      }
    } catch {
      showToast(t('pipelines.failedTriggerPipeline'), 'error');
    } finally {
      setTriggeringId(null);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleDeletePipeline = async (pipelineId: string, e: React.MouseEvent) => {
    e.preventDefault();
    e.stopPropagation();
    if (!canWritePipelines) {
      showToast(t('pipelines.permissionDeletePipeline'), 'error');
      return;
    }
    setDeletingId(pipelineId);
    try {
      await api.deletePipeline(pipelineId);
      if (tenantId) await loadPipelines(tenantId, healthFilter);
      setRunsMap((prev) => { const next = { ...prev }; delete next[pipelineId]; return next; });
      setDetailedRunsMap((prev) => { const next = { ...prev }; delete next[pipelineId]; return next; });
      setPipelineSummaries((prev) => { const next = { ...prev }; delete next[pipelineId]; return next; });
      setSummaryWindowByPipeline((prev) => { const next = { ...prev }; delete next[pipelineId]; return next; });
      setDetailFiltersByPipeline((prev) => { const next = { ...prev }; delete next[pipelineId]; return next; });
      setConfirmDeleteId(null);
      showToast(t('pipelines.pipelineDeleted'), 'success');
    } catch {
      showToast(t('pipelines.failedDeletePipeline'), 'error');
    } finally {
      setDeletingId(null);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleCancelRun = async (pipelineId: string, runId: string) => {
    if (!canExecutePipelines) {
      showToast(t('pipelines.permissionCancelRun'), 'error');
      return;
    }
    setCancellingRunId(runId);
    try {
      await api.cancelPipelineRun(pipelineId, runId);
      const runs = await api.getPipelineRuns(pipelineId, { limit: 3, includeDetails: false });
      setRunsMap((prev) => ({ ...prev, [pipelineId]: runs }));
      await loadDetailedPipelineRuns(pipelineId, detailFiltersByPipeline[pipelineId]);
      await loadPipelineSummary(pipelineId);
      showToast(t('pipelines.runCancelled'), 'success');
    } catch (caught) {
      const error = caught as ApiError;
      showToast(error?.response?.data?.error || t('pipelines.failedCancelRun'), 'error');
    } finally {
      setCancellingRunId(null);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleRetryRun = async (pipelineId: string, runId: string) => {
    if (!canExecutePipelines) {
      showToast(t('pipelines.permissionRetryRun'), 'error');
      return;
    }
    setRetryingRunId(runId);
    try {
      await api.retryPipelineRun(pipelineId, runId);
      const runs = await api.getPipelineRuns(pipelineId, { limit: 3, includeDetails: false });
      setRunsMap((prev) => ({ ...prev, [pipelineId]: runs }));
      await loadDetailedPipelineRuns(pipelineId, detailFiltersByPipeline[pipelineId]);
      await loadPipelineSummary(pipelineId);
      showToast(t('pipelines.runRetried'), 'success');
    } catch (caught) {
      const error = caught as ApiError;
      showToast(error?.response?.data?.error || t('pipelines.failedRetryRun'), 'error');
    } finally {
      setRetryingRunId(null);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleRefreshRun = async (pipelineId: string, runId: string) => {
    if (!canReadPipelines) {
      showToast(t('pipelines.permissionRefreshRuns'), 'error');
      return;
    }
    setRefreshingRunId(runId);
    try {
      const run = await api.getPipelineRun(pipelineId, runId, true);
      setDetailedRunsMap((prev) => {
        const existing = prev[pipelineId] ?? [];
        const without = existing.filter((item) => item.id !== run.id);
        return { ...prev, [pipelineId]: [run, ...without] };
      });
      showToast(t('pipelines.runDetailsRefreshed'), 'success');
    } catch {
      showToast(t('pipelines.failedRefreshRun'), 'error');
    } finally {
      setRefreshingRunId(null);
    }
  };

  const handleLoadRunLineage = async (
    pipelineId: string,
    runId: string,
    maxDepth?: number,
    direction?: LineageDirection,
    statusFilter?: LineageStatusFilter,
    fetchMode?: LineageFetchMode,
    safeScopePolicy?: LineageSafeScopePolicy
  ) => {
    if (!canReadPipelines) {
      showToast(t('pipelines.permissionInspectLineage'), 'error');
      return;
    }
    setLoadingLineageRunId(runId);
    try {
      const runSafeKey = safeDefaultKey('RUN', runId);
      const pipelineSafeKey = safeDefaultKey('PIPELINE', pipelineId);
      const runScopedSafe = lineageSafeDefaultsByRunId[runSafeKey];
      const pipelineScopedSafe = lineageSafeDefaultsByRunId[pipelineSafeKey];
      if (isSafeDefaultExpired(runScopedSafe) || isSafeDefaultExpired(pipelineScopedSafe)) {
        setLineageSafeDefaultsByRunId((prev) => {
          const next = { ...prev };
          if (isSafeDefaultExpired(next[runSafeKey])) delete next[runSafeKey];
          if (isSafeDefaultExpired(next[pipelineSafeKey])) delete next[pipelineSafeKey];
          return next;
        });
      }
      const usableSafeDefault = !isSafeDefaultExpired(runScopedSafe)
        ? runScopedSafe
        : !isSafeDefaultExpired(pipelineScopedSafe)
          ? pipelineScopedSafe
          : undefined;
      const tenantDefaultDepth = tenantLineageDefaults.defaultDepth ?? 20;
      const tenantMaxDepthCap = tenantLineageDefaults.maxDepthCap ?? 200;
      const depth = Math.min(
        tenantMaxDepthCap,
        maxDepth ?? lineageDepthByRunId[runId] ?? usableSafeDefault?.depth ?? tenantDefaultDepth
      );
      const requestedDirection = direction ?? lineageDirectionByRunId[runId] ?? 'both';
      const requestedStatus = statusFilter ?? lineageStatusFilterByRunId[runId] ?? 'ALL';
      const requestedFetchMode = fetchMode ?? lineageFetchModeByRunId[runId] ?? usableSafeDefault?.mode ?? tenantLineageDefaults.defaultFetchMode ?? 'SUMMARY';
      const requestedSafeScopePolicy = safeScopePolicy ?? lineageSafeScopePolicyByRunId[runId] ?? tenantLineageDefaults.safeScopePolicy ?? 'AUTO';
      const statusPreset = requestedStatus === 'INFLIGHT'
        ? 'inflight'
        : requestedStatus === 'TERMINAL'
          ? 'terminal'
        : requestedStatus === 'FAILED'
          ? 'failures'
          : requestedStatus === 'ALL'
            ? 'all'
            : undefined;
      const statuses = requestedStatus === 'INFLIGHT' || requestedStatus === 'TERMINAL' || requestedStatus === 'ALL' || requestedStatus === 'FAILED'
        ? undefined
        : [requestedStatus];
      const lineage = await api.getPipelineRunLineage(
        pipelineId,
        runId,
        depth,
        requestedDirection,
        statuses,
        statusPreset,
        requestedFetchMode === 'DETAILS',
        requestedSafeScopePolicy
      );
      setLineageDepthByRunId((prev) => ({ ...prev, [runId]: depth }));
      setLineageDirectionByRunId((prev) => ({ ...prev, [runId]: requestedDirection }));
      setLineageStatusFilterByRunId((prev) => ({ ...prev, [runId]: requestedStatus }));
      setLineageFetchModeByRunId((prev) => ({ ...prev, [runId]: requestedFetchMode }));
      setLineageSafeScopePolicyByRunId((prev) => ({ ...prev, [runId]: requestedSafeScopePolicy }));
      setLineageByRunId((prev) => ({ ...prev, [runId]: lineage }));
      setLineagePerfHistoryByRunId((prev) => {
        const existing = prev[runId] ?? [];
        const nextSample: LineagePerfSample = {
          totalMs: lineage.lineageTotalMs ?? 0,
          payloadBytes: lineage.estimatedPayloadBytes ?? 0,
          measuredAt: lineage.lineageMeasuredAt,
        };
        const next = [...existing, nextSample].slice(-8);
        return { ...prev, [runId]: next };
      });
      if (lineage.recommendedAction && lineage.recommendedAction !== 'NONE') {
        const suggestedMode = lineage.recommendedSafeFetchMode ?? (lineage.recommendedAction === 'SWITCH_TO_SUMMARY' ? 'SUMMARY' : requestedFetchMode);
        const suggestedDepth = lineage.recommendedSafeDepth ?? (lineage.recommendedAction === 'REDUCE_DEPTH' ? Math.max(20, depth - 20) : depth);
        setLineageSafeDefaultsByRunId((prev) => ({
          ...prev,
          [safeDefaultKey((lineage.appliedSafeScope ?? lineage.recommendedSafeScope ?? 'RUN') as LineageSafeScope, (lineage.appliedSafeScope ?? lineage.recommendedSafeScope ?? 'RUN') === 'PIPELINE' ? pipelineId : runId)]: {
            scope: ((lineage.appliedSafeScope ?? lineage.recommendedSafeScope ?? 'RUN') as LineageSafeScope),
            targetId: (lineage.appliedSafeScope ?? lineage.recommendedSafeScope ?? 'RUN') === 'PIPELINE' ? pipelineId : runId,
            mode: suggestedMode,
            depth: suggestedDepth,
            updatedAt: new Date().toISOString(),
            reason: lineage.recommendedSafeReason ?? lineage.recommendedAction,
            expiresAt: addHoursIso(new Date().toISOString(), lineage.recommendedSafeTtlHours ?? LINEAGE_SAFE_DEFAULT_TTL_HOURS),
          },
        }));
      }

      const next = new URLSearchParams(searchParams);
      next.set('focusPipelineId', pipelineId);
      next.set('focusRunId', runId);
      next.set('lineageRunId', runId);
      next.set('lineageDepth', String(depth));
      next.set('lineageDirection', requestedDirection);
      next.set('lineageMode', requestedFetchMode);
      if (requestedSafeScopePolicy === 'AUTO') {
        next.delete('lineageSafeScopePolicy');
      } else {
        next.set('lineageSafeScopePolicy', requestedSafeScopePolicy);
      }
      if (requestedStatus === 'ALL') {
        next.delete('lineageStatus');
      } else {
        next.set('lineageStatus', requestedStatus);
      }
      setSearchParams(next, { replace: true });
    } catch {
      showToast(t('pipelines.failedLoadLineage'), 'error');
    } finally {
      setLoadingLineageRunId(null);
    }
  };

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    if (!canReadPipelines || !focusPipelineIdParam) return;
    const selectedRunId = selectedRunIdByPipeline[focusPipelineIdParam];
    if (!selectedRunId) return;
    const targetRunId = lineageRunIdParam || focusRunIdParam || selectedRunId;
    if (selectedRunId !== targetRunId) return;

    const hasLineageQuery = Boolean(lineageRunIdParam || lineageDepthParam || lineageDirectionParam || lineageStatusParam || lineageModeParam || lineageSafeScopePolicyParam);
    if (!hasLineageQuery) return;

    const requestedDirection = lineageDirectionParam ?? 'both';
    const requestedStatus = lineageStatusParam ?? 'ALL';
    const requestedMode = lineageModeParam ?? 'SUMMARY';
    const requestedSafeScopePolicy = lineageSafeScopePolicyParam ?? 'AUTO';
    const requestedDepth = lineageDepthParam ?? 20;
    const signature = `${focusPipelineIdParam}:${targetRunId}:${requestedDirection}:${requestedStatus}:${requestedMode}:${requestedSafeScopePolicy}:${requestedDepth}`;
    if (handledLineageFocusRef.current === signature) return;
    handledLineageFocusRef.current = signature;

    void handleLoadRunLineage(
      focusPipelineIdParam,
      targetRunId,
      requestedDepth,
      requestedDirection,
      requestedStatus,
      requestedMode,
      requestedSafeScopePolicy
    );
  }, [
    canReadPipelines,
    focusPipelineIdParam,
    focusRunIdParam,
    lineageRunIdParam,
    lineageDepthParam,
    lineageDirectionParam,
    lineageStatusParam,
    lineageModeParam,
    lineageSafeScopePolicyParam,
    selectedRunIdByPipeline,
  ]);

  const runStatusColor: Record<string, string> = {
    SUCCESS: 'bg-green-500',
    FAILED: 'bg-red-500',
    RUNNING: 'bg-yellow-400 animate-pulse',
    PENDING: 'bg-gray-400',
    CANCELLED: 'bg-gray-300',
  };

  /**
   * Implements `graphNodeCount` for this source unit.
   */
  const graphNodeCount = (p: Pipeline) => p.graphDefinition?.nodes?.length ?? 0;

  const getRunMetricNumber = (run: PipelineRun, key: string): number | null => {
    const metrics = run.metrics as Record<string, unknown> | undefined;
    if (!metrics) return null;
    const value = metrics[key];
    if (typeof value === 'number') return value;
    return null;
  };

  const getRunAlertsFired = (run: PipelineRun): number | null => {
    const metrics = run.metrics as Record<string, unknown> | undefined;
    if (!metrics) return null;
    const direct = metrics.alertsFired;
    if (typeof direct === 'number') return direct;
    const result = metrics.result as Record<string, unknown> | undefined;
    if (result && typeof result.alertsFired === 'number') return result.alertsFired;
    return null;
  };

  /**
   * Implements `formatRunTime` for this source unit.
   */
  const formatRunTime = (value?: string) => {
    if (!value) return '-';
    return new Date(value).toLocaleString();
  };

  const getLatestStatus = (pipeline: Pipeline): PipelineRun['status'] | undefined => {
    return runsMap[pipeline.id]?.[0]?.status ?? pipeline.latestRunStatus;
  };

  const getLatestStartedAt = (pipeline: Pipeline): string | undefined => {
    return runsMap[pipeline.id]?.[0]?.startedAt ?? pipeline.latestRunStartedAt;
  };

  /**
   * Evaluates the named capability or state predicate.
   */
  const isProblematic = (status?: PipelineRun['status']) => {
    return status === 'FAILED' || status === 'RUNNING' || status === 'PENDING';
  };

  const displayedPipelines = [...pipelines]
    .filter((pipeline) => {
      const status = getLatestStatus(pipeline);
      if (healthFilter === 'ALL') return true;
      if (healthFilter === 'PROBLEMATIC') return isProblematic(status);
      if (healthFilter === 'RUNNING') return status === 'RUNNING' || status === 'PENDING';
      if (healthFilter === 'FAILED') return status === 'FAILED';
      if (healthFilter === 'HEALTHY') return status === 'SUCCESS';
      return true;
    })
    .sort((a, b) => {
      if (sortMode === 'NAME') return a.name.localeCompare(b.name);
      const aTime = getLatestStartedAt(a) ? new Date(getLatestStartedAt(a) as string).getTime() : 0;
      const bTime = getLatestStartedAt(b) ? new Date(getLatestStartedAt(b) as string).getTime() : 0;
      return bTime - aTime;
    });

  const bucketStatusCounts = bucketRuns.reduce(
    (acc, run) => {
      if (run.status === 'FAILED') acc.failed += 1;
      if (run.status === 'RUNNING' || run.status === 'PENDING') acc.running += 1;
      if (run.status === 'SUCCESS') acc.success += 1;
      return acc;
    },
    { failed: 0, running: 0, success: 0 }
  );

  const bucketRefreshAgeSeconds = bucketLastRefreshedAt
    ? Math.max(0, Math.floor((refreshNowTick - new Date(bucketLastRefreshedAt).getTime()) / 1000))
    : null;

  const bucketFreshness = bucketRefreshAgeSeconds == null
    ? 'unknown'
    : bucketRefreshAgeSeconds <= 15
      ? 'fresh'
      : bucketRefreshAgeSeconds <= 45
        ? 'aging'
        : 'stale';

  /**
   * Implements `statusPriority` for this source unit.
   */
  const statusPriority = (status: TenantPipelineRun['status']) => {
    if (status === 'FAILED') return 0;
    if (status === 'RUNNING' || status === 'PENDING') return 1;
    if (status === 'SUCCESS') return 2;
    return 3;
  };

  const sortedBucketRuns = [...bucketRuns].sort((a, b) => {
    if (bucketSortMode === 'FAILED_FIRST') {
      const p = statusPriority(a.status) - statusPriority(b.status);
      if (p !== 0) return p;
    }
    const aTime = a.startedAt ? new Date(a.startedAt).getTime() : 0;
    const bTime = b.startedAt ? new Date(b.startedAt).getTime() : 0;
    return bTime - aTime;
  });

  const visibleBucketRuns = sortedBucketRuns.filter((run) => {
    if (!bucketPipelineQuery.trim()) return true;
    return run.pipelineName?.toLowerCase().includes(bucketPipelineQuery.trim().toLowerCase());
  });

  const pinnedPipelineName = bucketPipelineIdFilter
    ? bucketRuns.find((run) => run.pipelineId === bucketPipelineIdFilter)?.pipelineName
    : null;

  /**
   * Implements `applyHealthFilter` for this source unit.
   */
  const applyHealthFilter = (filter: HealthFilter) => {
    setHealthFilter(filter);
    const next = new URLSearchParams(searchParams);
    if (filter === 'ALL') {
      next.delete('health');
    } else {
      next.set('health', filter);
    }
    setSearchParams(next, { replace: true });
  };

  /**
   * Implements `applySinceHoursFilter` for this source unit.
   */
  const applySinceHoursFilter = (hours: SinceHoursFilter) => {
    setSinceHoursFilter(hours);
    const next = new URLSearchParams(searchParams);
    if (hours == null) {
      next.delete('sinceHours');
    } else {
      next.set('sinceHours', String(hours));
    }
    setSearchParams(next, { replace: true });
  };

  /**
   * Implements `clearBucketFilter` for this source unit.
   */
  const clearBucketFilter = () => {
    const next = new URLSearchParams(searchParams);
    next.delete('bucketStart');
    next.delete('bucketSeconds');
    next.delete('bucketSort');
    next.delete('bucketStatus');
    next.delete('bucketQ');
    next.delete('bucketPipelineId');
    setSearchParams(next, { replace: true });
  };

  /**
   * Implements `clearAllTriageFilters` for this source unit.
   */
  const clearAllTriageFilters = () => {
    setHealthFilter('ALL');
    setSinceHoursFilter(null);
    setBucketSortMode('NEWEST');
    setBucketStatusFilter('ALL');
    setBucketPipelineQuery('');
    setBucketPipelineIdFilter(null);

    const next = new URLSearchParams(searchParams);
    next.delete('health');
    next.delete('sinceHours');
    next.delete('bucketStart');
    next.delete('bucketSeconds');
    next.delete('bucketSort');
    next.delete('bucketStatus');
    next.delete('bucketQ');
    next.delete('bucketPipelineId');
    setSearchParams(next, { replace: true });
  };

  /**
   * Implements `copyTriageLink` for this source unit.
   */
  const copyTriageLink = async () => {
    try {
      const url = `${window.location.origin}${window.location.pathname}?${searchParams.toString()}`;
      await navigator.clipboard.writeText(url);
      showToast(t('pipelines.triageLinkCopied'), 'success');
    } catch {
      showToast(t('pipelines.failedCopyTriageLink'), 'error');
    }
  };

  /**
   * Implements `copyLineageLink` for this source unit.
   */
  const copyLineageLink = async (pipelineId: string, runId: string) => {
    try {
      const depth = lineageDepthByRunId[runId] ?? 20;
      const direction = lineageDirectionByRunId[runId] ?? 'both';
      const status = lineageStatusFilterByRunId[runId] ?? 'ALL';
      const mode = lineageFetchModeByRunId[runId] ?? 'SUMMARY';
      const safeScopePolicy = lineageSafeScopePolicyByRunId[runId] ?? 'AUTO';
      const params = new URLSearchParams(searchParams);
      params.set('focusPipelineId', pipelineId);
      params.set('focusRunId', runId);
      params.set('lineageRunId', runId);
      params.set('lineageDepth', String(depth));
      params.set('lineageDirection', direction);
      params.set('lineageMode', mode);
      if (safeScopePolicy === 'AUTO') {
        params.delete('lineageSafeScopePolicy');
      } else {
        params.set('lineageSafeScopePolicy', safeScopePolicy);
      }
      if (status === 'ALL') {
        params.delete('lineageStatus');
      } else {
        params.set('lineageStatus', status);
      }
      const url = `${window.location.origin}${window.location.pathname}?${params.toString()}`;
      await navigator.clipboard.writeText(url);
      showToast(t('pipelines.lineageLinkCopied'), 'success');
    } catch {
      showToast(t('pipelines.failedCopyLineageLink'), 'error');
    }
  };

  /**
   * Implements `resetLineageView` for this source unit.
   */
  const resetLineageView = async (pipelineId: string, runId: string) => {
    const defaultDepth = lineageByRunId[runId]?.defaultDepth ?? 20;
    await handleLoadRunLineage(pipelineId, runId, defaultDepth, 'both', 'ALL', 'SUMMARY', 'AUTO');
  };

  /**
   * Creates or persists the requested state.
   */
  const saveTenantLineageDefaultsFromCurrent = async (pipelineId: string, runId: string) => {
    if (!tenantId) return;
    if (!canManageTenantSettings) {
      showToast(t('pipelines.permissionUpdateTenantDefaults'), 'error');
      return;
    }
    const depth = lineageDepthByRunId[runId] ?? tenantLineageDefaults.defaultDepth ?? 20;
    const mode = lineageFetchModeByRunId[runId] ?? tenantLineageDefaults.defaultFetchMode ?? 'SUMMARY';
    const policy = lineageSafeScopePolicyByRunId[runId] ?? tenantLineageDefaults.safeScopePolicy ?? 'AUTO';
    const maxDepthCap = Math.max(20, Math.min(200, Math.max(depth, tenantLineageDefaults.maxDepthCap ?? 200)));
    const pending: TenantLineageDefaultsConfig = {
      safeScopePolicy: policy,
      defaultFetchMode: mode,
      defaultDepth: depth,
      maxDepthCap,
    };
    setSavingTenantLineageDefaults(true);
    try {
      const updated = await api.updateTenantLineageDefaults(tenantId, pending, tenantLineageDefaults.version);
      setTenantLineageDefaults(updated);
      setTenantLineageDefaultsEtag(undefined);
      setTenantDefaultsStaleLatest(null);
      setTenantDefaultsPollStatus('FRESH');
      setTenantDefaultsPollCheckedAt(new Date().toISOString());
      setTenantDefaultsPollOfflineFailures(0);
      setTenantDefaultsPollPausedUntil(0);
      setTenantDefaultsPollIntervalMs(45000);
      await refreshTenantDefaultsDiagnostics(tenantId);
      showToast(t('pipelines.lineageDefaultsUpdated'), 'success');
      await handleLoadRunLineage(pipelineId, runId, depth, undefined, undefined, mode, policy);
    } catch (caught) {
      const err = caught as ApiError;
      if (err?.response?.status === 409) {
        showToast(t('pipelines.tenantDefaultsChangedElsewhereResolve'), 'error');
        trackTenantDefaultsConflict(tenantId);
        await refreshTenantDefaultsDiagnostics(tenantId);
        setTenantDefaultsPollStatus('STALE');
        setTenantDefaultsPollCheckedAt(new Date().toISOString());
        setTenantDefaultsPollIntervalMs(15000);
        try {
          const latest = await api.getTenantLineageDefaults(tenantId);
          setTenantLineageDefaultsEtag(undefined);
          setTenantDefaultsStaleLatest(latest);
          setTenantDefaultsConflict(buildTenantDefaultsConflict(pipelineId, runId, pending, latest));
        } catch {
          // ignore secondary refresh errors
        }
      } else {
        setTenantDefaultsPollStatus('OFFLINE');
        setTenantDefaultsPollCheckedAt(new Date().toISOString());
        setTenantDefaultsPollOfflineFailures((prev) => prev + 1);
        showToast(t('pipelines.failedToUpdateTenantLineageDefaults'), 'error');
      }
    } finally {
      setSavingTenantLineageDefaults(false);
    }
  };

  /**
   * Implements `resolveTenantDefaultsConflictUseLatest` for this source unit.
   */
  const resolveTenantDefaultsConflictUseLatest = () => {
    if (!tenantDefaultsConflict) return;
    setTenantLineageDefaults(tenantDefaultsConflict.latest);
    setTenantLineageDefaultsEtag(undefined);
    setTenantDefaultsStaleLatest(null);
    setTenantDefaultsPollStatus('FRESH');
    setTenantDefaultsPollCheckedAt(new Date().toISOString());
    setTenantDefaultsPollOfflineFailures(0);
    setTenantDefaultsPollPausedUntil(0);
    setTenantDefaultsPollIntervalMs(45000);
    if (tenantId) {
      void refreshTenantDefaultsDiagnostics(tenantId);
    }
    setTenantDefaultsConflict(null);
    showToast(t('pipelines.loadedLatestTenantDefaults'), 'success');
  };

  /**
   * Implements `resolveTenantDefaultsConflictReapplyMine` for this source unit.
   */
  const resolveTenantDefaultsConflictReapplyMine = async () => {
    if (!tenantId || !tenantDefaultsConflict) return;
    setSavingTenantLineageDefaults(true);
    try {
      const updated = await api.updateTenantLineageDefaults(
        tenantId,
        tenantDefaultsConflict.pending,
        tenantDefaultsConflict.latest.version
      );
      setTenantLineageDefaults(updated);
      setTenantLineageDefaultsEtag(undefined);
      setTenantDefaultsStaleLatest(null);
      setTenantDefaultsPollStatus('FRESH');
      setTenantDefaultsPollCheckedAt(new Date().toISOString());
      setTenantDefaultsPollOfflineFailures(0);
      setTenantDefaultsPollPausedUntil(0);
      setTenantDefaultsPollIntervalMs(45000);
      await refreshTenantDefaultsDiagnostics(tenantId);
      const { pipelineId, runId, pending } = tenantDefaultsConflict;
      setTenantDefaultsConflict(null);
      showToast(t('pipelines.reappliedTenantDefaults'), 'success');
      await handleLoadRunLineage(
        pipelineId,
        runId,
        pending.defaultDepth,
        undefined,
        undefined,
        pending.defaultFetchMode,
        pending.safeScopePolicy
      );
    } catch {
      setTenantDefaultsPollStatus('OFFLINE');
      setTenantDefaultsPollCheckedAt(new Date().toISOString());
      setTenantDefaultsPollOfflineFailures((prev) => prev + 1);
      showToast(t('pipelines.failedToReapplyTenantDefaults'), 'error');
    } finally {
      setSavingTenantLineageDefaults(false);
    }
  };

  /**
   * Implements `resolveTenantDefaultsConflictSaveMerged` for this source unit.
   */
  const resolveTenantDefaultsConflictSaveMerged = async () => {
    if (!tenantId || !tenantDefaultsConflict) return;
    const merged: TenantLineageDefaultsConfig = {
      safeScopePolicy: tenantDefaultsConflict.mergeChoice.safeScopePolicy === 'MINE'
        ? tenantDefaultsConflict.pending.safeScopePolicy
        : tenantDefaultsConflict.latest.safeScopePolicy,
      defaultFetchMode: tenantDefaultsConflict.mergeChoice.defaultFetchMode === 'MINE'
        ? tenantDefaultsConflict.pending.defaultFetchMode
        : tenantDefaultsConflict.latest.defaultFetchMode,
      defaultDepth: tenantDefaultsConflict.mergeChoice.defaultDepth === 'MINE'
        ? tenantDefaultsConflict.pending.defaultDepth
        : tenantDefaultsConflict.latest.defaultDepth,
      maxDepthCap: tenantDefaultsConflict.mergeChoice.maxDepthCap === 'MINE'
        ? tenantDefaultsConflict.pending.maxDepthCap
        : tenantDefaultsConflict.latest.maxDepthCap,
    };
    setSavingTenantLineageDefaults(true);
    try {
      const updated = await api.updateTenantLineageDefaults(
        tenantId,
        merged,
        tenantDefaultsConflict.latest.version
      );
      setTenantLineageDefaults(updated);
      setTenantLineageDefaultsEtag(undefined);
      setTenantDefaultsStaleLatest(null);
      setTenantDefaultsPollStatus('FRESH');
      setTenantDefaultsPollCheckedAt(new Date().toISOString());
      setTenantDefaultsPollOfflineFailures(0);
      setTenantDefaultsPollPausedUntil(0);
      setTenantDefaultsPollIntervalMs(45000);
      await refreshTenantDefaultsDiagnostics(tenantId);
      const { pipelineId, runId } = tenantDefaultsConflict;
      setTenantDefaultsConflict(null);
      showToast(t('pipelines.savedMergedTenantDefaults'), 'success');
      await handleLoadRunLineage(
        pipelineId,
        runId,
        merged.defaultDepth,
        undefined,
        undefined,
        merged.defaultFetchMode,
        merged.safeScopePolicy
      );
    } catch {
      setTenantDefaultsPollStatus('OFFLINE');
      setTenantDefaultsPollCheckedAt(new Date().toISOString());
      setTenantDefaultsPollOfflineFailures((prev) => prev + 1);
      showToast(t('pipelines.failedToSaveMergedTenantDefaults'), 'error');
    } finally {
      setSavingTenantLineageDefaults(false);
    }
  };

  /**
   * Implements `forgetSafeDefault` for this source unit.
   */
  const forgetSafeDefault = (scope: LineageSafeScope, targetId: string) => {
    const key = safeDefaultKey(scope, targetId);
    setLineageSafeDefaultsByRunId((prev) => {
      if (!prev[key]) return prev;
      const next = { ...prev };
      delete next[key];
      return next;
    });
    showToast(t('pipelines.safeDefaultsRemoved', { scope: scope.toLowerCase() }), 'success');
  };

  /**
   * Implements `clearAllSafeDefaults` for this source unit.
   */
  const clearAllSafeDefaults = () => {
    setLineageSafeDefaultsByRunId({});
    showToast(t('pipelines.allLineageSafeDefaultsCleared'), 'success');
  };

  /**
   * Implements `refreshSafeDefaultTtl` for this source unit.
   */
  const refreshSafeDefaultTtl = (scope: LineageSafeScope, targetId: string) => {
    const key = safeDefaultKey(scope, targetId);
    setLineageSafeDefaultsByRunId((prev) => {
      const current = prev[key];
      if (!current) return prev;
      const nowIso = new Date().toISOString();
      const nextExpiry = addHoursIso(nowIso, LINEAGE_SAFE_DEFAULT_TTL_HOURS);
      return {
        ...prev,
        [key]: {
          ...current,
          updatedAt: nowIso,
          expiresAt: nextExpiry,
        },
      };
    });
    showToast(t('pipelines.safeDefaultExpiryRefreshed'), 'success');
  };

  const moveSafeDefaultScope = (
    fromScope: LineageSafeScope,
    fromTargetId: string,
    toScope: LineageSafeScope,
    toTargetId: string
  ) => {
    const fromKey = safeDefaultKey(fromScope, fromTargetId);
    const toKey = safeDefaultKey(toScope, toTargetId);
    setLineageSafeDefaultsByRunId((prev) => {
      const current = prev[fromKey];
      if (!current) return prev;
      const next = { ...prev };
      delete next[fromKey];
      next[toKey] = {
        ...current,
        scope: toScope,
        targetId: toTargetId,
        updatedAt: new Date().toISOString(),
      };
      return next;
    });
    showToast(t('pipelines.safeDefaultsMovedToScope', { toScope: toScope.toLowerCase() }), 'success');
  };

  const focusLineageTargetRun = async (
    pipelineId: string,
    runId: string,
    includeDetails: boolean,
    prefetched?: PipelineRun
  ) => {
    if (prefetched) {
      setDetailedRunsMap((prev) => {
        const existing = prev[pipelineId] ?? [];
        if (existing.some((item) => item.id === prefetched.id)) return prev;
        return { ...prev, [pipelineId]: [{ ...prefetched, metrics: prefetched.metrics ?? {} }, ...existing] };
      });
      setSelectedRunIdByPipeline((prev) => ({ ...prev, [pipelineId]: runId }));
      return;
    }

    try {
      const loaded = await api.getPipelineRun(pipelineId, runId, includeDetails);
      setDetailedRunsMap((prev) => {
        const existing = prev[pipelineId] ?? [];
        const without = existing.filter((item) => item.id !== loaded.id);
        return { ...prev, [pipelineId]: [loaded, ...without] };
      });
      setSelectedRunIdByPipeline((prev) => ({ ...prev, [pipelineId]: runId }));
    } catch {
      showToast(t('pipelines.failedLoadSelectedLineage'), 'error');
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleManualBucketRefresh = async () => {
    if (!tenantId || !bucketStart || !bucketEnd) return;
    await refreshBucketRuns(tenantId, bucketStart, bucketEnd);
    showToast(t('pipelines.bucketRunsRefreshed'), 'success');
  };

  /**
   * Implements `applyBucketSortMode` for this source unit.
   */
  const applyBucketSortMode = (mode: BucketSortMode) => {
    setBucketSortMode(mode);
    const next = new URLSearchParams(searchParams);
    if (mode === 'NEWEST') {
      next.delete('bucketSort');
    } else {
      next.set('bucketSort', mode);
    }
    setSearchParams(next, { replace: true });
  };

  /**
   * Implements `applyBucketStatusFilter` for this source unit.
   */
  const applyBucketStatusFilter = (status: BucketRunStatusFilter) => {
    setBucketStatusFilter(status);
    const next = new URLSearchParams(searchParams);
    if (status === 'ALL') {
      next.delete('bucketStatus');
    } else {
      next.set('bucketStatus', status);
    }
    setSearchParams(next, { replace: true });
  };

  /**
   * Implements `applyBucketPipelineQuery` for this source unit.
   */
  const applyBucketPipelineQuery = (query: string) => {
    setBucketPipelineQuery(query);
    const next = new URLSearchParams(searchParams);
    if (!query.trim()) {
      next.delete('bucketQ');
    } else {
      next.set('bucketQ', query.trim());
    }
    setSearchParams(next, { replace: true });
  };

  /**
   * Implements `applyBucketPipelineIdFilter` for this source unit.
   */
  const applyBucketPipelineIdFilter = (pipelineId: string | null) => {
    setBucketPipelineIdFilter(pipelineId);
    const next = new URLSearchParams(searchParams);
    if (!pipelineId) {
      next.delete('bucketPipelineId');
    } else {
      next.set('bucketPipelineId', pipelineId);
    }
    setSearchParams(next, { replace: true });
  };

  /**
   * Implements `clearBucketStatusFilter` for this source unit.
   */
  const clearBucketStatusFilter = () => applyBucketStatusFilter('ALL');
  /**
   * Implements `clearBucketPipelineQuery` for this source unit.
   */
  const clearBucketPipelineQuery = () => applyBucketPipelineQuery('');
  /**
   * Implements `clearBucketPipelineIdFilter` for this source unit.
   */
  const clearBucketPipelineIdFilter = () => applyBucketPipelineIdFilter(null);
  /**
   * Implements `clearBucketSort` for this source unit.
   */
  const clearBucketSort = () => applyBucketSortMode('NEWEST');

  /**
   * Creates or persists the requested state.
   */
  const saveCurrentTriagePreset = () => {
    const name = triagePresetName.trim();
    if (!name) {
      showToast(t('pipelines.enterPresetNameFirst'), 'error');
      return;
    }
    const query = searchParams.toString();
    const existing = triagePresets.find((p) => p.name.toLowerCase() === name.toLowerCase());
    const deduped = triagePresets.filter((p) => p.name.toLowerCase() !== name.toLowerCase());
    const tag = triagePresetTag.trim();
    const next = [{
      name,
      query,
      tag: tag || undefined,
      favorite: existing?.favorite === true,
      useCount: existing?.useCount,
      lastUsedAt: existing?.lastUsedAt,
    }, ...deduped].slice(0, 20);
    persistTriagePresets(next);
    setTriagePresetName('');
    setTriagePresetTag('');
    showToast(t('pipelines.presetSaved'), 'success');
  };

  /**
   * Implements `applyTriagePreset` for this source unit.
   */
  const applyTriagePreset = (preset: TriagePreset) => {
    const params = new URLSearchParams(preset.query);
    const health = ((params.get('health') || 'ALL').toUpperCase() as HealthFilter);
    const sinceRaw = Number(params.get('sinceHours'));
    const since = sinceRaw === 1 || sinceRaw === 24 || sinceRaw === 168 ? (sinceRaw as 1 | 24 | 168) : null;
    const bSort = (params.get('bucketSort') || 'NEWEST').toUpperCase() === 'FAILED_FIRST' ? 'FAILED_FIRST' : 'NEWEST';
    const bStatusRaw = (params.get('bucketStatus') || 'ALL').toUpperCase();
    const bStatus = (['ALL', 'RUNNING', 'PENDING', 'SUCCESS', 'FAILED', 'CANCELLED'] as const).includes(bStatusRaw as BucketRunStatusFilter)
      ? (bStatusRaw as BucketRunStatusFilter)
      : 'ALL';

    setHealthFilter((['ALL', 'PROBLEMATIC', 'RUNNING', 'FAILED', 'HEALTHY'] as const).includes(health) ? health : 'ALL');
    setSinceHoursFilter(since);
    setBucketSortMode(bSort);
    setBucketStatusFilter(bStatus);
    setBucketPipelineQuery(params.get('bucketQ') || '');
    setBucketPipelineIdFilter(params.get('bucketPipelineId'));
    setSearchParams(params, { replace: true });

    const now = new Date().toISOString();
    const next = triagePresets.map((p) =>
      p.name === preset.name
        ? { ...p, useCount: (p.useCount || 0) + 1, lastUsedAt: now }
        : p
    );
    persistTriagePresets(next);
    showToast(t('pipelines.appliedPreset', { name: preset.name }), 'success');
  };

  /**
   * Processes the named request, event, or operation.
   */
  const executeDeleteTriagePreset = (name: string) => {
    const next = triagePresets.filter((p) => p.name !== name);
    persistTriagePresets(next);
    showToast(t('pipelines.presetRemoved'), 'success');
  };

  /**
   * Removes, stops, or releases the requested state.
   */
  const deleteTriagePreset = (name: string) => {
    if (confirmPresetActions) {
      setPendingPresetAction({ type: 'delete', name });
      return;
    }
    executeDeleteTriagePreset(name);
  };

  /**
   * Processes the named request, event, or operation.
   */
  const executeResetPresetUsage = (name: string) => {
    const next = triagePresets.map((preset) =>
      preset.name === name
        ? { ...preset, useCount: 0, lastUsedAt: undefined }
        : preset
    );
    persistTriagePresets(next);
    showToast(t('pipelines.presetUsageReset'), 'success');
  };

  /**
   * Implements `resetPresetUsage` for this source unit.
   */
  const resetPresetUsage = (name: string) => {
    if (confirmPresetActions) {
      setPendingPresetAction({ type: 'resetOne', name });
      return;
    }
    executeResetPresetUsage(name);
  };

  /**
   * Processes the named request, event, or operation.
   */
  const executeResetAllPresetUsage = () => {
    const next = triagePresets.map((preset) => ({
      ...preset,
      useCount: 0,
      lastUsedAt: undefined,
    }));
    persistTriagePresets(next);
    showToast(t('pipelines.allPresetUsageReset'), 'success');
  };

  /**
   * Implements `resetAllPresetUsage` for this source unit.
   */
  const resetAllPresetUsage = () => {
    if (confirmPresetActions) {
      setPendingPresetAction({ type: 'resetAll' });
      return;
    }
    executeResetAllPresetUsage();
  };

  /**
   * Updates the requested state.
   */
  const setPresetConfirmPreference = (enabled: boolean) => {
    setConfirmPresetActions(enabled);
    localStorage.setItem('pipelines.presets.confirm', enabled ? 'true' : 'false');
  };

  /**
   * Implements `confirmPendingPresetAction` for this source unit.
   */
  const confirmPendingPresetAction = () => {
    if (!pendingPresetAction) return;
    if (pendingPresetAction.type === 'delete' && pendingPresetAction.name) {
      executeDeleteTriagePreset(pendingPresetAction.name);
    } else if (pendingPresetAction.type === 'resetOne' && pendingPresetAction.name) {
      executeResetPresetUsage(pendingPresetAction.name);
    } else if (pendingPresetAction.type === 'resetAll') {
      executeResetAllPresetUsage();
    }
    setPendingPresetAction(null);
  };

  const pendingPresetActionLabel = pendingPresetAction == null
    ? ''
    : pendingPresetAction.type === 'delete'
      ? `Delete preset "${pendingPresetAction.name}"?`
      : pendingPresetAction.type === 'resetOne'
        ? `Reset usage stats for "${pendingPresetAction.name}"?`
        : 'Reset usage stats for all presets?';

  /**
   * Implements `duplicateTriagePreset` for this source unit.
   */
  const duplicateTriagePreset = (name: string) => {
    const original = triagePresets.find((p) => p.name === name);
    if (!original) return;

    const baseName = `${original.name} Copy`;
    let copyName = baseName;
    let counter = 2;
    while (triagePresets.some((p) => p.name.toLowerCase() === copyName.toLowerCase())) {
      copyName = `${baseName} ${counter}`;
      counter += 1;
    }

    const next = [{ ...original, name: copyName }, ...triagePresets].slice(0, 20);
    persistTriagePresets(next);
    showToast(t('pipelines.presetDuplicated'), 'success');
  };

  /**
   * Initializes, connects, or acquires the named runtime resource.
   */
  const startRenameTriagePreset = (name: string) => {
    setEditingPresetName(name);
    setEditingPresetNextName(name);
  };

  /**
   * Implements `confirmRenameTriagePreset` for this source unit.
   */
  const confirmRenameTriagePreset = () => {
    if (!editingPresetName) return;
    const nextName = editingPresetNextName.trim();
    if (!nextName) {
      showToast(t('pipelines.presetNameEmpty'), 'error');
      return;
    }

    const duplicateExists = triagePresets.some(
      (p) => p.name.toLowerCase() === nextName.toLowerCase() && p.name !== editingPresetName
    );
    if (duplicateExists) {
      showToast(t('pipelines.presetNameExists'), 'error');
      return;
    }

    const next = triagePresets.map((preset) =>
      preset.name === editingPresetName ? { ...preset, name: nextName } : preset
    );
    persistTriagePresets(next);
    setEditingPresetName(null);
    setEditingPresetNextName('');
    showToast(t('pipelines.presetRenamed'), 'success');
  };

  /**
   * Evaluates the named capability or state predicate.
   */
  const cancelRenameTriagePreset = () => {
    setEditingPresetName(null);
    setEditingPresetNextName('');
  };

  /**
   * Converts a value into the representation required by its caller.
   */
  const toggleFavoritePreset = (name: string) => {
    const next = triagePresets.map((preset) =>
      preset.name === name
        ? { ...preset, favorite: !preset.favorite }
        : preset
    );
    persistTriagePresets(next);
  };

  /**
   * Implements `moveFavoritePreset` for this source unit.
   */
  const moveFavoritePreset = (name: string, direction: 'up' | 'down') => {
    const favorites = triagePresets.filter((p) => p.favorite);
    const others = triagePresets.filter((p) => !p.favorite);
    const index = favorites.findIndex((p) => p.name === name);
    if (index < 0) return;

    const targetIndex = direction === 'up' ? index - 1 : index + 1;
    if (targetIndex < 0 || targetIndex >= favorites.length) return;

    const reordered = [...favorites];
    const [item] = reordered.splice(index, 1);
    reordered.splice(targetIndex, 0, item);
    persistTriagePresets([...reordered, ...others]);
  };

  const availablePresetTags = Array.from(
    new Set(triagePresets.map((p) => p.tag?.trim()).filter((v): v is string => Boolean(v)))
  ).sort((a, b) => a.localeCompare(b));

  const visibleTriagePresets = triagePresets.filter((preset) => {
    if (triagePresetTagFilter === 'ALL') return true;
    return (preset.tag || '').toLowerCase() === triagePresetTagFilter.toLowerCase();
  }).sort((a, b) => {
    if ((a.favorite ? 1 : 0) !== (b.favorite ? 1 : 0)) {
      return (b.favorite ? 1 : 0) - (a.favorite ? 1 : 0);
    }
    if (triagePresetSortMode === 'MOST_USED') {
      return (b.useCount || 0) - (a.useCount || 0);
    }
    if (triagePresetSortMode === 'RECENT_USED') {
      const aTime = a.lastUsedAt ? new Date(a.lastUsedAt).getTime() : 0;
      const bTime = b.lastUsedAt ? new Date(b.lastUsedAt).getTime() : 0;
      return bTime - aTime;
    }
    return 0;
  });

  /** Keyboard shortcuts for the run-bucket view (`/`, f, r, a, n, p). */
  const onShortcutKeyDown = useEffectEvent((event: KeyboardEvent) => {
    const target = event.target as HTMLElement | null;
    const tagName = target?.tagName?.toLowerCase();
    const isTypingTarget = tagName === 'input' || tagName === 'textarea' || (target?.isContentEditable ?? false);

    if (event.key === '/' && !isTypingTarget) {
      event.preventDefault();
      bucketQueryInputRef.current?.focus();
      return;
    }

    if (isTypingTarget) return;

    if (event.key.toLowerCase() === 'f') {
      event.preventDefault();
      applyBucketStatusFilter('FAILED');
    } else if (event.key.toLowerCase() === 'r') {
      event.preventDefault();
      applyBucketStatusFilter('RUNNING');
    } else if (event.key.toLowerCase() === 'a') {
      event.preventDefault();
      applyBucketStatusFilter('ALL');
    } else if (event.key.toLowerCase() === 'n') {
      event.preventDefault();
      triagePresetNameInputRef.current?.focus();
    } else if (event.key.toLowerCase() === 'p') {
      event.preventDefault();
      if (visibleTriagePresets.length > 0) {
        applyTriagePreset(visibleTriagePresets[0]);
      }
    }
  });

  const hasBucket = Boolean(bucketStart && bucketEnd);
  useEffect(() => {
    if (!hasBucket) return;
    window.addEventListener('keydown', onShortcutKeyDown);
    return () => window.removeEventListener('keydown', onShortcutKeyDown);
  }, [hasBucket]);

  /**
   * Implements `formatPresetLastUsed` for this source unit.
   */
  const formatPresetLastUsed = (value?: string) => {
    if (!value) return 'never';
    const ms = now - new Date(value).getTime();
    const seconds = Math.max(0, Math.floor(ms / 1000));
    if (seconds < 60) return `${seconds}s ago`;
    const minutes = Math.floor(seconds / 60);
    if (minutes < 60) return `${minutes}m ago`;
    const hours = Math.floor(minutes / 60);
    if (hours < 24) return `${hours}h ago`;
    const days = Math.floor(hours / 24);
    return `${days}d ago`;
  };

  /**
   * Implements `exportTriagePresets` for this source unit.
   */
  const exportTriagePresets = () => {
    if (triagePresets.length === 0) {
      showToast(t('pipelines.noPresetsToExport'), 'error');
      return;
    }

    try {
      const payload = JSON.stringify({
        version: 1,
        exportedAt: new Date().toISOString(),
        presets: triagePresets,
      }, null, 2);
      const blob = new Blob([payload], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = `triage-presets-${new Date().toISOString().replace(/[:.]/g, '-')}.json`;
      anchor.click();
      URL.revokeObjectURL(url);
      showToast(t('pipelines.presetsExported'), 'success');
    } catch {
      showToast(t('pipelines.failedPresetsExport'), 'error');
    }
  };

  /**
   * Implements `triggerImportTriagePresets` for this source unit.
   */
  const triggerImportTriagePresets = () => {
    importPresetInputRef.current?.click();
  };

  /**
   * Implements `importTriagePresets` for this source unit.
   */
  const importTriagePresets = async (event: ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    if (!file) return;

    try {
      const text = await file.text();
      const parsed = JSON.parse(text) as { presets?: TriagePreset[] };
      const imported = Array.isArray(parsed?.presets)
        ? parsed.presets
            .filter((p) => typeof p?.name === 'string' && typeof p?.query === 'string')
            .map((p) => ({
              name: p.name,
              query: p.query,
              tag: typeof p.tag === 'string' ? p.tag : undefined,
              favorite: p.favorite === true,
              useCount: typeof p.useCount === 'number' ? p.useCount : undefined,
              lastUsedAt: typeof p.lastUsedAt === 'string' ? p.lastUsedAt : undefined,
            }))
        : [];

      if (imported.length === 0) {
        showToast(t('pipelines.noValidPresetsInFile'), 'error');
        return;
      }

      const merged = [...imported, ...triagePresets]
        .reduce<TriagePreset[]>((acc, preset) => {
          if (acc.some((p) => p.name.toLowerCase() === preset.name.toLowerCase())) return acc;
          acc.push(preset);
          return acc;
        }, [])
        .slice(0, 20);

      persistTriagePresets(merged);
      showToast(t('pipelines.importedPresetS', { imported: imported.length }), 'success');
    } catch {
      showToast(t('pipelines.failedPresetsImport'), 'error');
    } finally {
      event.target.value = '';
    }
  };

  /**
   * Converts a value into the representation required by its caller.
   */
  const toggleShortcutHints = () => {
    setShowShortcutHints((prev) => {
      const next = !prev;
      localStorage.setItem('pipelines.bucket.shortcuts.hidden', next ? 'false' : 'true');
      return next;
    });
  };

  return (
    <div className="px-4 py-6 sm:px-0">
      {/* Toast */}
      {toast && (
        <div className={`fixed top-4 right-4 z-50 px-4 py-3 rounded shadow-lg text-white text-sm ${
          toast.type === 'success' ? 'bg-green-600' : 'bg-red-600'
        }`}>
          {toast.message}
        </div>
      )}

      <div className="flex justify-between items-center mb-6">
        <h1 className="text-2xl font-bold text-gray-900">{t('pipelines.title')}</h1>
        <button
          onClick={() => setShowCreateModal(true)}
          className="btn-primary"
          disabled={!canWritePipelines}
          title={!canWritePipelines ? t('pipelines.permissionCreatePipeline') : undefined}
        >
          {t('common.create')}
        </button>
      </div>

      {!canReadPipelines && (
        <div className="card mb-4 border-amber-200 bg-amber-50 text-amber-900">
          {t('common.noPermission')}
        </div>
      )}

      <div className="mb-4 flex flex-wrap items-center gap-2">
        {(['ALL', 'PROBLEMATIC', 'RUNNING', 'FAILED', 'HEALTHY'] as const).map((filter) => (
          <button
            key={filter}
            onClick={() => applyHealthFilter(filter)}
            className={`px-3 py-1.5 text-xs rounded border ${
              healthFilter === filter ? 'bg-primary-600 text-white border-primary-600' : 'bg-white text-gray-700 border-gray-300 hover:bg-gray-50'
            }`}
          >
            {filter === 'ALL' ? t('common.all') : filter === 'PROBLEMATIC' ? t('pipelines.problematic') : filter === 'RUNNING' ? t('pipelines.runningPending') : filter === 'FAILED' ? t('pipelines.failed') : t('pipelines.healthy')}
          </button>
        ))}
        <select
          value={sortMode}
          onChange={(e) => setSortMode(e.target.value as SortMode)}
          className="input text-xs max-w-[180px]"
        >
          <option value="RECENT_RUN">{t('pipelines.sortRecentRun')}</option>
          <option value="NAME">{t('pipelines.sortName')}</option>
        </select>
        <select
          value={sinceHoursFilter ?? ''}
          onChange={(e) => applySinceHoursFilter(e.target.value === '' ? null : (Number(e.target.value) as 1 | 24 | 168))}
          className="input text-xs max-w-[170px]"
        >
          <option value="">{t('pipelines.allTime')}</option>
          <option value={1}>{t('pipelines.last1h')}</option>
          <option value={24}>{t('pipelines.last24h')}</option>
          <option value={168}>{t('pipelines.last7d')}</option>
        </select>
      </div>

      {sinceHoursFilter && (
        <div className="mb-3 text-xs text-gray-600">
          {t('pipelines.showingPipelinesWithLatestRunInThe', { sinceHoursFilter })}
          <button onClick={() => applySinceHoursFilter(null)} className="ml-2 text-primary-600 hover:text-primary-800">{t('common.clear')}</button>
        </div>
      )}

      {bucketStart && bucketEnd && (
        <div className="mb-3 rounded-sm border border-amber-200 bg-amber-50 px-3 py-2 text-xs text-amber-900">
          {t('pipelines.bucketFilterActive2')}{' '}<span className="font-medium">{bucketStart.toLocaleString()}</span> to <span className="font-medium">{bucketEnd.toLocaleString()}</span>.
          <button onClick={clearBucketFilter} className="ml-2 text-primary-700 hover:text-primary-900">{t('pipelines.clearBucket')}</button>
        </div>
      )}

      {bucketStart && bucketEnd && (
        <div className="mb-4 card">
          <div className="mb-3 flex flex-wrap items-center gap-2">
            <input
              ref={importPresetInputRef}
              type="file"
              accept="application/json"
              onChange={importTriagePresets}
              className="hidden"
            />
            <input
              ref={triagePresetNameInputRef}
              value={triagePresetName}
              onChange={(e) => setTriagePresetName(e.target.value)}
              placeholder={t('pipelines.presetName')}
              className="input text-xs max-w-[190px]"
            />
            <input
              value={triagePresetTag}
              onChange={(e) => setTriagePresetTag(e.target.value)}
              placeholder={t('pipelines.tagOptional')}
              className="input text-xs max-w-[150px]"
            />
            <button
              onClick={saveCurrentTriagePreset}
              className="px-2 py-1 rounded-sm border border-gray-300 text-gray-700 hover:bg-gray-50 text-xs"
            >
              {t('common.savePreset')}
            </button>
            <button
              onClick={exportTriagePresets}
              className="px-2 py-1 rounded-sm border border-gray-300 text-gray-700 hover:bg-gray-50 text-xs"
            >
              {t('common.export')}
            </button>
            <button
              onClick={triggerImportTriagePresets}
              className="px-2 py-1 rounded-sm border border-gray-300 text-gray-700 hover:bg-gray-50 text-xs"
            >
              {t('common.import')}
            </button>
            {availablePresetTags.length > 0 && (
              <select
                value={triagePresetTagFilter}
                onChange={(e) => setTriagePresetTagFilter(e.target.value)}
                className="input text-xs max-w-[150px]"
              >
                <option value="ALL">{t('pipelines.allTags')}</option>
                {availablePresetTags.map((tag) => (
                  <option key={tag} value={tag}>{tag}</option>
                ))}
              </select>
            )}
            {triagePresets.length > 0 && (
              <select
                value={triagePresetSortMode}
                onChange={(e) => setTriagePresetSortMode(e.target.value as 'MANUAL' | 'RECENT_USED' | 'MOST_USED')}
                className="input text-xs max-w-[165px]"
              >
                <option value="MANUAL">{t('pipelines.sortFavorites')}</option>
                <option value="RECENT_USED">{t('pipelines.sortRecentlyUsed')}</option>
                <option value="MOST_USED">{t('pipelines.sortMostUsed')}</option>
              </select>
            )}
            {triagePresets.length > 0 && (
              <button
                onClick={resetAllPresetUsage}
                className="px-2 py-1 rounded-sm border border-gray-300 text-gray-700 hover:bg-gray-50 text-xs"
                title={t('pipelines.resetAllPresetUsageStats')}
              >
                {t('common.resetUsage')}
              </button>
            )}
            <label className="inline-flex items-center gap-1 text-[11px] text-gray-600">
              <input
                type="checkbox"
                checked={confirmPresetActions}
                onChange={(e) => setPresetConfirmPreference(e.target.checked)}
              />
              {t('pipelines.confirmDestructiveActions')}
            </label>
            {triagePresets.length > 0 && (
              <div className="flex flex-wrap gap-2">
                {visibleTriagePresets.slice(0, 8).map((preset) => (
                  <span
                    key={preset.name}
                    className="inline-flex items-center gap-1 px-2 py-1 rounded-sm border border-gray-200 bg-gray-50 text-[11px]"
                    title={t('pipelines.usedTimesLastUsed', { useCount: preset.useCount || 0, lastUsedAt: formatPresetLastUsed(preset.lastUsedAt) })}
                  >
                    <button
                      onClick={() => toggleFavoritePreset(preset.name)}
                      className={`hover:opacity-80 ${preset.favorite ? 'text-amber-600' : 'text-gray-400'}`}
                      title={preset.favorite ? t('pipelines.unfavorite') : t('pipelines.favorite')}
                    >
                      {preset.favorite ? '★' : '☆'}
                    </button>
                    {preset.favorite && (
                      <>
                        <button
                          onClick={() => moveFavoritePreset(preset.name, 'up')}
                          className="text-gray-500 hover:text-gray-800"
                          title={t('pipelines.moveFavoriteUp')}
                        >
                          ↑
                        </button>
                        <button
                          onClick={() => moveFavoritePreset(preset.name, 'down')}
                          className="text-gray-500 hover:text-gray-800"
                          title={t('pipelines.moveFavoriteDown')}
                        >
                          ↓
                        </button>
                      </>
                    )}
                    {editingPresetName === preset.name ? (
                      <>
                        <input
                          value={editingPresetNextName}
                          onChange={(e) => setEditingPresetNextName(e.target.value)}
                          className="input text-[11px] px-1 py-0.5 max-w-[140px]"
                        />
                        <button onClick={confirmRenameTriagePreset} className="text-green-700 hover:text-green-900" title={t('pipelines.saveName')}>✓</button>
                        <button onClick={cancelRenameTriagePreset} className="text-gray-500 hover:text-gray-700" title={t('pipelines.cancelRename')}>✕</button>
                      </>
                    ) : (
                      <button onClick={() => applyTriagePreset(preset)} className="text-primary-700 hover:text-primary-900">
                        {preset.name}
                      </button>
                    )}
                    {preset.tag && <span className="text-gray-500">[{preset.tag}]</span>}
                    <span className="text-gray-400" title={t('pipelines.usageCount')}>#{preset.useCount || 0}</span>
                    <button onClick={() => resetPresetUsage(preset.name)} className="text-gray-500 hover:text-gray-700" title={t('pipelines.resetUsageStats')}>↺</button>
                    <button onClick={() => duplicateTriagePreset(preset.name)} className="text-gray-500 hover:text-gray-700" title={t('pipelines.duplicatePreset')}>⧉</button>
                    <button onClick={() => startRenameTriagePreset(preset.name)} className="text-gray-500 hover:text-gray-700" title={t('pipelines.renamePreset')}>✎</button>
                    <button onClick={() => deleteTriagePreset(preset.name)} className="text-gray-500 hover:text-red-600">x</button>
                  </span>
                ))}
              </div>
            )}
          </div>

          {pendingPresetAction && (
            <div className="mb-3 flex items-center gap-2 rounded-sm border border-amber-200 bg-amber-50 px-3 py-2 text-xs text-amber-900">
              <span>{pendingPresetActionLabel}</span>
              <button
                onClick={confirmPendingPresetAction}
                className="px-2 py-0.5 rounded-sm border border-amber-300 bg-white hover:bg-amber-100"
              >
                {t('common.confirm')}
              </button>
              <button
                onClick={() => setPendingPresetAction(null)}
                className="px-2 py-0.5 rounded-sm border border-amber-300 bg-white hover:bg-amber-100"
              >
                {t('common.cancel')}
              </button>
            </div>
          )}

          <div className="flex items-center justify-between mb-3">
            <h2 className="text-sm font-semibold text-gray-900">{t('pipelines.runsInSelectedBucket')}</h2>
            <div className="flex items-center gap-2">
              <button
                onClick={clearAllTriageFilters}
                className="px-2 py-1 rounded-sm border border-red-200 bg-red-50 text-red-700 hover:bg-red-100 text-xs"
              >
                {t('pipelines.clearAllTriage')}
              </button>
              <label className="flex items-center gap-1 text-xs text-gray-600">
                <input
                  type="checkbox"
                  checked={autoRefreshBucket}
                  onChange={(e) => setAutoRefreshBucket(e.target.checked)}
                />
                {t('pipelines.autoRefresh')}
              </label>
              <button
                onClick={handleManualBucketRefresh}
                disabled={loadingBucketRuns}
                className="px-2 py-1 rounded-sm border border-gray-300 text-gray-700 hover:bg-gray-50 text-xs"
              >
                {loadingBucketRuns ? t('common.loading') : t('pipelines.refreshNow')}
              </button>
              <button
                onClick={copyTriageLink}
                className="px-2 py-1 rounded-sm border border-gray-300 text-gray-700 hover:bg-gray-50 text-xs"
              >
                {t('pipelines.copyTriageLink')}
              </button>
              <span className="text-xs text-gray-500">{bucketRuns.length} runs</span>
              <select
                value={bucketSortMode}
                onChange={(e) => applyBucketSortMode(e.target.value as BucketSortMode)}
                className="input text-xs max-w-[150px]"
              >
                <option value="NEWEST">{t('pipelines.newestFirst')}</option>
                <option value="FAILED_FIRST">{t('pipelines.failedFirst')}</option>
              </select>
              <button
                onClick={toggleShortcutHints}
                className="px-2 py-1 rounded-sm border border-gray-300 text-gray-700 hover:bg-gray-50 text-xs"
              >
                {showShortcutHints ? t('common.hideShortcuts') : t('common.showShortcuts')}
              </button>
              {bucketPipelineIdFilter && (
                <button
                  onClick={() => navigate(`/pipelines/${bucketPipelineIdFilter}`)}
                  className="px-2 py-1 rounded-sm border border-indigo-300 bg-indigo-50 text-indigo-700 hover:bg-indigo-100 text-xs"
                  title={pinnedPipelineName ? t('pipelines.open', { pinnedPipelineName }) : t('pipelines.openPinnedPipeline')}
                >
                  {t('pipelines.openPinned')}
                </button>
              )}
            </div>
          </div>
          {showShortcutHints && (
            <div className="mb-2 flex flex-wrap gap-2 text-[11px] text-gray-600">
              <span className="px-1.5 py-0.5 rounded-sm border border-gray-300 bg-gray-50">{t('pipelines.focusSearch')}</span>
              <span className="px-1.5 py-0.5 rounded-sm border border-gray-300 bg-gray-50">{t('pipelines.fFailed')}</span>
              <span className="px-1.5 py-0.5 rounded-sm border border-gray-300 bg-gray-50">{t('pipelines.rRunning')}</span>
              <span className="px-1.5 py-0.5 rounded-sm border border-gray-300 bg-gray-50">{t('pipelines.aAll')}</span>
              <span className="px-1.5 py-0.5 rounded-sm border border-gray-300 bg-gray-50">{t('pipelines.nNewPreset')}</span>
              <span className="px-1.5 py-0.5 rounded-sm border border-gray-300 bg-gray-50">{t('pipelines.pApplyTopPreset')}</span>
            </div>
          )}
          {bucketLastRefreshedAt && (
            <div className="mb-2 flex items-center gap-2 text-[11px]">
              <span className="text-gray-500">
                {t('pipelines.lastRefreshed', { bucketLastRefreshedAt: new Date(bucketLastRefreshedAt).toLocaleTimeString() })}
              </span>
              <span className={`px-1.5 py-0.5 rounded border ${
                bucketFreshness === 'fresh'
                  ? 'border-green-200 bg-green-50 text-green-700'
                  : bucketFreshness === 'aging'
                    ? 'border-amber-200 bg-amber-50 text-amber-800'
                    : 'border-red-200 bg-red-50 text-red-700'
              }`}>
                {bucketFreshness === 'fresh' ? t('pipelines.fresh') : bucketFreshness === 'aging' ? t('pipelines.aging') : t('pipelines.stale')}
                {bucketRefreshAgeSeconds != null ? ` (${bucketRefreshAgeSeconds}s)` : ''}
              </span>
            </div>
          )}
          {bucketRuns.length > 0 && (
            <div className="mb-3 flex flex-wrap gap-2 text-xs">
              <button
                onClick={() => applyBucketStatusFilter('FAILED')}
                className="px-2 py-1 rounded-sm border border-red-200 bg-red-50 text-red-700 hover:bg-red-100"
              >
                {t('pipelines.failed2', { failed: bucketStatusCounts.failed })}
              </button>
              <button
                onClick={() => applyBucketStatusFilter('RUNNING')}
                className="px-2 py-1 rounded-sm border border-amber-200 bg-amber-50 text-amber-800 hover:bg-amber-100"
              >
                {t('pipelines.runningPendingCount', { running: bucketStatusCounts.running })}
              </button>
              <button
                onClick={() => applyBucketStatusFilter('SUCCESS')}
                className="px-2 py-1 rounded-sm border border-green-200 bg-green-50 text-green-700 hover:bg-green-100"
              >
                {t('pipelines.success', { success: bucketStatusCounts.success })}
              </button>
              <button
                onClick={() => applyBucketStatusFilter('ALL')}
                className="px-2 py-1 rounded-sm border border-gray-300 bg-white text-gray-700 hover:bg-gray-50"
              >
                {t('pipelines.allStatuses')}
              </button>
              <input
                ref={bucketQueryInputRef}
                value={bucketPipelineQuery}
                onChange={(e) => applyBucketPipelineQuery(e.target.value)}
                placeholder={t('pipelines.filterPipelineName')}
                className="input text-xs max-w-[190px]"
              />
            </div>
          )}

          {(bucketStatusFilter !== 'ALL' || bucketPipelineQuery.trim() || bucketSortMode !== 'NEWEST' || bucketPipelineIdFilter) && (
            <div className="mb-3 flex flex-wrap items-center gap-2 text-[11px]">
              <span className="text-gray-500">{t('pipelines.activeFilters')}</span>
              {bucketStatusFilter !== 'ALL' && (
                <button
                  onClick={clearBucketStatusFilter}
                  className="px-2 py-0.5 rounded-full border border-blue-200 bg-blue-50 text-blue-700 hover:bg-blue-100"
                >
                  status: {bucketStatusFilter} x
                </button>
              )}
              {bucketPipelineQuery.trim() && (
                <button
                  onClick={clearBucketPipelineQuery}
                  className="px-2 py-0.5 rounded-full border border-purple-200 bg-purple-50 text-purple-700 hover:bg-purple-100"
                >
                  query: {bucketPipelineQuery.trim()} x
                </button>
              )}
              {bucketPipelineIdFilter && (
                <button
                  onClick={clearBucketPipelineIdFilter}
                  className="px-2 py-0.5 rounded-full border border-indigo-200 bg-indigo-50 text-indigo-700 hover:bg-indigo-100"
                >
                  {t('pipelines.pipelinePinnedX')}
                </button>
              )}
              {bucketSortMode !== 'NEWEST' && (
                <button
                  onClick={clearBucketSort}
                  className="px-2 py-0.5 rounded-full border border-gray-300 bg-gray-50 text-gray-700 hover:bg-gray-100"
                >
                  {t('pipelines.sortFailedFirstX')}
                </button>
              )}
            </div>
          )}
          {loadingBucketRuns ? (
            <p className="text-sm text-gray-500">{t('pipelines.loadingBucketRuns')}</p>
          ) : visibleBucketRuns.length > 0 ? (
            <div className="overflow-auto">
              <table className="min-w-full text-xs">
                <thead>
                  <tr className="text-left text-gray-500 border-b border-gray-200">
                    <th className="py-2 pr-3">Pipeline</th>
                    <th className="py-2 pr-3">{t('pipelines.status')}</th>
                    <th className="py-2 pr-3">{t('pipelines.started')}</th>
                    <th className="py-2 pr-3">{t('pipelines.duration2')}</th>
                  </tr>
                </thead>
                <tbody>
                  {visibleBucketRuns.slice(0, 12).map((run) => (
                    <tr key={run.id} className="border-b border-gray-100">
                      <td className="py-2 pr-3">
                        <div className="flex items-center gap-2">
                          <Link to={`/pipelines/${run.pipelineId}`} className="text-primary-600 hover:text-primary-800 hover:underline">
                            {run.pipelineName}
                          </Link>
                          <button
                            onClick={() => applyBucketPipelineIdFilter(run.pipelineId)}
                            className="px-1.5 py-0.5 rounded-sm border border-indigo-200 bg-indigo-50 text-indigo-700 hover:bg-indigo-100 text-[10px]"
                          >
                            {t('pipelines.only')}
                          </button>
                        </div>
                      </td>
                      <td className="py-2 pr-3">
                        <button
                          onClick={() => applyBucketStatusFilter(run.status)}
                          className={`px-2 py-0.5 rounded text-[11px] border ${
                            run.status === 'FAILED'
                              ? 'border-red-200 bg-red-50 text-red-700'
                              : run.status === 'RUNNING' || run.status === 'PENDING'
                                ? 'border-amber-200 bg-amber-50 text-amber-800'
                                : 'border-green-200 bg-green-50 text-green-700'
                          }`}
                        >
                          {run.status}
                        </button>
                      </td>
                      <td className="py-2 pr-3">{run.startedAt ? new Date(run.startedAt).toLocaleTimeString() : '-'}</td>
                      <td className="py-2 pr-3">{run.durationMs != null ? `${run.durationMs} ms` : '-'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : (
            <p className="text-sm text-gray-500">
              {bucketRuns.length > 0 ? t('pipelines.noRunsMatchCurrentBucketFilters') : t('pipelines.noRunsFoundInThisBucket')}
            </p>
          )}
        </div>
      )}

      {error && (
        <div className="mb-4 bg-red-50 border border-red-200 text-red-700 px-4 py-3 rounded-sm">
          {error}
        </div>
      )}

      {loading ? (
        <div className="space-y-4">
          {[1, 2, 3].map(i => (
            <div key={i} className="card animate-pulse">
              <div className="h-4 bg-gray-200 rounded-sm w-1/3 mb-2"></div>
              <div className="h-3 bg-gray-200 rounded-sm w-1/2"></div>
            </div>
          ))}
        </div>
      ) : !tenantId ? (
        <div className="card text-center py-12">
          <p className="text-gray-500">{t('pipelines.noTenantId')}</p>
        </div>
      ) : displayedPipelines.length > 0 ? (
        <div className="space-y-4">
          {displayedPipelines.map((pipeline) => {
            const runs = runsMap[pipeline.id] ?? [];
            const isTriggering = triggeringId === pipeline.id;
            const isDeleting = deletingId === pipeline.id;
            const confirmingDelete = confirmDeleteId === pipeline.id;
            const latestStatus = getLatestStatus(pipeline);

            return (
              <div key={pipeline.id} className="card hover:shadow-md transition-shadow">
                {/* Header row */}
                <div className="flex justify-between items-start">
                  <Link to={`/pipelines/${pipeline.id}`} className="flex-1 min-w-0 group">
                    <div className="flex items-center space-x-3">
                      <h3 className="text-lg font-semibold group-hover:text-primary-600 truncate">
                        {pipeline.name}
                      </h3>
                      <span className={`shrink-0 px-2 py-1 text-xs font-medium rounded ${
                        pipeline.isActive ? 'bg-green-100 text-green-800' : 'bg-gray-100 text-gray-800'
                      }`}>
                        {pipeline.isActive ? t('pipelines.active') : t('pipelines.inactive')}
                      </span>
                    </div>
                    <p className="text-sm text-gray-500 mt-1 truncate">
                      {pipeline.description || t('common.noDescription')}
                    </p>
                  </Link>

                  <div className="flex items-center space-x-2 ml-4 shrink-0">
                    {confirmingDelete ? (
                      <>
                        <span className="text-sm text-gray-600">{t('pipelines.delete')}</span>
                        <button
                          onClick={(e) => handleDeletePipeline(pipeline.id, e)}
                          disabled={isDeleting}
                          className="text-sm text-red-600 hover:text-red-800 font-medium"
                        >
                          {isDeleting ? t('pipelines.deleting') : t('common.yes')}
                        </button>
                        <button
                          onClick={(e) => { e.preventDefault(); setConfirmDeleteId(null); }}
                          className="text-sm text-gray-500 hover:text-gray-700"
                        >
                          No
                        </button>
                      </>
                    ) : (
                      <>
                        <button
                          onClick={async (e) => {
                            e.preventDefault();
                            const nextExpandedId = expandedPipelineId === pipeline.id ? null : pipeline.id;
                            setExpandedPipelineId(nextExpandedId);
                            if (nextExpandedId === pipeline.id && !detailedRunsMap[pipeline.id]) {
                              try {
                                await loadDetailedPipelineRuns(pipeline.id, detailFiltersByPipeline[pipeline.id]);
                              } catch {
                                // keep lightweight runs if detailed fetch fails
                              }
                            }
                            if (nextExpandedId === pipeline.id && !pipelineSummaries[pipeline.id]) {
                              try {
                                await loadPipelineSummary(pipeline.id);
                              } catch {
                                // keep UI usable when summary fetch fails
                              }
                            }
                            if (!selectedRunIdByPipeline[pipeline.id] && runs[0]?.id) {
                              setSelectedRunIdByPipeline((prev) => ({ ...prev, [pipeline.id]: runs[0].id }));
                            }
                          }}
                          className="text-sm text-gray-600 hover:text-gray-800"
                        >
                          {expandedPipelineId === pipeline.id ? t('common.hideDetails') : t('common.details')}
                        </button>
                        <button
                          onClick={(e) => handleRunPipeline(pipeline.id, e)}
                          disabled={isTriggering || !canExecutePipelines}
                          className="btn-primary text-sm"
                          title={!canExecutePipelines ? t('pipelines.permissionRunPipeline') : undefined}
                        >
                          {isTriggering ? t('pipelines.triggering') : t('common.run')}
                        </button>
                        <button
                          onClick={(e) => { e.preventDefault(); setConfirmDeleteId(pipeline.id); }}
                          disabled={!canWritePipelines}
                          title={!canWritePipelines ? t('pipelines.permissionDeletePipeline') : undefined}
                          className="text-sm text-red-600 hover:text-red-800"
                        >
                          {t('common.delete')}
                        </button>
                      </>
                    )}
                  </div>
                </div>

                {/* Stats row */}
                <div className="mt-3 flex space-x-6 text-sm text-gray-500">
                  <span>{t('pipelines.nodes2', { pipeline: graphNodeCount(pipeline) })}</span>
                  {pipeline.graphDefinition?.edges?.length != null && (
                    <span>{t('pipelines.edges2', { edges: pipeline.graphDefinition.edges.length })}</span>
                  )}
                  <span>{t('pipelines.runs', { runs: runs.length > 0 ? t('pipelines.recent', { runs: runs.length }) : t('common.noneYet') })}</span>
                  {latestStatus && <span>{t('pipelines.health2', { latestStatus: isProblematic(latestStatus) ? t('pipelines.needsAttention') : latestStatus })}</span>}
                </div>

                {/* Recent runs strip */}
                {runs.length > 0 && (
                  <div className="mt-3 flex items-center space-x-2">
                    <span className="text-xs text-gray-400 mr-1">{t('pipelines.recent2')}</span>
                    {runs.map((run) => (
                      <span
                        key={run.id}
                        title={`${run.status} — ${new Date(run.startedAt).toLocaleString()}${run.retryOfRunId ? ` — retry of ${run.retryOfRunId}` : ''}`}
                        className={`w-3 h-3 rounded-full ${runStatusColor[run.status] ?? 'bg-gray-400'}`}
                      />
                    ))}
                    <span className="text-xs text-gray-500 ml-2">
                      {runs[0].status === 'RUNNING' || runs[0].status === 'PENDING' ? t('common.saving') : t('pipelines.last2', { status: runs[0].status })}
                    </span>
                    {getRunAlertsFired(runs[0]) != null && (
                      <span className="text-xs text-amber-700">{t('pipelines.alerts2', { runs: getRunAlertsFired(runs[0]) })}</span>
                    )}
                    {getRunMetricNumber(runs[0], 'executionMs') != null && (
                      <span className="text-xs text-gray-500">{getRunMetricNumber(runs[0], 'executionMs')} ms</span>
                    )}
                  </div>
                )}

                {expandedPipelineId === pipeline.id && (
                  <div className="mt-4 rounded-sm border border-gray-200 bg-gray-50 p-3">
                    <div className="text-xs font-semibold text-gray-700 mb-2">{t('pipelines.runDetails')}</div>
                    <div className="mb-3 rounded-sm border border-indigo-100 bg-indigo-50 p-2">
                      <div className="flex flex-wrap items-center justify-between gap-2 mb-2">
                        <div className="text-[11px] font-semibold text-indigo-900">{t('pipelines.reliabilitySnapshot')}</div>
                        <div className="flex items-center gap-2">
                          {([1, 24, 168] as const).map((hours) => (
                            <button
                              key={hours}
                              onClick={async (e) => {
                                e.preventDefault();
                                try {
                                  await loadPipelineSummary(pipeline.id, hours);
                                } catch {
                                  showToast(t('pipelines.failedLoadSummary'), 'error');
                                }
                              }}
                              className={`px-2 py-0.5 rounded text-[11px] border ${
                                (summaryWindowByPipeline[pipeline.id] ?? 24) === hours
                                  ? 'border-indigo-500 text-indigo-700 bg-white'
                                  : 'border-indigo-200 text-indigo-800 bg-indigo-100'
                              }`}
                            >
                              {hours === 1 ? '1h' : hours === 24 ? '24h' : '7d'}
                            </button>
                          ))}
                        </div>
                      </div>
                      {pipelineSummaries[pipeline.id] ? (
                        <>
                          <div className="grid grid-cols-2 md:grid-cols-4 gap-2 text-[11px] text-indigo-900">
                            <div>{t('pipelines.total')}{' '}<strong>{pipelineSummaries[pipeline.id].totalRuns}</strong></div>
                            <div>{t('pipelines.successCount')}{' '}<strong>{pipelineSummaries[pipeline.id].successRuns}</strong></div>
                            <div>{t('pipelines.failedCount')}{' '}<strong>{pipelineSummaries[pipeline.id].failedRuns}</strong></div>
                            <div>{t('pipelines.inFlight')}{' '}<strong>{pipelineSummaries[pipeline.id].inFlightRuns}</strong></div>
                          </div>
                          <div className="mt-2 flex flex-wrap gap-3 text-[11px] text-indigo-900">
                            <span>{t('pipelines.successRate')}{' '}<strong>{Math.round((pipelineSummaries[pipeline.id].successRate || 0) * 100)}%</strong></span>
                            <span>{t('pipelines.avgDuration')}{' '}<strong>{pipelineSummaries[pipeline.id].avgDurationMs != null ? `${pipelineSummaries[pipeline.id].avgDurationMs} ms` : '-'}</strong></span>
                          </div>
                          <div className="mt-2">
                            <div className="text-[11px] text-indigo-800 mb-1">{t('pipelines.trendsBuckets')}</div>
                            <div className="flex items-end gap-1">
                              {pipelineSummaries[pipeline.id].trendBuckets.map((bucket, index) => {
                                const peak = Math.max(...pipelineSummaries[pipeline.id].trendBuckets.map((b) => b.totalRuns || 0), 1);
                                const height = Math.max(6, Math.round((bucket.totalRuns / peak) * 28));
                                return (
                                  <button
                                    key={`${pipeline.id}-bucket-${bucket.bucketStart}`}
                                    title={t('pipelines.totalFailed', { bucketStart: new Date(bucket.bucketStart).toLocaleString(), totalRuns: bucket.totalRuns, failedRuns: bucket.failedRuns })}
                                    onClick={async (e) => {
                                      e.preventDefault();
                                      const range = bucketRangeForSummary(pipelineSummaries[pipeline.id], index);
                                      const filter = {
                                        startedFrom: range.start.toISOString(),
                                        startedTo: range.end.toISOString(),
                                        label: `${range.start.toLocaleTimeString()}-${range.end.toLocaleTimeString()}`,
                                      };
                                      setDetailFiltersByPipeline((prev) => ({ ...prev, [pipeline.id]: filter }));
                                      try {
                                        await loadDetailedPipelineRuns(pipeline.id, filter);
                                      } catch {
                                        showToast(t('pipelines.failedLoadBucketRuns'), 'error');
                                      }
                                    }}
                                    className={`w-2 rounded-xs ${bucket.failedRuns > 0 ? 'bg-red-500' : bucket.inFlightRuns > 0 ? 'bg-amber-400' : bucket.totalRuns > 0 ? 'bg-emerald-500' : 'bg-indigo-200'}`}
                                    style={{ height: `${height}px` }}
                                  />
                                );
                              })}
                            </div>
                          </div>
                          <div className="mt-2 flex flex-wrap gap-2 text-[11px]">
                            <button
                              onClick={async (e) => {
                                e.preventDefault();
                                const next: PipelineRunDetailFilter = {
                                  ...(detailFiltersByPipeline[pipeline.id] || {}),
                                  runStatus: 'FAILED',
                                  label: t('pipelines.failedRuns'),
                                };
                                setDetailFiltersByPipeline((prev) => ({ ...prev, [pipeline.id]: next }));
                                try {
                                  await loadDetailedPipelineRuns(pipeline.id, next);
                                } catch {
                                  showToast(t('pipelines.failedLoadFailedRuns'), 'error');
                                }
                              }}
                              className="px-2 py-0.5 rounded-sm border border-red-300 text-red-700 bg-white"
                            >
                              {t('pipelines.failedOnly')}
                            </button>
                            <button
                              onClick={async (e) => {
                                e.preventDefault();
                                const next: PipelineRunDetailFilter = {
                                  ...(detailFiltersByPipeline[pipeline.id] || {}),
                                  runStatus: 'RUNNING',
                                  label: t('pipelines.runningRuns'),
                                };
                                setDetailFiltersByPipeline((prev) => ({ ...prev, [pipeline.id]: next }));
                                try {
                                  await loadDetailedPipelineRuns(pipeline.id, next);
                                } catch {
                                  showToast(t('pipelines.failedLoadRunningRuns'), 'error');
                                }
                              }}
                              className="px-2 py-0.5 rounded-sm border border-amber-300 text-amber-800 bg-white"
                            >
                              {t('pipelines.runningOnly')}
                            </button>
                            <button
                              onClick={async (e) => {
                                e.preventDefault();
                                setDetailFiltersByPipeline((prev) => {
                                  const next = { ...prev };
                                  delete next[pipeline.id];
                                  return next;
                                });
                                try {
                                  await loadDetailedPipelineRuns(pipeline.id);
                                } catch {
                                  showToast(t('pipelines.failedToClearRunFilters'), 'error');
                                }
                              }}
                              className="px-2 py-0.5 rounded-sm border border-indigo-300 text-indigo-800 bg-white"
                            >
                              {t('pipelines.clearFilters')}
                            </button>
                          </div>
                          {detailFiltersByPipeline[pipeline.id]?.label && (
                            <div className="mt-1 text-[11px] text-indigo-900">
                              {t('pipelines.activeRunFilter2')}{' '}<strong>{detailFiltersByPipeline[pipeline.id].label}</strong>
                            </div>
                          )}
                        </>
                      ) : (
                        <div className="text-[11px] text-indigo-800">{t('pipelines.noSummaryLoadedYet')}</div>
                      )}
                    </div>
                    {(() => {
                      const detailRuns = detailedRunsMap[pipeline.id] ?? runs;
                      return detailRuns.length === 0;
                    })() ? (
                      <p className="text-sm text-gray-500">{t('pipelines.noRunsAvailableYet')}</p>
                    ) : (
                      <>
                        <div className="flex flex-wrap gap-2 mb-3">
                          {(detailedRunsMap[pipeline.id] ?? runs).map((run) => (
                            <button
                              key={run.id}
                              onClick={(e) => {
                                e.preventDefault();
                                setSelectedRunIdByPipeline((prev) => ({ ...prev, [pipeline.id]: run.id }));
                              }}
                              className={`px-2 py-1 text-xs rounded border ${
                                (selectedRunIdByPipeline[pipeline.id] ?? (detailedRunsMap[pipeline.id] ?? runs)[0].id) === run.id
                                  ? 'bg-white border-primary-500 text-primary-700'
                                  : 'bg-gray-100 border-gray-300 text-gray-700'
                              }`}
                            >
                              {run.status} - {new Date(run.startedAt).toLocaleTimeString()}
                            </button>
                          ))}
                        </div>

                        {(() => {
                          const detailRuns = detailedRunsMap[pipeline.id] ?? runs;
                          const selectedRunId = selectedRunIdByPipeline[pipeline.id] ?? detailRuns[0].id;
                          const selectedRun = detailRuns.find((r) => r.id === selectedRunId) ?? detailRuns[0];
                          const resultPayload = (selectedRun.metrics?.result as Record<string, unknown> | undefined) ?? selectedRun.metrics;
                          const alertEvaluation = (selectedRun.alertEvaluation as Record<string, unknown> | undefined)
                            ?? (resultPayload?.alertEvaluation as Record<string, unknown> | undefined);
                          const moduleLogs = selectedRun.moduleLogs ?? (selectedRun.metrics?.moduleLogs as PipelineRun['moduleLogs']);
                          const executionLog = selectedRun.executionLog ?? (selectedRun.metrics?.executionLog as string[] | undefined);
                          return (
                            <div className="text-xs text-gray-700 space-y-2">
                              <div className="flex flex-wrap gap-4">
                                <span>{t('pipelines.status2')}{' '}<strong>{selectedRun.status}</strong></span>
                                <span>{t('pipelines.trigger')}{' '}<strong>{selectedRun.triggerType}</strong></span>
                                {selectedRun.retryOfRunId && (
                                  <span>
                                    {t('pipelines.retryOf')}{' '}<strong>{selectedRun.retryOfRunId.slice(0, 8)}</strong>
                                  </span>
                                )}
                                <span>{t('pipelines.started2')}{' '}<strong>{formatRunTime(selectedRun.startedAt)}</strong></span>
                                <span>{t('pipelines.duration')}{' '}<strong>{selectedRun.durationMs != null ? `${selectedRun.durationMs} ms` : '-'}</strong></span>
                                <button
                                  onClick={(e) => {
                                    e.preventDefault();
                                    void handleRefreshRun(pipeline.id, selectedRun.id);
                                  }}
                                  disabled={refreshingRunId === selectedRun.id}
                                  className="px-2 py-0.5 rounded-sm border border-slate-300 text-slate-700 bg-white"
                                >
                                  {refreshingRunId === selectedRun.id ? t('common.loading') : t('pipelines.refreshRun')}
                                </button>
                                <button
                                  onClick={(e) => {
                                    e.preventDefault();
                                    void handleLoadRunLineage(pipeline.id, selectedRun.id);
                                  }}
                                  disabled={loadingLineageRunId === selectedRun.id}
                                  className="px-2 py-0.5 rounded-sm border border-indigo-200 text-indigo-700 bg-white"
                                >
                                  {loadingLineageRunId === selectedRun.id
                                    ? t('pipelines.loadingLineage')
                                    : t('pipelines.loadLineageD', { lineageFetchModeByRunId: lineageFetchModeByRunId[selectedRun.id] ?? 'SUMMARY', lineageSafeScopePolicyByRunId: (lineageSafeScopePolicyByRunId[selectedRun.id] ?? 'AUTO').toLowerCase(), lineageDirectionByRunId: lineageDirectionByRunId[selectedRun.id] ?? 'both', lineageStatusFilterByRunId: lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL', lineageDepthByRunId: lineageDepthByRunId[selectedRun.id] ?? 20 })}
                                </button>
                                {(selectedRun.status === 'RUNNING' || selectedRun.status === 'PENDING') && (
                                  <button
                                    onClick={(e) => {
                                      e.preventDefault();
                                      void handleCancelRun(pipeline.id, selectedRun.id);
                                    }}
                                    disabled={cancellingRunId === selectedRun.id || !canExecutePipelines}
                                    title={!canExecutePipelines ? t('pipelines.permissionCancelRun') : undefined}
                                    className="px-2 py-0.5 rounded-sm border border-red-300 text-red-700 bg-white"
                                  >
                                    {cancellingRunId === selectedRun.id ? t('common.cancelling') : t('pipelines.cancelRun')}
                                  </button>
                                )}
                                {(selectedRun.status === 'FAILED' || selectedRun.status === 'CANCELLED') && (
                                  <button
                                    onClick={(e) => {
                                      e.preventDefault();
                                      void handleRetryRun(pipeline.id, selectedRun.id);
                                    }}
                                    disabled={retryingRunId === selectedRun.id || !canExecutePipelines}
                                    title={!canExecutePipelines ? t('pipelines.permissionRetryRun') : undefined}
                                    className="px-2 py-0.5 rounded-sm border border-indigo-300 text-indigo-700 bg-white"
                                  >
                                    {retryingRunId === selectedRun.id ? t('common.retrying') : t('pipelines.retryRun')}
                                  </button>
                                )}
                              </div>
                              {lineageByRunId[selectedRun.id] && (
                                <div className="rounded-sm border border-indigo-100 bg-indigo-50 p-2 text-[11px] text-indigo-900">
                                  <div className="font-semibold mb-1">{t('pipelines.retryLineage')}</div>
                                  <div className="mb-2 flex flex-wrap items-center gap-2">
                                    <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white text-indigo-900">{t('pipelines.mode', { lineageFetchModeByRunId: lineageFetchModeByRunId[selectedRun.id] ?? (lineageByRunId[selectedRun.id].includeDetails ? 'DETAILS' : 'SUMMARY') })}</span>
                                    <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white text-indigo-900">{t('pipelines.direction2', { direction: lineageByRunId[selectedRun.id].direction ?? lineageDirectionByRunId[selectedRun.id] ?? 'both' })}</span>
                                    <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white text-indigo-900">{t('pipelines.status3', { lineageStatusFilterByRunId: lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL' })}</span>
                                    <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white text-indigo-900">{t('pipelines.depth', { maxDepth: lineageByRunId[selectedRun.id].maxDepth ?? lineageDepthByRunId[selectedRun.id] ?? lineageByRunId[selectedRun.id].defaultDepth ?? 20 })}</span>
                                    <span className={`px-2 py-0.5 rounded-sm border ${lineageByRunId[selectedRun.id].ancestorsTruncated || lineageByRunId[selectedRun.id].descendantsTruncated ? 'border-amber-300 bg-amber-50 text-amber-900' : 'border-emerald-300 bg-emerald-50 text-emerald-900'}`}>
                                      {lineageByRunId[selectedRun.id].ancestorsTruncated || lineageByRunId[selectedRun.id].descendantsTruncated ? t('pipelines.truncated') : t('pipelines.complete')}
                                    </span>
                                  </div>
                                  {(() => {
                                    const safe = getActiveSafeDefault(pipeline.id, selectedRun.id);
                                    if (!safe) return null;
                                    return (
                                      <div className="mb-2 flex flex-wrap items-center gap-2 text-[11px] text-indigo-800">
                                        <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                          {t('pipelines.safeDefaultsD', { scope: safe.scope.toLowerCase(), mode: safe.mode, depth: safe.depth })}
                                        </span>
                                        {safe.expiresAt && (
                                          <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                            expires: {new Date(safe.expiresAt).toLocaleString()}
                                          </span>
                                        )}
                                        {safe.reason && (
                                          <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                            reason: {safe.reason.toLowerCase().replace(/_/g, ' ')}
                                          </span>
                                        )}
                                        <button
                                          className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                          onClick={(e) => {
                                            e.preventDefault();
                                            void handleLoadRunLineage(
                                              pipeline.id,
                                              selectedRun.id,
                                              safe.depth,
                                              lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                              lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL',
                                              safe.mode
                                            );
                                          }}
                                        >
                                          {t('pipelines.applySafeDefaults')}
                                        </button>
                                        <button
                                          className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                          onClick={(e) => {
                                            e.preventDefault();
                                            refreshSafeDefaultTtl(safe.scope, safe.targetId);
                                          }}
                                        >
                                          {t('pipelines.refreshExpiry')}
                                        </button>
                                        {safe.scope === 'RUN' ? (
                                          <button
                                            className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                            onClick={(e) => {
                                              e.preventDefault();
                                              moveSafeDefaultScope('RUN', selectedRun.id, 'PIPELINE', pipeline.id);
                                            }}
                                          >
                                            {t('pipelines.promoteToPipeline')}
                                          </button>
                                        ) : (
                                          <button
                                            className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                            onClick={(e) => {
                                              e.preventDefault();
                                              moveSafeDefaultScope('PIPELINE', pipeline.id, 'RUN', selectedRun.id);
                                            }}
                                          >
                                            {t('pipelines.copyToRunScope')}
                                          </button>
                                        )}
                                        <button
                                          className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                          onClick={(e) => {
                                            e.preventDefault();
                                            forgetSafeDefault(safe.scope, safe.targetId);
                                          }}
                                        >
                                          {t('pipelines.forget', { scope: safe.scope === 'RUN' ? t('pipelines.thisRun') : t('pipelines.thisPipeline') })}
                                        </button>
                                        {Object.keys(lineageSafeDefaultsByRunId).length > 1 && (
                                          <button
                                            className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                            onClick={(e) => {
                                              e.preventDefault();
                                              clearAllSafeDefaults();
                                            }}
                                          >
                                            {t('pipelines.clearAllSafeDefaults')}
                                          </button>
                                        )}
                                      </div>
                                    );
                                  })()}
                                  <div className="mb-1">
                                    {t('pipelines.ancestorsDescendants', { ancestors: lineageByRunId[selectedRun.id].ancestors.length, ancestorsTotal: lineageByRunId[selectedRun.id].ancestorsTotal ?? lineageByRunId[selectedRun.id].ancestors.length, descendants: lineageByRunId[selectedRun.id].descendants.length, descendantsTotal: lineageByRunId[selectedRun.id].descendantsTotal ?? lineageByRunId[selectedRun.id].descendants.length })}
                                  </div>
                                  <div className="mb-2 flex flex-wrap items-center gap-2 text-[11px]">
                                    <span className="text-indigo-800">
                                      {t('pipelines.estimatedPayloadForNodes', { estimatedPayloadBytes: formatApproxBytes(lineageByRunId[selectedRun.id].estimatedPayloadBytes), estimatedNodesInResponse: lineageByRunId[selectedRun.id].estimatedNodesInResponse ?? (1 + lineageByRunId[selectedRun.id].ancestors.length + lineageByRunId[selectedRun.id].descendants.length) })}
                                    </span>
                                    <span className={`px-2 py-0.5 rounded-sm border ${lineageByRunId[selectedRun.id].estimatedPayloadClass === 'LARGE' ? 'border-amber-300 bg-amber-50 text-amber-900' : lineageByRunId[selectedRun.id].estimatedPayloadClass === 'MEDIUM' ? 'border-sky-300 bg-sky-50 text-sky-900' : 'border-emerald-300 bg-emerald-50 text-emerald-900'}`}>
                                      {(lineageByRunId[selectedRun.id].estimatedPayloadClass || 'SMALL').toLowerCase()}
                                    </span>
                                    {lineageByRunId[selectedRun.id].estimatedPayloadClass === 'LARGE' && (lineageFetchModeByRunId[selectedRun.id] ?? (lineageByRunId[selectedRun.id].includeDetails ? 'DETAILS' : 'SUMMARY')) === 'DETAILS' && (
                                      <button
                                        className="px-2 py-0.5 rounded-sm border border-amber-300 bg-white text-amber-900"
                                        onClick={(e) => {
                                          e.preventDefault();
                                          const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                          void handleLoadRunLineage(
                                            pipeline.id,
                                            selectedRun.id,
                                            currentDepth,
                                            lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                            lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL',
                                            'SUMMARY'
                                          );
                                        }}
                                      >
                                        {t('pipelines.switchToSummaryMode')}
                                      </button>
                                    )}
                                  </div>
                                  <div className="mb-2 flex flex-wrap items-center gap-2 text-[11px] text-indigo-800">
                                    <span>{t('pipelines.serverTiming')}</span>
                                    <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">query {lineageByRunId[selectedRun.id].lineageQueryMs ?? 0} ms</span>
                                    <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">build {lineageByRunId[selectedRun.id].lineageBuildMs ?? 0} ms</span>
                                    <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">total {lineageByRunId[selectedRun.id].lineageTotalMs ?? 0} ms</span>
                                  </div>
                                  {(() => {
                                    const perf = lineagePerfHistoryByRunId[selectedRun.id] ?? [];
                                    const latest = perf[perf.length - 1];
                                    const baseline = perf.length >= 4 ? median(perf.slice(0, -1).map((item) => item.totalMs)) : 0;
                                    const regression = perf.length >= 4 && latest && baseline > 0 && latest.totalMs > baseline * 1.5;
                                    const backendHint = lineageByRunId[selectedRun.id].lineagePerformanceHint;
                                    const showHint = regression || (backendHint && backendHint !== 'NORMAL');
                                    if (!showHint) return null;

                                    return (
                                      <div className="mb-2 rounded-sm border border-amber-300 bg-amber-50 px-2 py-1 text-[11px] text-amber-900">
                                        <div className="mb-1">
                                          {regression
                                            ? t('pipelines.timingRegressionLatestMsVsMedianMs', { totalMs: latest?.totalMs ?? 0, baseline: Math.round(baseline) })
                                            : t('pipelines.performanceHint', { backendHint: (backendHint || 'NORMAL').toLowerCase().replace(/_/g, ' ') })}
                                          {lineageByRunId[selectedRun.id].recommendedAction && lineageByRunId[selectedRun.id].recommendedAction !== 'NONE' && (
                                            <span>{t('pipelines.recommendedAction', { recommendedAction: lineageByRunId[selectedRun.id].recommendedAction?.toLowerCase().replace(/_/g, ' ') })}</span>
                                          )}
                                        </div>
                                        <div className="flex flex-wrap items-center gap-2">
                                          <button
                                            className="px-2 py-0.5 rounded-sm border border-amber-400 bg-white"
                                            onClick={(e) => {
                                              e.preventDefault();
                                              const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                              void handleLoadRunLineage(
                                                pipeline.id,
                                                selectedRun.id,
                                                currentDepth,
                                                lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                                lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL',
                                                'SUMMARY'
                                              );
                                            }}
                                          >
                                            {t('pipelines.useSummaryMode')}
                                          </button>
                                          <button
                                            className="px-2 py-0.5 rounded-sm border border-amber-400 bg-white"
                                            onClick={(e) => {
                                              e.preventDefault();
                                              const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                              const nextDepth = Math.max(lineageByRunId[selectedRun.id].defaultDepth ?? 20, currentDepth - 20);
                                              void handleLoadRunLineage(
                                                pipeline.id,
                                                selectedRun.id,
                                                nextDepth,
                                                lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                                lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL',
                                                lineageFetchModeByRunId[selectedRun.id] ?? 'SUMMARY'
                                              );
                                            }}
                                          >
                                            {t('pipelines.reduceDepth')}
                                          </button>
                                        </div>
                                      </div>
                                    );
                                  })()}
                                  <div className="mb-2 flex flex-wrap items-end gap-2 text-[11px] text-indigo-800">
                                    <span>{t('pipelines.recentLoads')}</span>
                                    <div className="flex items-end gap-1 rounded-sm border border-indigo-200 bg-white px-2 py-1">
                                      {(lineagePerfHistoryByRunId[selectedRun.id] ?? []).map((sample, index, arr) => {
                                        const maxMs = Math.max(1, ...arr.map((item) => item.totalMs || 0));
                                        const maxBytes = Math.max(1, ...arr.map((item) => item.payloadBytes || 0));
                                        const timingHeight = Math.max(2, Math.round((sample.totalMs / maxMs) * 16));
                                        const payloadHeight = Math.max(2, Math.round((sample.payloadBytes / maxBytes) * 16));
                                        return (
                                          <div key={`${selectedRun.id}-lineage-sample-${index}`} className="flex items-end gap-[2px]" title={t('pipelines.loadMs', { index: index + 1, totalMs: sample.totalMs, payloadBytes: formatApproxBytes(sample.payloadBytes) })}>
                                            <span className="w-[3px] rounded-xs bg-indigo-500" style={{ height: `${timingHeight}px` }} />
                                            <span className="w-[3px] rounded-xs bg-sky-400" style={{ height: `${payloadHeight}px` }} />
                                          </div>
                                        );
                                      })}
                                      {(lineagePerfHistoryByRunId[selectedRun.id] ?? []).length === 0 && (
                                        <span className="text-slate-500">{t('pipelines.noHistoryYet')}</span>
                                      )}
                                    </div>
                                    <span className="text-slate-600">{t('pipelines.indigoTiming')}</span>
                                  </div>
                                  <div className="mb-2 flex flex-wrap items-center gap-2">
                                    <span className="text-[11px] text-indigo-800">{t('pipelines.fetchMode2')}</span>
                                    {(['SUMMARY', 'DETAILS'] as const).map((mode) => {
                                      const active = (lineageFetchModeByRunId[selectedRun.id] ?? (lineageByRunId[selectedRun.id].includeDetails ? 'DETAILS' : 'SUMMARY')) === mode;
                                      return (
                                        <button
                                          key={`${selectedRun.id}-lineage-mode-${mode}`}
                                          className={`px-2 py-0.5 rounded-sm border ${active ? 'border-indigo-500 bg-indigo-100 text-indigo-900' : 'border-indigo-300 bg-white text-indigo-800'}`}
                                          onClick={(e) => {
                                            e.preventDefault();
                                            const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                            void handleLoadRunLineage(
                                              pipeline.id,
                                              selectedRun.id,
                                              currentDepth,
                                              lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                              lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL',
                                              mode
                                            );
                                          }}
                                        >
                                          {mode === 'SUMMARY' ? t('pipelines.summaryOnly') : t('pipelines.includeDetails')}
                                        </button>
                                      );
                                    })}
                                  </div>
                                  <div className="mb-2 flex flex-wrap items-center gap-2">
                                    <span className="text-[11px] text-indigo-800">{t('pipelines.safeScopePolicy2')}</span>
                                    {(['AUTO', 'RUN', 'PIPELINE'] as const).map((policy) => {
                                      const active = (lineageSafeScopePolicyByRunId[selectedRun.id] ?? (lineageByRunId[selectedRun.id].safeScopePolicy ?? 'AUTO')) === policy;
                                      return (
                                        <button
                                          key={`${selectedRun.id}-lineage-safe-policy-${policy}`}
                                          className={`px-2 py-0.5 rounded-sm border ${active ? 'border-indigo-500 bg-indigo-100 text-indigo-900' : 'border-indigo-300 bg-white text-indigo-800'}`}
                                          onClick={(e) => {
                                            e.preventDefault();
                                            const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                            void handleLoadRunLineage(
                                              pipeline.id,
                                              selectedRun.id,
                                              currentDepth,
                                              lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                              lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL',
                                              lineageFetchModeByRunId[selectedRun.id] ?? 'SUMMARY',
                                              policy
                                            );
                                          }}
                                        >
                                          {policy.toLowerCase()}
                                        </button>
                                      );
                                    })}
                                  </div>
                                  <div className="mb-2 flex flex-wrap items-center gap-2 text-[11px] text-indigo-800">
                                    <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                      {t('pipelines.tenantDefaultsDCapD', { defaultFetchMode: tenantLineageDefaults.defaultFetchMode, defaultDepth: tenantLineageDefaults.defaultDepth, maxDepthCap: tenantLineageDefaults.maxDepthCap, safeScopePolicy: tenantLineageDefaults.safeScopePolicy.toLowerCase() })}
                                    </span>
                                    <span className={`px-2 py-0.5 rounded-sm border ${tenantDefaultsPollStatus === 'OFFLINE' ? 'border-red-300 bg-red-50 text-red-800' : tenantDefaultsPollStatus === 'STALE' ? 'border-amber-300 bg-amber-50 text-amber-900' : tenantDefaultsPollStatus === 'FRESH' ? 'border-emerald-300 bg-emerald-50 text-emerald-900' : 'border-slate-300 bg-slate-50 text-slate-700'}`}>
                                      {t('pipelines.poll2', { tenantDefaultsPollStatus: tenantDefaultsPollStatus.toLowerCase() })}
                                    </span>
                                    {tenantDefaultsPollCheckedAt && (
                                      <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                        {t('pipelines.checked2', { tenantDefaultsPollCheckedAt: new Date(tenantDefaultsPollCheckedAt).toLocaleTimeString() })}
                                      </span>
                                    )}
                                    {tenantDefaultsPollOfflineFailures > 0 && (
                                      <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                        {t('pipelines.offlineRetries2', { tenantDefaultsPollOfflineFailures })}
                                      </span>
                                    )}
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      disabled={checkingTenantDefaultsNow || Date.now() < tenantDefaultsPollCooldownUntil || !tenantId}
                                      onClick={(e) => {
                                        e.preventDefault();
                                        void checkTenantDefaultsNow();
                                      }}
                                    >
                                      {checkingTenantDefaultsNow ? t('common.checking') : t('pipelines.checkNow')}
                                    </button>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        setShowTenantPollDebug((prev) => !prev);
                                      }}
                                    >
                                      {showTenantPollDebug ? t('pipelines.hidePollDetails') : t('pipelines.pollDetails')}
                                    </button>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        void copyTenantDefaultsDiagnostics(pipeline.id, selectedRun.id);
                                      }}
                                    >
                                      {t('common.copyDiagnostics')}
                                    </button>
                                    {tenantDefaultsStaleLatest && (
                                      <>
                                        <span className="px-2 py-0.5 rounded-sm border border-amber-300 bg-amber-50 text-amber-900">
                                          {t('pipelines.defaultsMayBeStale')}
                                        </span>
                                        <button
                                          className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                          onClick={(e) => {
                                            e.preventDefault();
                                            setTenantLineageDefaults(tenantDefaultsStaleLatest);
                                            setTenantDefaultsStaleLatest(null);
                                            setTenantDefaultsPollStatus('FRESH');
                                            setTenantDefaultsPollCheckedAt(new Date().toISOString());
                                            showToast(t('pipelines.loadedLatestTenantDefaults'), 'success');
                                          }}
                                        >
                                          {t('pipelines.refreshLatest')}
                                        </button>
                                        <button
                                          className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                          onClick={(e) => {
                                            e.preventDefault();
                                            const depth = lineageDepthByRunId[selectedRun.id] ?? tenantLineageDefaults.defaultDepth ?? 20;
                                            const pending: TenantLineageDefaultsConfig = {
                                              safeScopePolicy: lineageSafeScopePolicyByRunId[selectedRun.id] ?? tenantLineageDefaults.safeScopePolicy ?? 'AUTO',
                                              defaultFetchMode: lineageFetchModeByRunId[selectedRun.id] ?? tenantLineageDefaults.defaultFetchMode ?? 'SUMMARY',
                                              defaultDepth: depth,
                                              maxDepthCap: Math.max(20, Math.min(200, Math.max(depth, tenantLineageDefaults.maxDepthCap ?? 200))),
                                            };
                                            setTenantDefaultsConflict(buildTenantDefaultsConflict(pipeline.id, selectedRun.id, pending, tenantDefaultsStaleLatest));
                                          }}
                                        >
                                          {t('pipelines.resolveNow')}
                                        </button>
                                      </>
                                    )}
                                    {tenantId && tenantDefaultsConflictTelemetry[tenantId] && (
                                      <>
                                        <span className="px-2 py-0.5 rounded-sm border border-amber-300 bg-amber-50 text-amber-900">
                                          {t('pipelines.conflictsThisSession', { number: tenantDefaultsConflictTelemetry[tenantId].count })}
                                        </span>
                                        {tenantDefaultsConflictTelemetry[tenantId].lastConflictAt && (
                                          <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                            {t('pipelines.last3', { lastConflictAt: new Date(tenantDefaultsConflictTelemetry[tenantId].lastConflictAt as string).toLocaleString() })}
                                          </span>
                                        )}
                                        <button
                                          className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                          onClick={(e) => {
                                            e.preventDefault();
                                            if (!tenantId) return;
                                            clearTenantDefaultsConflictTelemetry(tenantId);
                                          }}
                                        >
                                          {t('pipelines.clearConflictStats')}
                                        </button>
                                      </>
                                    )}
                                    {tenantDefaultsDiagnostics && (
                                      <>
                                        <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                          200/304: {tenantDefaultsDiagnostics.get200Count}/{tenantDefaultsDiagnostics.get304Count}
                                        </span>
                                        <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                          {t('pipelines.conflicts2', { patchConflictCount: tenantDefaultsDiagnostics.patchConflictCount, patchSuccessCount: tenantDefaultsDiagnostics.patchSuccessCount + tenantDefaultsDiagnostics.patchConflictCount })}
                                        </span>
                                        <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                          {t('pipelines.resets', { resetCount: tenantDefaultsDiagnostics.resetCount ?? 0 })}
                                        </span>
                                        {tenantDefaultsDiagnostics.lastResetAt && (
                                          <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                            {t('pipelines.lastReset2', { lastResetAt: new Date(tenantDefaultsDiagnostics.lastResetAt).toLocaleString() })}
                                          </span>
                                        )}
                                        {tenantDefaultsDiagnostics.windows?.h1 && (
                                          <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                            {t('pipelines.n1h200304Conf', { get200Count: tenantDefaultsDiagnostics.windows.h1.get200Count, get304Count: tenantDefaultsDiagnostics.windows.h1.get304Count, patchConflictRate: (tenantDefaultsDiagnostics.windows.h1.patchConflictRate * 100).toFixed(0) })}
                                          </span>
                                        )}
                                        {tenantDefaultsDiagnostics.windows?.h24 && (
                                          <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                            {t('pipelines.n24h200304Conf', { get200Count: tenantDefaultsDiagnostics.windows.h24.get200Count, get304Count: tenantDefaultsDiagnostics.windows.h24.get304Count, patchConflictRate: (tenantDefaultsDiagnostics.windows.h24.patchConflictRate * 100).toFixed(0) })}
                                          </span>
                                        )}
                                        {tenantDefaultsDiagnostics.advisory && (
                                          <span className={`px-2 py-0.5 rounded-sm border ${tenantDefaultsDiagnostics.advisory.health === 'HOT' ? 'border-red-300 bg-red-50 text-red-900' : tenantDefaultsDiagnostics.advisory.health === 'WATCH' ? 'border-amber-300 bg-amber-50 text-amber-900' : 'border-emerald-300 bg-emerald-50 text-emerald-900'}`}>
                                            {t('pipelines.advisory2', { health: tenantDefaultsDiagnostics.advisory.health, reasons: tenantDefaultsDiagnostics.advisory.reasons.length === 0 ? t('pipelines.noSignals') : tenantDefaultsDiagnostics.advisory.reasons.join(', ') })}
                                          </span>
                                        )}
                                        {tenantDefaultsDiagnostics.advisory && tenantDefaultsDiagnostics.advisory.recommendedActions[0] !== 'NONE' && (
                                          <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                            {t('pipelines.suggested2', { recommendedActions: tenantDefaultsDiagnostics.advisory.recommendedActions.join(', ') })}
                                          </span>
                                        )}
                                        {tenantDefaultsDiagnostics.advisory?.policy && (
                                          <span className="px-2 py-0.5 rounded-sm border border-indigo-200 bg-white">
                                            {t('pipelines.policyWatchHot', { conflictWatchRate: (tenantDefaultsDiagnostics.advisory.policy.conflictWatchRate * 100).toFixed(0), conflictHotRate: (tenantDefaultsDiagnostics.advisory.policy.conflictHotRate * 100).toFixed(0) })}
                                          </span>
                                        )}
                                      </>
                                    )}
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      disabled={loadingTenantDefaultsDiagnostics || !tenantId}
                                      onClick={(e) => {
                                        e.preventDefault();
                                        if (!tenantId) return;
                                        void refreshTenantDefaultsDiagnostics(tenantId);
                                      }}
                                    >
                                      {loadingTenantDefaultsDiagnostics ? t('pipelines.refreshingMetrics') : t('pipelines.refreshMetrics')}
                                    </button>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      disabled={resettingTenantDefaultsDiagnostics || !tenantId}
                                      onClick={(e) => {
                                        e.preventDefault();
                                        setShowTenantDefaultsResetConfirm(true);
                                      }}
                                    >
                                      {t('pipelines.resetMetrics')}
                                    </button>
                                    {showTenantDefaultsResetConfirm && (
                                      <div className="w-full mt-2 p-3 rounded-sm border border-amber-300 bg-amber-50">
                                        <p className="text-xs text-amber-900 mb-2">
                                          {t('pipelines.resetAllLineageDiagnosticsCounters')}
                                        </p>
                                        <label className="text-xs text-amber-800 block mb-2">
                                          {t('pipelines.reasonOptional2')}
                                          <input
                                            type="text"
                                            className="input mt-1 w-full"
                                            placeholder={t('pipelines.resetReasonPlaceholder')}
                                            value={tenantDefaultsResetReason}
                                            onChange={(e) => setTenantDefaultsResetReason(e.target.value)}
                                          />
                                        </label>
                                        <div className="flex gap-2">
                                          <button
                                            className="px-2 py-1 rounded-sm border border-amber-400 bg-white text-amber-800 text-xs"
                                            disabled={resettingTenantDefaultsDiagnostics}
                                            onClick={() => { setShowTenantDefaultsResetConfirm(false); setTenantDefaultsResetReason(''); }}
                                          >
                                            {t('common.cancel')}
                                          </button>
                                          <button
                                            className="px-2 py-1 rounded-sm border border-amber-500 bg-amber-100 text-amber-900 text-xs"
                                            disabled={resettingTenantDefaultsDiagnostics || !tenantId}
                                            onClick={(e) => {
                                              e.preventDefault();
                                              if (!tenantId) return;
                                              void resetTenantDefaultsDiagnostics(tenantId);
                                            }}
                                          >
                                            {resettingTenantDefaultsDiagnostics ? t('common.resetting') : t('pipelines.confirmReset')}
                                          </button>
                                        </div>
                                      </div>
                                    )}
                                    {canManageTenantSettings && (
                                      <button
                                        disabled={savingTenantLineageDefaults}
                                        className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                        onClick={(e) => {
                                          e.preventDefault();
                                          void saveTenantLineageDefaultsFromCurrent(pipeline.id, selectedRun.id);
                                        }}
                                      >
                                        {savingTenantLineageDefaults ? t('pipelines.savingTenantDefaults') : t('pipelines.saveCurrentAsTenantDefaults')}
                                      </button>
                                    )}
                                  </div>
                                  {showTenantPollDebug && (
                                    <div className="mb-2 flex flex-wrap items-center gap-3 text-[11px] text-indigo-900 rounded-sm border border-indigo-200 bg-white px-2 py-1">
                                      <span>{t('pipelines.intervalS', { tenantDefaultsPollIntervalMs: Math.round(tenantDefaultsPollIntervalMs / 1000) })}</span>
                                      <span>{t('pipelines.offlineRetries2', { tenantDefaultsPollOfflineFailures })}</span>
                                      <span>
                                        {t('pipelines.pause2', { tenantDefaultsPollPausedUntil: tenantDefaultsPollPausedUntil > Date.now() ? t('pipelines.until2', { tenantDefaultsPollPausedUntil: new Date(tenantDefaultsPollPausedUntil).toLocaleTimeString() }) : 'active' })}
                                      </span>
                                      <span>
                                        {t('pipelines.checkCooldown2', { tenantDefaultsPollCooldownUntil: tenantDefaultsPollCooldownUntil > Date.now() ? `${Math.ceil((tenantDefaultsPollCooldownUntil - Date.now()) / 1000)}s` : 'ready' })}
                                      </span>
                                    </div>
                                  )}
                                  <div className="mb-2 flex flex-wrap items-center gap-2">
                                    <span className="text-[11px] text-indigo-800">{t('pipelines.direction3')}</span>
                                    {(['both', 'ancestors', 'descendants'] as const).map((option) => {
                                      const active = (lineageByRunId[selectedRun.id].direction ?? lineageDirectionByRunId[selectedRun.id] ?? 'both') === option;
                                      return (
                                        <button
                                          key={`${selectedRun.id}-lineage-direction-${option}`}
                                          className={`px-2 py-0.5 rounded-sm border ${active ? 'border-indigo-500 bg-indigo-100 text-indigo-900' : 'border-indigo-300 bg-white text-indigo-800'}`}
                                          onClick={(e) => {
                                            e.preventDefault();
                                            const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                            void handleLoadRunLineage(
                                              pipeline.id,
                                              selectedRun.id,
                                              currentDepth,
                                              option,
                                              lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL'
                                            );
                                          }}
                                        >
                                          {option}
                                        </button>
                                      );
                                    })}
                                  </div>
                                  <div className="mb-2 flex flex-wrap items-center gap-2">
                                    <span className="text-[11px] text-indigo-800">{t('pipelines.status2')}</span>
                                    {LINEAGE_STATUS_OPTIONS.map((option) => {
                                      const active = (lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL') === option;
                                      const statusCount = option === 'ALL'
                                        ? (lineageByRunId[selectedRun.id].ancestorsTotal ?? lineageByRunId[selectedRun.id].ancestors.length)
                                          + (lineageByRunId[selectedRun.id].descendantsTotal ?? lineageByRunId[selectedRun.id].descendants.length)
                                        : option === 'INFLIGHT'
                                          ? (lineageByRunId[selectedRun.id].ancestorsStatusCounts?.RUNNING ?? 0)
                                            + (lineageByRunId[selectedRun.id].ancestorsStatusCounts?.PENDING ?? 0)
                                            + (lineageByRunId[selectedRun.id].descendantsStatusCounts?.RUNNING ?? 0)
                                            + (lineageByRunId[selectedRun.id].descendantsStatusCounts?.PENDING ?? 0)
                                        : option === 'TERMINAL'
                                          ? (lineageByRunId[selectedRun.id].ancestorsStatusCounts?.SUCCESS ?? 0)
                                            + (lineageByRunId[selectedRun.id].ancestorsStatusCounts?.FAILED ?? 0)
                                            + (lineageByRunId[selectedRun.id].ancestorsStatusCounts?.CANCELLED ?? 0)
                                            + (lineageByRunId[selectedRun.id].descendantsStatusCounts?.SUCCESS ?? 0)
                                            + (lineageByRunId[selectedRun.id].descendantsStatusCounts?.FAILED ?? 0)
                                            + (lineageByRunId[selectedRun.id].descendantsStatusCounts?.CANCELLED ?? 0)
                                        : (lineageByRunId[selectedRun.id].ancestorsStatusCounts?.[option] ?? 0)
                                          + (lineageByRunId[selectedRun.id].descendantsStatusCounts?.[option] ?? 0);
                                      const disabled = option !== 'ALL' && statusCount === 0;
                                      return (
                                        <button
                                          key={`${selectedRun.id}-lineage-status-${option}`}
                                          disabled={disabled}
                                          className={`px-2 py-0.5 rounded-sm border ${active ? 'border-indigo-500 bg-indigo-100 text-indigo-900' : 'border-indigo-300 bg-white text-indigo-800'} ${disabled ? 'opacity-50 cursor-not-allowed' : ''}`}
                                          onClick={(e) => {
                                            e.preventDefault();
                                            if (disabled) return;
                                            const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                            void handleLoadRunLineage(
                                              pipeline.id,
                                              selectedRun.id,
                                              currentDepth,
                                              lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                              option
                                            );
                                          }}
                                        >
                                          {`${option} (${statusCount})`}
                                        </button>
                                      );
                                    })}
                                  </div>
                                  <div className="mb-2 flex flex-wrap items-center gap-2 text-[11px]">
                                    <span className="text-indigo-800">{t('pipelines.quickPresets2')}</span>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                        void handleLoadRunLineage(
                                          pipeline.id,
                                          selectedRun.id,
                                          currentDepth,
                                          lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                          'FAILED'
                                        );
                                      }}
                                    >
                                      {t('pipelines.failuresOnly')}
                                    </button>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                        void handleLoadRunLineage(
                                          pipeline.id,
                                          selectedRun.id,
                                          currentDepth,
                                          lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                          'INFLIGHT'
                                        );
                                      }}
                                    >
                                      {t('pipelines.inFlightOnly')}
                                    </button>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                        void handleLoadRunLineage(
                                          pipeline.id,
                                          selectedRun.id,
                                          currentDepth,
                                          lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                          'TERMINAL'
                                        );
                                      }}
                                    >
                                      {t('pipelines.completedOnly')}
                                    </button>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                        void handleLoadRunLineage(
                                          pipeline.id,
                                          selectedRun.id,
                                          currentDepth,
                                          lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                          'ALL'
                                        );
                                      }}
                                    >
                                      {t('pipelines.clearStatusFilter')}
                                    </button>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        void copyLineageLink(pipeline.id, selectedRun.id);
                                      }}
                                    >
                                      {t('pipelines.copyLineageLink')}
                                    </button>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        void resetLineageView(pipeline.id, selectedRun.id);
                                      }}
                                    >
                                      {t('pipelines.resetLineageView')}
                                    </button>
                                  </div>
                                  <div className="mb-2 flex flex-wrap gap-2">
                                    <span className={`px-2 py-0.5 rounded-sm border ${(lineageByRunId[selectedRun.id].rootRunInView ?? false) ? 'border-emerald-300 bg-emerald-50 text-emerald-900' : 'border-amber-300 bg-amber-50 text-amber-900'}`}>
                                      {t('pipelines.root', { rootRunInView: (lineageByRunId[selectedRun.id].rootRunInView ?? false) ? 'loaded' : t('pipelines.hiddenByFilters') })}
                                    </span>
                                    <span className={`px-2 py-0.5 rounded-sm border ${(lineageByRunId[selectedRun.id].latestDescendantRunInView ?? false) ? 'border-emerald-300 bg-emerald-50 text-emerald-900' : 'border-amber-300 bg-amber-50 text-amber-900'}`}>
                                      {t('pipelines.latestRetry', { latestDescendantRunInView: (lineageByRunId[selectedRun.id].latestDescendantRunInView ?? false) ? 'loaded' : t('pipelines.hiddenOrUnavailable') })}
                                    </span>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        const rootId = lineageByRunId[selectedRun.id].rootRunId;
                                        if (!rootId) return;
                                        const rootRun = lineageByRunId[selectedRun.id].ancestors.find((item) => item.id === rootId);
                                        void focusLineageTargetRun(
                                          pipeline.id,
                                          rootId,
                                          (lineageFetchModeByRunId[selectedRun.id] ?? 'SUMMARY') === 'DETAILS',
                                          rootRun
                                        );
                                      }}
                                      disabled={!lineageByRunId[selectedRun.id].rootRunId}
                                      title={!lineageByRunId[selectedRun.id].rootRunId ? t('pipelines.rootUnavailable') : undefined}
                                    >
                                      {t('pipelines.goToRoot')}
                                    </button>
                                    <button
                                      className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        const latestId = lineageByRunId[selectedRun.id].latestDescendantRunId;
                                        if (!latestId) return;
                                        const latestRun = lineageByRunId[selectedRun.id].descendants.find((item) => item.id === latestId);
                                        void focusLineageTargetRun(
                                          pipeline.id,
                                          latestId,
                                          (lineageFetchModeByRunId[selectedRun.id] ?? 'SUMMARY') === 'DETAILS',
                                          latestRun
                                        );
                                      }}
                                      disabled={!lineageByRunId[selectedRun.id].latestDescendantRunId}
                                      title={!lineageByRunId[selectedRun.id].latestDescendantRunId ? t('pipelines.latestRetryUnavailable') : undefined}
                                    >
                                      {t('pipelines.goToLatestRetry')}
                                    </button>
                                  </div>
                                  {(lineageByRunId[selectedRun.id].ancestorsTruncated || lineageByRunId[selectedRun.id].descendantsTruncated) && (
                                    <div className="mb-2 flex items-center gap-2">
                                      <span className="text-xs text-indigo-800">{t('pipelines.lineageTruncatedAtDepth', { maxDepth: lineageByRunId[selectedRun.id].maxDepth ?? lineageDepthByRunId[selectedRun.id] ?? 20 })}</span>
                                      <button
                                        className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                        onClick={(e) => {
                                          e.preventDefault();
                                          const currentDepth = lineageDepthByRunId[selectedRun.id] ?? 20;
                                          const maxDepthCap = tenantLineageDefaults.maxDepthCap ?? 200;
                                          const nextDepth = Math.min(
                                            maxDepthCap,
                                            lineageByRunId[selectedRun.id].nextRecommendedDepth ?? Math.min(maxDepthCap, currentDepth + 20)
                                          );
                                          void handleLoadRunLineage(
                                            pipeline.id,
                                            selectedRun.id,
                                            nextDepth,
                                            lineageDirectionByRunId[selectedRun.id] ?? 'both',
                                            lineageStatusFilterByRunId[selectedRun.id] ?? 'ALL'
                                          );
                                        }}
                                      >
                                        {t('pipelines.loadToD', { maxDepthCap: Math.min(
                                          tenantLineageDefaults.maxDepthCap ?? 200,
                                          lineageByRunId[selectedRun.id].nextRecommendedDepth ?? Math.min(tenantLineageDefaults.maxDepthCap ?? 200, (lineageDepthByRunId[selectedRun.id] ?? 20) + 20)
                                        ) })}
                                      </button>
                                    </div>
                                  )}
                                  <div className="flex flex-wrap gap-2">
                                    {lineageByRunId[selectedRun.id].ancestors.map((run) => (
                                      <button
                                        key={`ancestor-${run.id}`}
                                        onClick={(e) => {
                                          e.preventDefault();
                                          setDetailedRunsMap((prev) => {
                                            const existing = prev[pipeline.id] ?? [];
                                            if (existing.some((item) => item.id === run.id)) return prev;
                                            return { ...prev, [pipeline.id]: [{ ...run, metrics: run.metrics ?? {} }, ...existing] };
                                          });
                                          setSelectedRunIdByPipeline((prev) => ({ ...prev, [pipeline.id]: run.id }));
                                        }}
                                        className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      >
                                        {t('pipelines.ancestorD', { id: run.id.slice(0, 6), lineageDepth: run.lineageDepth ?? -1 })}
                                      </button>
                                    ))}
                                    {lineageByRunId[selectedRun.id].descendants.map((run) => (
                                      <button
                                        key={`descendant-${run.id}`}
                                        onClick={(e) => {
                                          e.preventDefault();
                                          setDetailedRunsMap((prev) => {
                                            const existing = prev[pipeline.id] ?? [];
                                            if (existing.some((item) => item.id === run.id)) return prev;
                                            return { ...prev, [pipeline.id]: [{ ...run, metrics: run.metrics ?? {} }, ...existing] };
                                          });
                                          setSelectedRunIdByPipeline((prev) => ({ ...prev, [pipeline.id]: run.id }));
                                        }}
                                        className="px-2 py-0.5 rounded-sm border border-indigo-300 bg-white"
                                      >
                                        {t('pipelines.descendant', { id: run.id.slice(0, 6), lineageDepth: run.lineageDepth ?? 1 })}
                                      </button>
                                    ))}
                                  </div>
                                </div>
                              )}
                              {alertEvaluation && (
                                <div className="flex flex-wrap gap-4 text-amber-800">
                                  <span>{t('pipelines.rules2')}{' '}<strong>{String(alertEvaluation.evaluatedRules ?? 0)}</strong></span>
                                  <span>{t('pipelines.matched2')}{' '}<strong>{String(alertEvaluation.matchedRules ?? 0)}</strong></span>
                                  <span>{t('pipelines.alerts3')}{' '}<strong>{String(alertEvaluation.firedAlerts ?? selectedRun.alertsFired ?? 0)}</strong></span>
                                  <span>{t('pipelines.cooldown2')}{' '}<strong>{String(alertEvaluation.cooldownSkipped ?? 0)}</strong></span>
                                </div>
                              )}
                              {selectedRun.errorMessage && (
                                <div className="text-red-700">{t('pipelines.error2', { errorMessage: selectedRun.errorMessage })}</div>
                              )}
                              {Array.isArray(executionLog) && executionLog.length > 0 && (
                                <div>
                                  <div className="font-semibold text-gray-800 mb-1">{t('pipelines.executionTimeline')}</div>
                                  <pre className="mt-1 max-h-28 overflow-auto rounded-sm bg-white border border-gray-200 p-2 text-[11px] text-gray-700">{executionLog.join('\n')}</pre>
                                </div>
                              )}
                              {Array.isArray(moduleLogs) && moduleLogs.length > 0 && (
                                <div className="space-y-2">
                                  <div className="font-semibold text-gray-800">{t('pipelines.moduleLogs')}</div>
                                  {moduleLogs.map((moduleLog, index) => (
                                    <div key={`${selectedRun.id}-log-${index}`} className="rounded-sm border border-gray-200 bg-white p-2">
                                      <div className="flex flex-wrap gap-3 mb-1 text-[11px]">
                                        <span>{t('pipelines.stage')}{' '}<strong>{moduleLog.stage}</strong></span>
                                        {moduleLog.order != null && <span>{t('pipelines.order')}{' '}<strong>{moduleLog.order}</strong></span>}
                                        <span>{t('pipelines.module')}{' '}<strong>{moduleLog.moduleName || moduleLog.moduleVersionId || 'unknown'}</strong></span>
                                        <span>{t('pipelines.status2')}{' '}<strong>{moduleLog.success === false ? 'FAILED' : 'SUCCESS'}</strong></span>
                                        {moduleLog.durationMs != null && <span>{t('pipelines.duration')}{' '}<strong>{moduleLog.durationMs} ms</strong></span>}
                                        {moduleLog.exitCode != null && <span>{t('pipelines.exit')}{' '}<strong>{moduleLog.exitCode}</strong></span>}
                                      </div>
                                      {moduleLog.connector && (
                                        <div className="mb-2 rounded-sm border border-blue-100 bg-blue-50 px-2 py-1 text-[11px] text-blue-900">
                                          <span className="mr-3">{t('pipelines.connector')}{' '}<strong>{moduleLog.connector.name || moduleLog.connector.id || 'unknown'}</strong></span>
                                          {moduleLog.connector.connectorType && <span className="mr-3">{t('pipelines.type')}{' '}<strong>{moduleLog.connector.connectorType}</strong></span>}
                                          {moduleLog.connector.direction && <span className="mr-3">{t('pipelines.direction3')}{' '}<strong>{moduleLog.connector.direction}</strong></span>}
                                          {moduleLog.connector.topic && <span className="mr-3">Topic: <strong>{moduleLog.connector.topic}</strong></span>}
                                          {moduleLog.connector.username && <span>{t('pipelines.user')}{' '}<strong>{moduleLog.connector.username}</strong></span>}
                                        </div>
                                      )}
                                      {moduleLog.error && <div className="text-red-700 mb-1">{t('pipelines.error3', { error: moduleLog.error })}</div>}
                                      <div className="grid grid-cols-1 md:grid-cols-2 gap-2">
                                        <div>
                                          <div className="font-medium text-gray-700 mb-1">stdout</div>
                                          <pre className="max-h-32 overflow-auto rounded-sm bg-gray-50 border border-gray-200 p-2 text-[11px] text-gray-700 whitespace-pre-wrap">{moduleLog.stdout || '(empty)'}</pre>
                                        </div>
                                        <div>
                                          <div className="font-medium text-gray-700 mb-1">stderr</div>
                                          <pre className="max-h-32 overflow-auto rounded-sm bg-gray-50 border border-gray-200 p-2 text-[11px] text-gray-700 whitespace-pre-wrap">{moduleLog.stderr || '(empty)'}</pre>
                                        </div>
                                      </div>
                                    </div>
                                  ))}
                                </div>
                              )}
                              <pre className="mt-2 max-h-40 overflow-auto rounded-sm bg-white border border-gray-200 p-2 text-[11px] text-gray-700">
                                {JSON.stringify(resultPayload, null, 2)}
                              </pre>
                            </div>
                          );
                        })()}
                      </>
                    )}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      ) : (
        <div className="card text-center py-12">
          <p className="text-gray-500 mb-4">
            {pipelines.length > 0 ? t('pipelines.noPipelinesMatchFilter') : t('pipelines.noPipelinesYet')}
          </p>
          {pipelines.length === 0 && (
            <button
              onClick={() => setShowCreateModal(true)}
              className="btn-primary"
              disabled={!canWritePipelines}
              title={!canWritePipelines ? t('pipelines.permissionCreatePipeline') : undefined}
            >
              {t('pipelines.createYourFirstPipeline')}
            </button>
          )}
        </div>
      )}

      {tenantDefaultsConflict && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-lg p-6 max-w-2xl w-full max-h-[90vh] overflow-y-auto">
            <h2 className="text-xl font-bold mb-2">{t('pipelines.tenantDefaultsConflict')}</h2>
            <p className="text-sm text-gray-600 mb-4">
              {t('pipelines.anotherUserUpdatedDefaults')}
            </p>
            <div className="space-y-2 mb-4 max-h-80 overflow-auto pr-1">
              {TENANT_LINEAGE_FIELDS.map((field) => (
                <div key={`tenant-defaults-conflict-${field}`} className="border border-gray-200 rounded-sm p-2">
                  <div className="text-xs font-semibold text-gray-700 mb-1">{field}</div>
                  <div className="text-xs text-gray-600 mb-2">
                    <span className="mr-3">{t('pipelines.latest2', { latest: String(tenantDefaultsConflict.latest[field]) })}</span>
                    <span>{t('pipelines.mine2', { pending: String(tenantDefaultsConflict.pending[field]) })}</span>
                  </div>
                  <div className="flex gap-2">
                    <button
                      className={`px-2 py-0.5 rounded-sm border ${tenantDefaultsConflict.mergeChoice[field] === 'LATEST' ? 'border-indigo-500 bg-indigo-100 text-indigo-900' : 'border-gray-300 bg-white text-gray-700'}`}
                      onClick={() => setTenantDefaultsConflict((prev) => prev ? ({ ...prev, mergeChoice: { ...prev.mergeChoice, [field]: 'LATEST' } }) : prev)}
                    >
                      {t('pipelines.useLatest')}
                    </button>
                    <button
                      className={`px-2 py-0.5 rounded-sm border ${tenantDefaultsConflict.mergeChoice[field] === 'MINE' ? 'border-indigo-500 bg-indigo-100 text-indigo-900' : 'border-gray-300 bg-white text-gray-700'}`}
                      onClick={() => setTenantDefaultsConflict((prev) => prev ? ({ ...prev, mergeChoice: { ...prev.mergeChoice, [field]: 'MINE' } }) : prev)}
                    >
                      {t('pipelines.useMine')}
                    </button>
                  </div>
                </div>
              ))}
            </div>
            <div className="flex justify-end gap-2">
              <button
                type="button"
                onClick={() => setTenantDefaultsConflict(null)}
                className="px-4 py-2 border border-gray-300 rounded-md text-gray-700 hover:bg-gray-50"
              >
                {t('common.close')}
              </button>
              <button
                type="button"
                onClick={resolveTenantDefaultsConflictUseLatest}
                className="px-4 py-2 border border-gray-300 rounded-md text-gray-700 hover:bg-gray-50"
              >
                {t('pipelines.useLatest2')}
              </button>
              <button
                type="button"
                disabled={savingTenantLineageDefaults}
                onClick={() => { void resolveTenantDefaultsConflictReapplyMine(); }}
                className="px-4 py-2 border border-gray-300 rounded-md text-gray-700 hover:bg-gray-50"
              >
                {t('pipelines.reapplyMine')}
              </button>
              <button
                type="button"
                disabled={savingTenantLineageDefaults}
                onClick={() => { void resolveTenantDefaultsConflictSaveMerged(); }}
                className="btn-primary"
              >
                {t('pipelines.mergeAndSave')}
              </button>
            </div>
          </div>
        </div>
      )}

      {showCreateModal && canWritePipelines && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-lg p-6 max-w-md w-full max-h-[90vh] overflow-y-auto">
            <h2 className="text-xl font-bold mb-4">{t('pipelines.createPipeline')}</h2>
            <form onSubmit={handleCreatePipeline}>
              <div className="mb-4">
                <label className="block text-sm font-medium text-gray-700 mb-1">{t('common.name')}</label>
                <input
                  type="text"
                  value={newPipelineName}
                  onChange={(e) => setNewPipelineName(e.target.value)}
                  className="input w-full"
                  required
                  autoFocus
                />
              </div>
              <div className="mb-4">
                <label className="block text-sm font-medium text-gray-700 mb-1">{t('common.description')}</label>
                <textarea
                  value={newPipelineDescription}
                  onChange={(e) => setNewPipelineDescription(e.target.value)}
                  className="input w-full"
                  rows={3}
                />
              </div>
              <div className="flex justify-end space-x-2">
                <button
                  type="button"
                  onClick={() => setShowCreateModal(false)}
                  className="px-4 py-2 border border-gray-300 rounded-md text-gray-700 hover:bg-gray-50"
                >
                  {t('common.cancel')}
                </button>
                <button type="submit" disabled={creating} className="btn-primary">
                  {creating ? t('pipelines.creating') : t('common.create')}
                </button>
              </div>
            </form>
          </div>
        </div>
      )}
    </div>
  );
}
