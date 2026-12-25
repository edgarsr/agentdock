import { useAdapterUsage } from '../../hooks/useAdapterUsage';
import { UsageMetricRow, usageRowsClassName } from './shared/UsageMetricRow';
import { clampPercent } from './shared/quotaVisuals';
import { formatResetAt, hasDisplayableQuotaReset } from './shared/formatResetAt';

const AGENT_ID = 'grok-build';

interface GrokUsageData {
  period?: string | null;
  usedPercent?: number | null;
  resetsAt?: string | null;
}

function parseGrokUsage(json: string | null): GrokUsageData | null {
  if (!json) return null;
  try {
    return JSON.parse(json) as GrokUsageData | null;
  } catch {
    return null;
  }
}

function usageLabel(period?: string | null): string {
  if (period === 'weekly') return '7 day usage limit';
  if (period === 'monthly') return 'Monthly usage limit';
  return 'Usage limit';
}

export function useGrokQuota() {
  const usage = parseGrokUsage(useAdapterUsage(AGENT_ID));
  const percent = clampPercent(usage?.usedPercent);
  if (!usage || percent === null) return null;
  if (usage.resetsAt && !hasDisplayableQuotaReset(usage.resetsAt)) return null;
  return { label: usageLabel(usage.period), percent, resetLabel: formatResetAt(usage.resetsAt) };
}

export function GrokUsage({ stacked = false }: { stacked?: boolean }) {
  const quota = useGrokQuota();
  if (!quota) return null;

  return (
    <div className={usageRowsClassName(stacked)}>
      <UsageMetricRow
        label={quota.label}
        percent={quota.percent}
        meta={quota.resetLabel ? `Resets: ${quota.resetLabel}` : undefined}
      />
    </div>
  );
}
