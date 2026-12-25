import { useAdapterUsage } from '../../hooks/useAdapterUsage';
import { UsageMetricRow, usageRowsClassName } from './shared/UsageMetricRow';
import { clampPercent } from './shared/quotaVisuals';
import { formatResetAt, hasDisplayableQuotaReset } from './shared/formatResetAt';

const AGENT_ID = 'mistral-vibe';

interface MistralUsageData {
  usage?: {
    usagePercentage?: number | null;
    resetAt?: string | null;
    windows?: { name: string; usagePercentage?: number | null; resetsAt?: string | null }[];
  } | null;
}

function parseMistralUsage(json: string | null): MistralUsageData['usage'] {
  if (!json) return null;
  try {
    return (JSON.parse(json) as MistralUsageData | null)?.usage;
  } catch {
    return null;
  }
}

function toLimit(label: string, usagePercentage?: number | null, resetsAt?: string | null) {
  const percent = clampPercent(usagePercentage);
  if (percent === null || (resetsAt && !hasDisplayableQuotaReset(resetsAt))) return null;
  return { label, percent, resetLabel: formatResetAt(resetsAt) };
}

export function useMistralQuota() {
  const month = parseMistralUsage(useAdapterUsage(AGENT_ID));
  const week = month?.windows?.find((window) => window.name === 'week');
  return {
    week: toLimit('Weekly usage limit', week?.usagePercentage, week?.resetsAt),
    month: toLimit('Monthly usage limit', month?.usagePercentage, month?.resetAt),
  };
}

export function MistralUsage({ stacked = false }: { stacked?: boolean }) {
  const { week, month } = useMistralQuota();
  if (!week && !month) return null;

  return (
    <div className={usageRowsClassName(stacked)}>
      {[week, month].map((limit) => limit && (
        <UsageMetricRow
          key={limit.label}
          label={limit.label}
          percent={limit.percent}
          meta={limit.resetLabel ? `Resets: ${limit.resetLabel}` : undefined}
        />
      ))}
    </div>
  );
}
