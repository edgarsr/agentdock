import React, { type ReactNode } from 'react';
import { ToolCallBlock } from '../../../types/chat';
import { ChevronRight } from 'lucide-react';
import { MarkdownMessage } from '../MarkdownMessage';
import { UserPromptBubble } from '../UserMessage';
import { parseToolStatus, safeParseJson } from '../../../utils/toolCallUtils';
import { useAutoCollapse } from '../../../hooks/useAutoCollapse';
import { chatInsetFocusClassName } from '../shared/focusStyles';
import { useChatUi } from '../../ChatLink';
import { getAgentIcon } from '../../tabbar/TabIcons';

export interface SubAgentShellProps {
  agentId?: string;
  title: string;
  details?: string;
  isPending?: boolean;
  isError?: boolean;
  isExpanded: boolean;
  onToggle: () => void;
  headerActions?: ReactNode;
  embedded?: boolean;
  children: ReactNode;
}

/** Shared collapsible frame for native subagents and built-in MCP agent-to-agent calls. */
export const SubAgentShell: React.FC<SubAgentShellProps> = ({
  agentId,
  title,
  details,
  isPending = false,
  isError = false,
  isExpanded,
  onToggle,
  headerActions,
  embedded,
  children,
}) => {
  const { availableAgents } = useChatUi();
  return (
  <div className="border border-border rounded-[6px] overflow-hidden mb-2">
    <div className="flex items-center w-full h-9 bg-background-secondary">
      <button
        type="button"
        onClick={onToggle}
        className={`flex flex-1 min-w-0 items-center gap-2 pl-3 pr-2 h-full ${chatInsetFocusClassName}`}
      >
        <div className="flex-shrink-0 flex items-center text-editor-fg">
          {getAgentIcon(agentId, availableAgents, 'h-3.5 w-3.5')}
        </div>
        <div className="flex-1 text-left font-mono truncate text-editor-fg opacity-90 pr-2">
          {title}{details && <span className="opacity-60"> · {details}</span>}
        </div>
        {(isPending || isError) && (
          <div className={`flex-shrink-0 w-2.5 h-2.5 rounded-full ${isPending ? 'bg-foreground-secondary animate-pulse' : 'bg-error'}`} />
        )}
      </button>
      {headerActions && (
        <div className="flex-shrink-0 flex items-center gap-1">{headerActions}</div>
      )}
      <button
        type="button"
        onClick={onToggle}
        aria-label={isExpanded ? 'Collapse' : 'Expand'}
        className={`flex-shrink-0 flex items-center justify-center h-full pl-1 pr-2.5 text-editor-fg opacity-50 hover:opacity-80 ${chatInsetFocusClassName}`}
      >
        <div className={`transition-transform duration-200 ${isExpanded ? 'rotate-90' : ''}`}>
          <ChevronRight size={14} />
        </div>
      </button>
    </div>

    <div {...(!isExpanded ? { inert: '' } : {})} className="grid transition-[grid-template-rows] duration-300 ease-in-out overflow-hidden text-ide-small"
      style={{ gridTemplateRows: isExpanded ? '1fr' : '0fr' }}
    >
      <div className="overflow-hidden">
        <div tabIndex={-1} className={`bg-background-secondary border-t border-border ${embedded ? '' :
          'p-6 max-h-[400px] overflow-y-auto scrollbar-thin scrollbar-thumb-border scrollbar-track-transparent'}`}>
          {children}
        </div>
      </div>
    </div>
  </div>
  );
};

interface Props {
  block: ToolCallBlock;
  senderAgentId?: string;
}

function inputString(value: unknown): string {
  return typeof value === 'string' ? value.trim() : '';
}

// Some agents wrap the subagent report in one custom tag, e.g. <subagent ...>...</subagent>.
function unwrapOuterTag(text: string): string {
  const match = text.match(/^\s*<([a-z][\w-]*)\b[^>]*>([\s\S]*)<\/\1>\s*$/i);
  return match && !match[2].includes(`</${match[1]}>`) ? match[2].trim() : text;
}

export const SubAgentBlock: React.FC<Props> = ({ block, senderAgentId }) => {
  const { isPending, isError, isFinished } = parseToolStatus(block.entry.status);
  const { isExpanded, toggle } = useAutoCollapse();

  const rawInput = safeParseJson(block.entry.rawJson).rawInput;
  const title = inputString(rawInput?.description) || block.entry.title || block.entry.kind || 'Thinking...';
  const details = [inputString(rawInput?.subagent_type) || inputString(rawInput?.agent), inputString(rawInput?.model)]
    .filter(Boolean).join(' · ');
  const promptText = inputString(rawInput?.prompt);
  const result = block.entry.result ? unwrapOuterTag(block.entry.result) : '';

  return (
    <SubAgentShell
      agentId={senderAgentId}
      title={title}
      details={details || undefined}
      isPending={isPending}
      isError={isError}
      isExpanded={isExpanded}
      onToggle={toggle}
    >
      <div className="flex flex-col gap-3 leading-relaxed">
        {promptText && (
          <UserPromptBubble
            message={{ id: 'subagent-prompt', role: 'user', content: promptText, ...(senderAgentId ? { senderAgentId } : {}) }}
            onImageClick={() => {}}
          />
        )}
        {result ? (
          <div className="break-words text-foreground [&>.markdown-body]:my-0">
            <MarkdownMessage content={result} enableCodeCopy={false} />
          </div>
        ) : (
          <span className="opacity-40 italic">
            {isFinished ? 'Subagent finished.' : 'Waiting for response...'}
          </span>
        )}
      </div>
    </SubAgentShell>
  );
};
