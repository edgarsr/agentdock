import { useCallback, useEffect, useRef, useState } from 'react';
import type { ChatAttachment, ConversationBookmark, NoteContent, NoteFormatting } from '../types/chat';
import type { ChatWorkspaceState } from '../utils/uiWorkspace';
import { ACPBridge } from '../utils/bridge';

export type BookmarksUpdate = ConversationBookmark[] | ((prev: ConversationBookmark[]) => ConversationBookmark[]);

export interface ConversationNotesController extends NoteContent {
  bookmarks: ConversationBookmark[];
  loadRevision: number;
  dirty: boolean;
  setText: (text: string, formatting?: NoteFormatting) => void;
  setAttachments: (attachments: ChatAttachment[]) => void;
  setBookmarks: (bookmarks: BookmarksUpdate) => void;
  flush: () => void;
}

export function useConversationNotes({
  conversationId,
  projectPath,
  adapterName,
  restoredNotes,
}: {
  conversationId: string;
  projectPath?: string;
  adapterName?: string;
  restoredNotes?: ChatWorkspaceState;
}): ConversationNotesController {
  const initialDirty = Boolean(restoredNotes?.notesDirty);
  // loadRevision starts at 1 so LoadComposerDraftPlugin restores notes whenever the sidebar portal remounts.
  const [state, setState] = useState({
    text: initialDirty ? (restoredNotes?.notesText ?? '') : '',
    formatting: initialDirty ? (restoredNotes?.notesFormatting ?? []) : ([] as NoteFormatting),
    attachments: initialDirty ? (restoredNotes?.notesAttachments ?? []) : ([] as ChatAttachment[]),
    bookmarks: initialDirty ? (restoredNotes?.notesBookmarks ?? []) : ([] as ConversationBookmark[]),
    dirty: initialDirty,
    loadRevision: 1,
  });
  const ref = useRef({ ...state, adapterName, bookmarksDirty: initialDirty });
  ref.current.adapterName = adapterName;

  const flushSave = useCallback(() => {
    if (!ref.current.dirty) return;
    const { text, formatting, attachments, bookmarks, bookmarksDirty, adapterName } = ref.current;
    ACPBridge.saveConversationNotes({
      conversationId, projectPath, adapterName, text, formatting,
      attachments: attachments.filter((item) => item.isInline !== false),
      bookmarks: bookmarksDirty ? bookmarks : undefined,
    });
    ref.current.dirty = false;
    ref.current.bookmarksDirty = false;
    setState((prev) => (prev.dirty ? { ...prev, dirty: false } : prev));
  }, [conversationId, projectPath]);

  const update = useCallback((
    patch: Partial<NoteContent> & { bookmarks?: ConversationBookmark[] },
    immediate = false,
  ) => {
    Object.assign(ref.current, patch, { dirty: true });
    if ('bookmarks' in patch) ref.current.bookmarksDirty = true;
    setState((prev) => ({ ...prev, ...patch, dirty: true }));
    if (immediate) flushSave();
  }, [flushSave]);

  const setText = useCallback((text: string, formatting: NoteFormatting = []) => {
    if (text !== ref.current.text || JSON.stringify(formatting) !== JSON.stringify(ref.current.formatting)) {
      update({ text, formatting });
    }
  }, [update]);

  const setAttachments = useCallback((attachments: ChatAttachment[]) => update({ attachments }), [update]);

  const setBookmarks = useCallback((next: BookmarksUpdate) => {
    update({ bookmarks: typeof next === 'function' ? next(ref.current.bookmarks) : next }, true);
  }, [update]);

  const prevAdapterRef = useRef(adapterName);
  useEffect(() => {
    const prev = prevAdapterRef.current;
    prevAdapterRef.current = adapterName;
    if (!prev || !adapterName || prev === adapterName) return;
    const { text, attachments, bookmarks, dirty } = ref.current;
    if (dirty || text.trim() || attachments.length > 0 || bookmarks.length > 0) {
      ref.current.dirty = true;
      flushSave();
    }
  }, [adapterName, flushSave]);

  useEffect(() => {
    const unsub = ACPBridge.onConversationNotes((e) => {
      const payload = e.detail.payload;
      if (payload.conversationId !== conversationId) return;
      if (payload.storedBookmarkTargets) {
        const targets = payload.storedBookmarkTargets;
        let changed = false;
        const merged = ref.current.bookmarks.map((item) => {
          const stored = item.kind === 'image' && item.target.startsWith('data:') ? targets[item.id] : undefined;
          if (!stored) return item;
          changed = true;
          return { ...item, target: stored };
        });
        if (!changed) return;
        ref.current.bookmarks = merged;
        setState((prev) => ({ ...prev, bookmarks: merged }));
        return;
      }
      if (payload.updatedBookmarks) {
        const nextBookmarks = payload.updatedBookmarks;
        ref.current.bookmarks = nextBookmarks;
        ref.current.bookmarksDirty = false;
        setState((prev) => ({ ...prev, bookmarks: nextBookmarks }));
        return;
      }
      if (ref.current.dirty) return;
      const text = payload.text ?? '';
      const formatting = payload.formatting ?? [];
      const attachments = payload.attachments ?? [];
      const bookmarks = payload.bookmarks ?? [];
      if (
        text === ref.current.text &&
        JSON.stringify(formatting) === JSON.stringify(ref.current.formatting) &&
        JSON.stringify(attachments) === JSON.stringify(ref.current.attachments) &&
        JSON.stringify(bookmarks) === JSON.stringify(ref.current.bookmarks)
      ) {
        return;
      }
      const loaded = { text, formatting, attachments, bookmarks };
      Object.assign(ref.current, loaded);
      setState((prev) => ({ ...prev, ...loaded, loadRevision: prev.loadRevision + 1 }));
    });
    if (ref.current.dirty) flushSave();
    else ACPBridge.loadConversationNotes(conversationId, projectPath);
    window.addEventListener('blur', flushSave);
    window.addEventListener('pagehide', flushSave);
    return () => {
      unsub();
      window.removeEventListener('blur', flushSave);
      window.removeEventListener('pagehide', flushSave);
      flushSave();
    };
  }, [conversationId, projectPath, flushSave]);

  return { ...state, setText, setAttachments, setBookmarks, flush: flushSave };
}
