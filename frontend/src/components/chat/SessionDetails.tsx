import { createContext, useContext } from 'react';
import { createPortal } from 'react-dom';
import type { ConversationNotesController } from '../../hooks/useConversationNotes';
import type { ChatTab, HistorySessionMeta, Message, TabUiFlags } from '../../types/chat';
import { ConversationActivity } from './ConversationActivity';
import { ConversationBookmarks } from './ConversationBookmarks';
import { ConversationNotes } from './ConversationNotes';
import { ConnectedChats } from './ConnectedChats';

export interface DetailsSidebarContextValue {
  element: HTMLElement | null;
  onOpenConversation: (conversationId: string, promptNumber?: number) => void;
  historyList: HistorySessionMeta[];
  chats: ChatTab[];
  tabUi: Record<string, TabUiFlags>;
  onRenameTab: (tabId: string, title: string) => void;
}

/** The details sidebar's portal element and cross-chat navigation helpers. */
export const DetailsSidebarContext = createContext<DetailsSidebarContextValue>({
  element: null,
  onOpenConversation: () => {},
  historyList: [],
  chats: [],
  tabUi: {},
  onRenameTab: () => {},
});

interface SessionDetailsProps {
  conversationId: string;
  notes: ConversationNotesController;
  prompts: Message[];
  onOpenPrompt: (promptNumber: number) => void;
  onImageClick: (src: string) => void;
  previewImage: string | null;
  isActive: boolean;
}

/** The active chat's connected chats, bookmarks and notes in the details sidebar. */
export function SessionDetails({ conversationId, notes, prompts, onOpenPrompt, onImageClick, previewImage, isActive }: SessionDetailsProps) {
  const { element, onOpenConversation, historyList, chats, tabUi, onRenameTab } = useContext(DetailsSidebarContext);
  if (!element || !isActive) return null;
  return createPortal(
    <>
      <ConversationActivity prompts={prompts} onOpenPrompt={onOpenPrompt} />
      <ConnectedChats
        conversationId={conversationId}
        historyList={historyList}
        chats={chats}
        tabUi={tabUi}
        onRenameTab={onRenameTab}
      />
      <ConversationBookmarks
        conversationId={conversationId}
        notes={notes}
        prompts={prompts}
        historyList={historyList}
        chats={chats}
        onOpenConversation={onOpenConversation}
        onOpenImage={onImageClick}
        previewImage={previewImage}
      />
      <ConversationNotes conversationId={conversationId} notes={notes} onImageClick={onImageClick} />
    </>,
    element
  );
}
