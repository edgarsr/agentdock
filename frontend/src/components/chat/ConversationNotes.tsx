import { useEffect, useRef } from 'react';
import type { ConversationNotesController } from '../../hooks/useConversationNotes';
import { openFile } from '../../utils/openFile';
import { ChatInputEditor } from './input/ChatInputEditor';

export function ConversationNotes({
  conversationId,
  notes,
  onImageClick,
}: {
  conversationId: string;
  notes: ConversationNotesController;
  onImageClick: (src: string) => void;
}) {
  const editorContainerRef = useRef<HTMLDivElement>(null);
  const flushRef = useRef(notes.flush);
  flushRef.current = notes.flush;

  const focused = useRef(false);
  useEffect(() => () => {
    if (focused.current) window.__setNotesFocused?.(false);
    flushRef.current();
  }, []);

  return (
    // Fills the height left below the other sections; `min-h-0`: a longer text scrolls in the editor, not the sidebar.
    <div
      onFocus={() => {
        focused.current = true;
        window.__setNotesFocused?.(true);
      }}
      onBlur={(event) => {
        if (event.currentTarget.contains(event.relatedTarget as Node | null)) return;
        focused.current = false;
        window.__setNotesFocused?.(false);
        notes.flush();
      }}
      onKeyDown={(event) => {
        // A formatting shortcut handled by Lexical must not also trigger a configured app shortcut.
        if (event.defaultPrevented && (event.ctrlKey || event.metaKey) && /^(KeyB|KeyI)$/.test(event.code)) {
          event.stopPropagation();
        }
      }}
      className="flex min-h-0 flex-[1_0_160px] flex-col"
    >
      <ChatInputEditor
        conversationId={`notes-${conversationId}`}
        composerRevision={0}
        editorContainerRef={editorContainerRef}
        inputValue={notes.text}
        formatting={notes.formatting}
        composerLoadRevision={notes.loadRevision}
        attachments={notes.attachments}
        sendMode="enter"
        isActive={false}
        isDragOver={false}
        isSlashMenuOpen={false}
        inlineOnly
        compact
        onInputChange={notes.setText}
        onAttachmentsChange={notes.setAttachments}
        onImageClick={onImageClick}
        onOpenFile={openFile}
        placeholder="Write chat notes..."
      />
    </div>
  );
}
