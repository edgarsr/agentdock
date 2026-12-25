import { MistralUsage, useMistralQuota } from '../MistralUsage';
import { UsageIcon } from './UsageIcon';

export function MistralChatUsage() {
  const { week, month } = useMistralQuota();
  const monthNearlyUsed = month !== null && month.percent > 89 && (week === null || week.percent < 89);

  return (
    <UsageIcon percent={(monthNearlyUsed ? month : week ?? month)?.percent}>
      <MistralUsage stacked />
    </UsageIcon>
  );
}
