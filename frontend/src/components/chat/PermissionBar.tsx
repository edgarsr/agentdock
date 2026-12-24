import { memo } from 'react';
import { ShieldAlert } from 'lucide-react';
import { PermissionRequest } from '../../types/chat';
import { RequestAction, RequestCard } from './RequestCard';
import { useChatUi } from '../ChatLink';
import { getAgentIcon } from '../tabbar/TabIcons';

interface PermissionBarProps {
  request: PermissionRequest;
  currentChatId?: string;
  onRespond: (decision: string) => void;
}

const PermissionBar = memo(({ request, currentChatId, onRespond }: PermissionBarProps) => {
  const { availableAgents } = useChatUi();
  const isDelegated = Boolean(request.chatId && currentChatId && request.chatId !== currentChatId);
  const agent = isDelegated && request.agentId
    ? availableAgents.find((a) => a.id === request.agentId)
    : undefined;
  const heading = request.subagentPath?.length
    ? `${request.subagentTitle || 'Subagent'} · ${request.title}`
    : isDelegated && (agent?.name || request.agentId)
      ? `${agent?.name || request.agentId} · ${request.title}`
      : request.title;
  const icon = isDelegated && request.agentId
    ? getAgentIcon(request.agentId, availableAgents, 'h-4 w-4')
    : <ShieldAlert size={16} />;

  // ACP reserves the cancelled outcome for session/cancel, so dismissing picks the agent's own one-time rejection.
  const reject = request.options.find((option) => option.kind === 'reject_once');
  return <RequestCard heading={heading} icon={icon}
    onDismiss={reject ? () => onRespond(reject.optionId) : undefined}>
    <div role="group" aria-label={heading}>
      {request.options.map((option) => <RequestAction key={option.optionId} label={option.label}
        onSelect={() => onRespond(option.optionId)} />)}
    </div>
  </RequestCard>;
});

export default PermissionBar;
