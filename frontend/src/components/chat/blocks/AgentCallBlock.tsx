import React, {
  type ComponentType,
  type ReactNode,
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import { ExternalLink } from 'lucide-react';
import { AgentCallBlock as AgentCallBlockData, Message } from '../../../types/chat';
import { disconnectSubagents } from '../../../hooks/chatSession/messageProcessing';
import { ACPBridge } from '../../../utils/bridge';
import { buildChatSnapshot } from '../../../utils/replay';
import { useBufferedMessageChunks } from '../../../hooks/chatSession/useBufferedMessageChunks';
import { ChatLink, ConversationTitlesContext, useChatUi } from '../../ChatLink';
import { Tooltip } from '../shared/Tooltip';
import { chatInsetFocusClassName } from '../shared/focusStyles';
import { EmbeddedAssistantProps, EmbeddedConversation } from './EmbeddedConversation';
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
  // Stays true until the collapse animation (300 ms) has finished, so that there is content to animate.
  const [isMounted, setIsMounted] = useState(isExpanded);
  const userToggledRef = useRef(false);

  const [targetStatus, setTargetStatus] = useState<TargetStatus>(() =>
    isParentActivePrompt ? 'running' : 'done'
  );
  const prevTargetStatusRef = useRef<TargetStatus>(isParentActivePrompt ? 'running' : 'done');
  const [messages, setMessages] = useState<Message[]>([]);
  const [loaded, setLoaded] = useState(false);
  const [deleted, setDeleted] = useState(false);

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

  useEffect(() => {
    if (isExpanded) {
      setIsMounted(true);
      return;
    }
    const timer = setTimeout(() => setIsMounted(false), 350);
    return () => clearTimeout(timer);
  }, [isExpanded]);

  // Attach to targetChatId with an isolated requestId and follow live updates while mounted.
  // Release rendered messages when collapsed so closed blocks do not retain DOM/memory.
  useEffect(() => {
    if (!isMounted || isRecursive) {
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
    sawUserChunkForTurnRef.current = false;

    const unsubAttached = ACPBridge.onChatAttached((e) => {
      const payload = e.detail.payload;
      if (payload.chatId !== block.targetChatId || payload.requestId !== activeRequestIdRef.current) return;

      clearBufferedChunks();
      const { stored, live } = buildChatSnapshot(payload);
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
      setMessages(buildChatSnapshot(payload).stored);
      setDeleted(false);
      loadedRef.current = true;
      setLoaded(true);
    });

    const unsubChunk = ACPBridge.onContentChunk((e) => {
      const chunk = e.detail.chunk;
      if (chunk.chatId !== block.targetChatId) return;

      if (chunk.role === 'user' && !chunk.subagentPath?.length) {
        sawUserChunkForTurnRef.current = true;
      }
      setDeleted(false);
      setLoaded(true);
      enqueueChunk(chunk);

      if (chunk.role === 'user' && !chunk.subagentPath?.length) {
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
        setMessages(disconnectSubagents);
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
    isMounted,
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
    if ((isMounted && !isRecursive) || targetStatus !== 'running') return;
    return ACPBridge.onStatus((e) => {
      if (e.detail.chatId !== block.targetChatId) return;
      if (e.detail.status === 'ready') setTargetStatus('done');
      else if (e.detail.status === 'error') setTargetStatus('error');
    });
  }, [isMounted, isRecursive, targetStatus, block.targetChatId]);

  const agent = availableAgents.find((a) => a.id === block.targetAgentId);
  const title =
    conversationTitles.get(block.targetChatId)?.trim() ||
    block.targetTitle ||
    agent?.name ||
    block.targetAgentId ||
    'Agent';

  const isRunning = targetStatus === 'running';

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

  return (
    <SubAgentShell
      agentId={block.targetAgentId}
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
      embedded
    >
      {!isRecursive && isMounted && <AgentCallAncestorProvider chatId={block.targetChatId}>
        <EmbeddedConversation key={block.targetChatId} messages={messages} loaded={loaded} deleted={deleted}
          isRunning={isRunning} agentIconPath={agent?.iconPath} onImageClick={onImageClick}
          AssistantMessageComponent={AssistantMessageComponent} />
      </AgentCallAncestorProvider>}
    </SubAgentShell>
  );
};
