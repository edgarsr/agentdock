import { Dispatch, MutableRefObject, SetStateAction, useCallback, useRef } from 'react';
import { ContentChunk, Message } from '../../types/chat';
import { applyChunks, closeAllStreamingThinking } from './messageProcessing';

type UseBufferedMessageChunksArgs = {
  setHistoryMessages?: Dispatch<SetStateAction<Message[]>>;
  setLiveMessages: Dispatch<SetStateAction<Message[]>>;
  hasLiveMessagesRef?: MutableRefObject<boolean>;
};

export function useBufferedMessageChunks({
  setHistoryMessages,
  setLiveMessages,
  hasLiveMessagesRef,
}: UseBufferedMessageChunksArgs) {
  const storedChildren = useRef(new Set<string>());
  const chunkBufferRef = useRef<ContentChunk[]>([]);
  const flushScheduledRef = useRef(false);

  const applyBufferedChunks = useCallback((reason: string) => {
    let chunks = chunkBufferRef.current;
    chunkBufferRef.current = [];
    if (chunks.length === 0 && reason !== 'status-ready') return;

    if (setHistoryMessages) {
      const belongsToHistory = (chunk: ContentChunk) => {
        if (chunk.subagentPath?.length && storedChildren.current.has(chunk.subagentPath[0])) return true;
        return !hasLiveMessagesRef?.current && Boolean(chunk.subagentPath?.length);
      };
      const earlier = chunks.filter(belongsToHistory);
      if (earlier.length) {
        for (const chunk of earlier) {
          if (chunk.subagentPath?.length) storedChildren.current.add(chunk.subagentPath[0]);
        }
        setHistoryMessages(prev => applyChunks(prev, earlier));
        chunks = chunks.filter(chunk => !belongsToHistory(chunk));
      }
    }
    if (reason === 'status-ready' && setHistoryMessages) {
      setHistoryMessages(closeAllStreamingThinking);
    }

    setLiveMessages(prev => {
      const result = chunks.length > 0 ? applyChunks(prev, chunks) : prev;
      return reason === 'status-ready' ? closeAllStreamingThinking(result) : result;
    });
  }, [setHistoryMessages, setLiveMessages, hasLiveMessagesRef]);

  const flushChunks = useCallback(() => {
    flushScheduledRef.current = false;
    applyBufferedChunks('raf');
  }, [applyBufferedChunks]);

  const enqueueChunk = useCallback((chunk: ContentChunk) => {
    chunkBufferRef.current.push(chunk);
    if (!flushScheduledRef.current) {
      flushScheduledRef.current = true;
      requestAnimationFrame(flushChunks);
    }
  }, [flushChunks]);

  const clearBufferedChunks = useCallback(() => {
    chunkBufferRef.current = [];
    flushScheduledRef.current = false;
  }, []);

  const markFlushUnscheduled = useCallback(() => {
    flushScheduledRef.current = false;
  }, []);

  return {
    storedChildren,
    applyBufferedChunks,
    enqueueChunk,
    clearBufferedChunks,
    markFlushUnscheduled,
  };
}
