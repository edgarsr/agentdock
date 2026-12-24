import React, { type ComponentType, useCallback, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Message } from '../../../types/chat';
import { useChatUi } from '../../ChatLink';
import { Button } from '../../ui/Button';
import { UserMessage } from '../UserMessage';
import {
  EARLIER_PROMPTS_BATCH_SIZE,
  computeVisibleMessageCutoff,
  countUserMessages,
  dedupeAgentCallOverrides,
} from '../visibleMessages';

export interface EmbeddedAssistantProps {
  message: Message;
  onImageClick: (src: string) => void;
  hasFollowingMessage: boolean;
  agentId?: string;
  agentIconPath?: string;
  isActivePrompt?: boolean;
}

interface EmbeddedProps {
  messages: Message[];
  isRunning: boolean;
  onImageClick?: (src: string) => void;
  AssistantMessageComponent: ComponentType<EmbeddedAssistantProps>;
  agentId?: string;
  agentIconPath?: string;
  loaded?: boolean;
  deleted?: boolean;
}

export const EmbeddedConversation: React.FC<EmbeddedProps> = ({
  messages, isRunning, onImageClick, AssistantMessageComponent, agentId, agentIconPath, loaded = true, deleted = false,
}) => {
  const { availableAgents } = useChatUi();
  const safeImageClick = onImageClick ?? (() => {});
  const [revealedPromptCount, setRevealedPromptCount] = useState(0);
  const bodyRef = useRef<HTMLDivElement>(null);
  const followBottomRef = useRef(true);
  const expandAnchorRef = useRef<{ scrollHeight: number; scrollTop: number } | null>(null);
  const handleBodyScroll = useCallback(() => {
    const el = bodyRef.current;
    if (!el) return;
    followBottomRef.current = el.scrollHeight - el.scrollTop - el.clientHeight <= 24;
  }, []);

  useLayoutEffect(() => {
    const el = bodyRef.current;
    if (!el) return;
    if (expandAnchorRef.current) {
      const { scrollHeight, scrollTop } = expandAnchorRef.current;
      expandAnchorRef.current = null;
      el.scrollTop = scrollTop + (el.scrollHeight - scrollHeight);
      return;
    }
    if (followBottomRef.current) {
      el.scrollTop = el.scrollHeight;
    }
  }, [loaded, messages, revealedPromptCount]);

  const { visibleMessages, hiddenCount, hiddenPromptCount, userPromptNumberById, dedupedById } = useMemo(() => {
    const cutoffIndex = computeVisibleMessageCutoff(messages, revealedPromptCount);
    const numbering = new Map<string, number>();
    let promptNum = 0;
    for (const msg of messages) {
      if (msg.role === 'user') {
        numbering.set(msg.id, ++promptNum);
      }
    }
    return {
      visibleMessages: messages.slice(cutoffIndex),
      hiddenCount: cutoffIndex,
      hiddenPromptCount: countUserMessages(messages, cutoffIndex),
      userPromptNumberById: numbering,
      dedupedById: dedupeAgentCallOverrides(messages),
    };
  }, [messages, revealedPromptCount]);

  const handleRevealEarlier = useCallback(() => {
    const el = bodyRef.current;
    if (el) {
      expandAnchorRef.current = { scrollHeight: el.scrollHeight, scrollTop: el.scrollTop };
    }
    followBottomRef.current = false;
    setRevealedPromptCount((prev) => prev + EARLIER_PROMPTS_BATCH_SIZE);
  }, []);

  const renderBody = () => {
    if (!loaded) {
      return <span className="opacity-40 italic">Loading...</span>;
    }

    if (deleted) {
      return <span className="opacity-40 italic">Chat is no longer available.</span>;
    }

    if (messages.length === 0) {
      return (
        <span className="opacity-40 italic">
          {isRunning ? 'Starting agent...' : 'No response recorded.'}
        </span>
      );
    }

    const lastMessage = messages[messages.length - 1];
    const awaitingAssistant =
      lastMessage.role === 'user' ||
      (lastMessage.role === 'assistant' &&
        (lastMessage.contentBlocks?.length ?? 0) === 0 &&
        !lastMessage.content);

    return (
      <div className="flex flex-col leading-relaxed">
        {hiddenCount > 0 && (
          <div className="flex justify-center mb-4">
            <Button onClick={handleRevealEarlier} variant="outline">
              Show {Math.min(hiddenPromptCount, EARLIER_PROMPTS_BATCH_SIZE)} earlier message{Math.min(hiddenPromptCount, EARLIER_PROMPTS_BATCH_SIZE) > 1 ? 's' : ''}
            </Button>
          </div>
        )}
        {visibleMessages.map((msg, idx) => {
          if (msg.role === 'user') {
            return (
              <UserMessage
                key={msg.id}
                message={msg}
                onImageClick={safeImageClick}
                promptNumber={userPromptNumberById.get(msg.id)}
              />
            );
          }
          const resolvedAgentIconPath = msg.agentId
            ? availableAgents.find((a) => a.id === msg.agentId)?.iconPath
            : agentIconPath;
          return (
            <AssistantMessageComponent
              key={msg.id}
              message={dedupedById?.get(msg.id) ?? msg}
              onImageClick={safeImageClick}
              hasFollowingMessage={idx < visibleMessages.length - 1}
              agentId={msg.agentId ?? agentId}
              agentIconPath={resolvedAgentIconPath}
              isActivePrompt={isRunning && idx === visibleMessages.length - 1 && !msg.metaComplete}
            />
          );
        })}
        {awaitingAssistant && (
          <span className="opacity-40 italic mt-2">
            {isRunning ? 'Waiting for response...' : 'Finished without response.'}
          </span>
        )}
      </div>
    );
  };

  return <div ref={bodyRef} onScroll={handleBodyScroll}
    className="p-6 max-h-[400px] overflow-y-auto scrollbar-thin scrollbar-thumb-border scrollbar-track-transparent">
    {renderBody()}
  </div>;
};
