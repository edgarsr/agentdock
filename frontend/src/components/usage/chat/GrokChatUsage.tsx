import { GrokUsage, useGrokQuota } from '../GrokUsage';
import { UsageIcon } from './UsageIcon';

export function GrokChatUsage() {
  const quota = useGrokQuota();

  return (
    <UsageIcon percent={quota?.percent}>
      <GrokUsage stacked />
    </UsageIcon>
  );
}
