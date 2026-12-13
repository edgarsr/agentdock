import { useEffect, useSyncExternalStore } from 'react';
import type { ConversationBookmark } from '../types/chat';
import { ACPBridge } from '../utils/bridge';

export function useProjectBookmarks(): ConversationBookmark[] {
  const bookmarks = useSyncExternalStore(ACPBridge.onProjectBookmarks, ACPBridge.getProjectBookmarks);
  useEffect(() => { ACPBridge.loadProjectBookmarks(); }, []);
  return bookmarks;
}
