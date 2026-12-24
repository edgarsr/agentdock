import React, {
  type ComponentType,
  type ReactNode,
  createContext,
  useCallback,
  useContext,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import { ExternalLink } from 'lucide-react';
import { AgentCallBlock as AgentCallBlockData, Message } from '../../../types/chat';
import { ACPBridge } from '../../../utils/bridge';
import { buildLivePromptMessages, buildReplayMessages } from '../../../utils/replay';
import { useBufferedMessageChunks } from '../../../hooks/chatSession/useBufferedMessageChunks';
import { ChatLink, ConversationTitlesContext, useChatUi } from '../../ChatLink';
import { getAgentIcon } from '../../tabbar/TabIcons';
import { Tooltip } from '../shared/Tooltip';
import { Button } from '../../ui/Button';
import { chatInsetFocusClassName } from '../shared/focusStyles';
import { UserMessage } from '../UserMessage';
import {
  EARLIER_PROMPTS_BATCH_SIZE,
  computeVisibleMessageCutoff,
  countUserMessages,
  dedupeAgentCallOverrides,
} from '../visibleMessages';
import { SubAgentShell } from './SubAgentBlock';

let attachRequestCounter = 0;

const EMPTY_ANCESTORS: ReadonlySet<string> = new Set();
const AgentCallAncestorContext = createContext<ReadonlySet<string>>(EMPTY_ANCESTORS);

export const AgentCallAncestorProvider: React.FC<{ chatId: string; children: ReactNode }> = ({
  chatId,
  children,
}) => {
  const parentAncestors = useContext(AgentCallAncestorContext);
  const ancestors = useMemo(() => {
    if (!chatId || parentAncestors.has(chatId)) return parentAncestors;
    const next = new Set(parentAncestors);
    next.add(chatId);
    return next;
  }, [parentAncestors, chatId]);

  return (
    <AgentCallAncestorContext.Provider value={ancestors}>
      {children}
    </AgentCallAncestorContext.Provider>
  );
};

interface EmbeddedAssistantProps {
  message: Message;
  onImageClick: (src: string) => void;
  hasFollowingMessage: boolean;
  agentIconPath?: string;
  isActivePrompt?: boolean;
}

interface Props {
  block: AgentCallBlockData;
  onImageClick?: (src: string) => void;
  isParentActivePrompt?: boolean;
  AssistantMessageComponent: ComponentType<EmbeddedAssistantProps>;
}

type TargetStatus = 'running' | 'done' | 'error';

export const AgentCallBlock: React.FC<Props> = ({
  block,
  onImageClick,
  isParentActivePrompt = false,
  AssistantMessageComponent,
}) => {
  const { availableAgents, openConversation } = useChatUi();
  const conversationTitles = useContext(ConversationTitlesContext);
  const ancestors = useContext(AgentCallAncestorContext);
  const isRecursive = ancestors.has(block.targetChatId);

  const [isExpanded, setIsExpanded] = useState(isParentActivePrompt && !isRecursive);
  const userToggledRef = useRef(false);

  const [targetStatus, setTargetStatus] = useState<TargetStatus>(() =>
    isParentActivePrompt ? 'running' : 'done'
  );
  const prevTargetStatusRef = useRef<TargetStatus>(isParentActivePrompt ? 'running' : 'done');
  const [messages, setMessages] = useState<Message[]>([]);
  const [revealedPromptCount, setRevealedPromptCount] = useState(0);
  const [loaded, setLoaded] = useState(false);
  const [deleted, setDeleted] = useState(false);

  const bodyRef = useRef<HTMLDivElement>(null);
  const followBottomRef = useRef(true);
  const expandAnchorRef = useRef<{ scrollHeight: number; scrollTop: number } | null>(null);
  const activeRequestIdRef = useRef<string | null>(null);
  const loadedRef = useRef(false);
  const sawUserChunkForTurnRef = useRef(false);
  const isParentActiveRef = useRef(isParentActivePrompt);
  isParentActiveRef.current = isParentActivePrompt;

  const {
    applyBufferedChunks,
    enqueueChunk,
    clearBufferedChunks,
    markFlushUnscheduled,
  } = useBufferedMessageChunks({ setLiveMessages: setMessages });

  const requestAttach = useCallback((chatId: string) => {
    const requestId = `agent-call-${++attachRequestCounter}-${Date.now()}`;
    activeRequestIdRef.current = requestId;
    ACPBridge.attachChat(chatId, '', requestId);
  }, []);

  // Stop pulsing once the parent turn itself has finished.
  useEffect(() => {
    if (!isParentActivePrompt) {
      setTargetStatus((prev) => (prev === 'running' ? 'done' : prev));
    }
  }, [isParentActivePrompt]);

  // Auto-collapse once the target agent finishes its response, unless the user toggled manually.
  useEffect(() => {
    const prev = prevTargetStatusRef.current;
    prevTargetStatusRef.current = targetStatus;
    if (prev === 'running' && targetStatus !== 'running' && !userToggledRef.current) {
      setIsExpanded(false);
    }
  }, [targetStatus]);

  // Attach to targetChatId with an isolated requestId and follow live updates while expanded.
  // Release rendered messages when collapsed so closed blocks do not retain DOM/memory.
  useEffect(() => {
    if (!isExpanded || isRecursive) {
      clearBufferedChunks();
      setMessages([]);
      setLoaded(false);
      loadedRef.current = false;
      return;
    }

    clearBufferedChunks();
    setLoaded(false);
    loadedRef.current = false;
    setDeleted(false);
    setRevealedPromptCount(0);
    followBottomRef.current = true;
    sawUserChunkForTurnRef.current = false;

    const unsubAttached = ACPBridge.onChatAttached((e) => {
      const payload = e.detail.payload;
      if (payload.chatId !== block.targetChatId || payload.requestId !== activeRequestIdRef.current) return;

      clearBufferedChunks();
      const stored = payload.data ? buildReplayMessages(payload.data) : [];
      const live = payload.livePrompt?.prompt ? buildLivePromptMessages(payload.livePrompt.prompt) : [];
      const allMessages = [...stored, ...live];
      const backendRunning = payload.status === 'initializing' || payload.status === 'prompting';

      if (allMessages.length > 0 || backendRunning || isParentActiveRef.current) {
        setMessages(allMessages);
        setDeleted(false);
        setTargetStatus(
          live.length > 0 || backendRunning ? 'running' : payload.status === 'error' ? 'error' : 'done'
        );
      } else {
        setMessages([]);
        setDeleted(true);
        setTargetStatus('done');
      }
      loadedRef.current = true;
      setLoaded(true);
    });

    const unsubReplayLoaded = ACPBridge.onConversationReplayLoaded((e) => {
      const payload = e.detail.payload;
      if (payload.chatId !== block.targetChatId) return;
      clearBufferedChunks();
      setMessages(buildReplayMessages(payload.data));
      setDeleted(false);
      loadedRef.current = true;
      setLoaded(true);
    });

    const unsubChunk = ACPBridge.onContentChunk((e) => {
      const chunk = e.detail.chunk;
      if (chunk.chatId !== block.targetChatId) return;

      if (chunk.role === 'user') {
        sawUserChunkForTurnRef.current = true;
      }
      setDeleted(false);
      setLoaded(true);
      enqueueChunk(chunk);

      if (chunk.role === 'user') {
        markFlushUnscheduled();
        applyBufferedChunks('user-chunk');
      } else if (chunk.type === 'prompt_done') {
        markFlushUnscheduled();
        applyBufferedChunks('prompt-done');
        sawUserChunkForTurnRef.current = false;
        setTargetStatus('done');
      }
    });

    const unsubStatus = ACPBridge.onStatus((e) => {
      if (e.detail.chatId !== block.targetChatId) return;
      const s = e.detail.status;
      if (s === 'initializing' || s === 'prompting') {
        setTargetStatus('running');
        // Prompts submitted directly in the target tab do not emit a user chunk; re-sync from backend.
        if (s === 'prompting' && loadedRef.current && !sawUserChunkForTurnRef.current) {
          requestAttach(block.targetChatId);
        }
      } else if (s === 'ready') {
        markFlushUnscheduled();
        applyBufferedChunks('status-ready');
        sawUserChunkForTurnRef.current = false;
        setTargetStatus('done');
      } else if (s === 'error') {
        markFlushUnscheduled();
        applyBufferedChunks('status-ready');
        sawUserChunkForTurnRef.current = false;
        setTargetStatus('error');
      }
    });

    requestAttach(block.targetChatId);

    return () => {
      clearBufferedChunks();
      unsubAttached();
      unsubReplayLoaded();
      unsubChunk();
      unsubStatus();
      activeRequestIdRef.current = null;
    };
  }, [
    isExpanded,
    isRecursive,
    block.targetChatId,
    requestAttach,
    applyBufferedChunks,
    enqueueChunk,
    clearBufferedChunks,
    markFlushUnscheduled,
  ]);

  // Keep status dot accurate even while collapsed.
  useEffect(() => {
    if ((isExpanded && !isRecursive) || targetStatus !== 'running') return;
    return ACPBridge.onStatus((e) => {
      if (e.detail.chatId !== block.targetChatId) return;
      if (e.detail.status === 'ready') setTargetStatus('done');
      else if (e.detail.status === 'error') setTargetStatus('error');
    });
  }, [isExpanded, isRecursive, targetStatus, block.targetChatId]);

  const handleBodyScroll = useCallback(() => {
    const el = bodyRef.current;
    if (!el) return;
    followBottomRef.current = el.scrollHeight - el.scrollTop - el.clientHeight <= 24;
  }, []);

  useLayoutEffect(() => {
    if (!isExpanded || isRecursive) return;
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
  }, [isExpanded, isRecursive, loaded, messages, revealedPromptCount]);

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

  const agent = availableAgents.find((a) => a.id === block.targetAgentId);
  const title =
    conversationTitles.get(block.targetChatId)?.trim() ||
    block.targetTitle ||
    agent?.name ||
    block.targetAgentId ||
    'Agent';

  const isRunning = targetStatus === 'running';
  const safeImageClick = onImageClick ?? (() => {});

  const headerActions = !deleted ? (
    <Tooltip variant="minimal" content="Open chat">
      <ChatLink
        conversationId={block.targetChatId}
        aria-label="Open chat"
        onClick={(e) => {
          e.stopPropagation();
          openConversation(block.targetChatId);
        }}
        className={`flex items-center justify-center w-6 h-6 -mt-px rounded-[4px] text-editor-fg opacity-60 hover:opacity-100 hover:bg-background ${chatInsetFocusClassName}`}
      >
        <ExternalLink size={13} />
      </ChatLink>
    </Tooltip>
  ) : null;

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
      <AgentCallAncestorProvider chatId={block.targetChatId}>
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
              : agent?.iconPath;
            return (
              <AssistantMessageComponent
                key={msg.id}
                message={dedupedById?.get(msg.id) ?? msg}
                onImageClick={safeImageClick}
                hasFollowingMessage={idx < visibleMessages.length - 1}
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
      </AgentCallAncestorProvider>
    );
  };

  return (
    <SubAgentShell
      icon={getAgentIcon(block.targetAgentId, availableAgents, 'h-3.5 w-3.5')}
      title={title}
      isPending={isRunning}
      isError={targetStatus === 'error'}
      isExpanded={!isRecursive && isExpanded}
      onToggle={() => {
        if (isRecursive) {
          openConversation(block.targetChatId);
          return;
        }
        userToggledRef.current = true;
        setIsExpanded((prev) => !prev);
      }}
      headerActions={headerActions}
      bodyRef={bodyRef}
      onBodyScroll={handleBodyScroll}
    >
      {!isRecursive && isExpanded ? renderBody() : null}
    </SubAgentShell>
  );
};
