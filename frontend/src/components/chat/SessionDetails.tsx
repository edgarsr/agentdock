import { createContext, useContext } from 'react';
import { createPortal } from 'react-dom';
import type { ConversationNotesController } from '../../hooks/useConversationNotes';
import type { Message } from '../../types/chat';
import { ConversationActivity } from './ConversationActivity';
import { ConversationBookmarks } from './ConversationBookmarks';
import { ConversationNotes } from './ConversationNotes';

export interface DetailsSidebarContextValue {
  element: HTMLElement | null;
  onOpenConversation: (conversationId: string, promptNumber?: number) => void;
  conversationTitles: ReadonlyMap<string, string>;
}

/** The details sidebar's portal element and cross-chat navigation helpers. */
export const DetailsSidebarContext = createContext<DetailsSidebarContextValue>({
  element: null,
  onOpenConversation: () => {},
  conversationTitles: new Map(),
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

/** The active chat's bookmarks and notes in the details sidebar. */
export function SessionDetails({ conversationId, notes, prompts, onOpenPrompt, onImageClick, previewImage, isActive }: SessionDetailsProps) {
  const { element, onOpenConversation, conversationTitles } = useContext(DetailsSidebarContext);
  if (!element || !isActive) return null;
  return createPortal(
    <>
      <ConversationActivity prompts={prompts} onOpenPrompt={onOpenPrompt} />
      <ConversationBookmarks
        conversationId={conversationId}
        notes={notes}
        prompts={prompts}
        onOpenConversation={onOpenConversation}
        conversationTitles={conversationTitles}
        onOpenImage={onImageClick}
        previewImage={previewImage}
      />
      <ConversationNotes conversationId={conversationId} notes={notes} onImageClick={onImageClick} />
    </>,
    element
  );
}
