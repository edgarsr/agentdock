import React, { type ReactNode, type RefObject, type UIEventHandler } from 'react';
import { ToolCallBlock } from '../../../types/chat';
import { ChevronRight } from 'lucide-react';
import { MarkdownMessage } from '../MarkdownMessage';
import { UserPromptBubble } from '../UserMessage';
import { parseToolStatus, safeParseJson } from '../../../utils/toolCallUtils';
import { useAutoCollapse } from '../../../hooks/useAutoCollapse';
import { chatInsetFocusClassName } from '../shared/focusStyles';

const BotIcon = ({ size = 16 }: { size?: number }) => (
  <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
    <path d="M12 8V4H8"></path>
    <rect width="16" height="12" x="4" y="8" rx="2"></rect>
    <path d="M2 14h2"></path>
    <path d="M20 14h2"></path>
    <path d="M15 13v2"></path>
    <path d="M9 13v2"></path>
  </svg>
);

export interface SubAgentShellProps {
  icon: ReactNode;
  title: string;
  details?: string;
  isPending?: boolean;
  isError?: boolean;
  isExpanded: boolean;
  onToggle: () => void;
  headerActions?: ReactNode;
  bodyRef?: RefObject<HTMLDivElement>;
  onBodyScroll?: UIEventHandler<HTMLDivElement>;
  children: ReactNode;
}

/** Shared collapsible frame for native subagents and built-in MCP agent-to-agent calls. */
export const SubAgentShell: React.FC<SubAgentShellProps> = ({
  icon,
  title,
  details,
  isPending = false,
  isError = false,
  isExpanded,
  onToggle,
  headerActions,
  bodyRef,
  onBodyScroll,
  children,
}) => (
  <div className="border border-border rounded-[6px] overflow-hidden mb-2">
    <div className="flex items-center w-full h-9 bg-background-secondary">
      <button
        type="button"
        onClick={onToggle}
        className={`flex flex-1 min-w-0 items-center gap-2 pl-3 pr-2 h-full ${chatInsetFocusClassName}`}
      >
        <div className="flex-shrink-0 flex items-center text-editor-fg">{icon}</div>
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
        <div
          ref={bodyRef}
          onScroll={onBodyScroll}
          tabIndex={-1}
          className="p-6 bg-background-secondary max-h-[400px] overflow-y-auto scrollbar-thin scrollbar-thumb-border
          scrollbar-track-transparent border-t border-border">
          {children}
        </div>
      </div>
    </div>
  </div>
);

interface Props {
  block: ToolCallBlock;
}

function inputString(value: unknown): string {
  return typeof value === 'string' ? value.trim() : '';
}

// Some agents wrap the subagent report in one custom tag, e.g. <subagent ...>...</subagent>.
function unwrapOuterTag(text: string): string {
  const match = text.match(/^\s*<([a-z][\w-]*)\b[^>]*>([\s\S]*)<\/\1>\s*$/i);
  return match && !match[2].includes(`</${match[1]}>`) ? match[2].trim() : text;
}

export const SubAgentBlock: React.FC<Props> = ({ block }) => {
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
      icon={<span className="opacity-70 relative top-[-1px]"><BotIcon size={14} /></span>}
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
            message={{ id: 'subagent-prompt', role: 'user', content: promptText }}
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
