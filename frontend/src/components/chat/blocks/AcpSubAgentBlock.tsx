import { type ComponentType, useState } from 'react';
import { Square } from 'lucide-react';
import { AcpSubagentBlock } from '../../../types/chat';
import { EmbeddedAssistantProps, EmbeddedConversation } from './EmbeddedConversation';
import { SubAgentShell } from './SubAgentBlock';
import { Tooltip } from '../shared/Tooltip';
import { chatInsetFocusClassName } from '../shared/focusStyles';

interface Props {
  block: AcpSubagentBlock;
  agentId?: string;
  onImageClick?: (src: string) => void;
  AssistantMessageComponent: ComponentType<EmbeddedAssistantProps>;
}

function formatStopReason(reason?: string): string | undefined {
  if (!reason || reason === 'end_turn') return undefined;
  const text = reason.replace(/_/g, ' ');
  return text.charAt(0).toUpperCase() + text.slice(1);
}

export function AcpSubAgentBlock({ block, agentId, onImageClick, AssistantMessageComponent }: Props) {
  const state = block.state?.state;
  const running = state === 'running' || state === 'requires_action';
  const [expanded, setExpanded] = useState<boolean>();
  const open = expanded ?? running;
  const reason = block.state?.stopReason;
  const status = state === 'requires_action' ? 'Waiting for input'
    : state === 'idle' ? formatStopReason(reason)
    : undefined;
  const details = [block.description, status].filter(Boolean).join(' · ') || undefined;

  return (
    <SubAgentShell embedded agentId={agentId} title={block.title || 'Subagent'}
      details={details} isPending={running} isError={reason === 'error'}
      isExpanded={open} onToggle={() => setExpanded(!open)}
      headerActions={block.canCancel && block.chatId && state !== 'idle' &&
        <Tooltip variant="minimal" content="Stop subagent">
          <button type="button" aria-label="Stop subagent"
            onClick={() => window.__cancelSubagent?.(block.chatId, block.subagentPath)}
            className={`flex items-center justify-center w-6 h-6 -mt-px rounded-[4px] text-editor-fg opacity-60 hover:opacity-100 hover:bg-background ${chatInsetFocusClassName}`}>
            <Square size={12} />
          </button>
        </Tooltip>}>
      {block.state?.error?.message && (
        <div className="px-6 pt-4 text-error break-words">
          <p>{block.state.error.message}</p>
        </div>
      )}
      <EmbeddedConversation messages={block.messages} isRunning={running} agentId={agentId} onImageClick={onImageClick}
        AssistantMessageComponent={AssistantMessageComponent} />
    </SubAgentShell>
  );
}
