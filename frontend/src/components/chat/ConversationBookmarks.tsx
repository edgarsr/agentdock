import { memo, useContext, useState, useSyncExternalStore } from 'react';
import type { ClipboardEvent as ReactClipboardEvent } from 'react';
import { BookmarkX, Copy, EllipsisVertical, FileText, Globe, ImageOff, MessageSquare, Pencil, Plus, X } from 'lucide-react';
import type { ConversationNotesController } from '../../hooks/useConversationNotes';
import { useProjectBookmarks } from '../../hooks/useProjectBookmarks';
import { conversationKeyOf } from '../../types/chat';
import type { ChatTab, ConversationBookmark, HistorySessionMeta, Message } from '../../types/chat';
import { ACPBridge } from '../../utils/bridge';
import { chatUrl, formatChatTarget, parseChatLinkTarget } from '../../utils/chatLinks';
import { localFileHref, parseLocalFileTarget } from '../../utils/linkClicks';
import { openFile } from '../../utils/openFile';
import { createBookmarkId, parsePromptTarget, promptBookmarkTitle } from '../../utils/promptBookmarks';
import { storedImageUrl } from '../../utils/imageUrls';
import { BrowserBaseUrl, ConversationTitlesContext, useChatUi } from '../ChatLink';
import { RowAction, rowButtonClassName, rowFocusClassName, sidebarRowClassName } from '../tabbar/rows';
import { getAgentIcon } from '../tabbar/TabIcons';
import { useTabReordering } from '../tabbar/useTabReordering';
import { Button } from '../ui/Button';
import { Checkbox } from '../ui/Checkbox';
import { FormDialog } from '../ui/FormDialog';
import { PopupMenu, popupMenuActions } from '../ui/PopupMenu';
import { Radio } from '../ui/Radio';
import { Tooltip } from './shared/Tooltip';

interface BookmarkFormState {
  id: string | null;
  target: string;
  title: string;
  openIn: 'ide' | 'browser';
  global: boolean;
}

const EMPTY_FORM: BookmarkFormState = { id: null, target: '', title: '', openIn: 'ide', global: false };
const isWebUrl = (value: string) => /^https?:\/\//i.test(value.trim());
const formRowClassName = 'grid grid-cols-[72px_minmax(0,1fr)] items-center gap-2 section-medium:grid-cols-1 section-medium:gap-1';
const BOOKMARK_ICONS = { url: Globe, chat: MessageSquare, file: FileText, image: FileText } as const;

const subscribeProjectBasePath = (onChange: () => void) => {
  window.addEventListener('agent-dock-project-base-path', onChange);
  return () => window.removeEventListener('agent-dock-project-base-path', onChange);
};

function bookmarkLabel(
  bookmark: ConversationBookmark,
  conversationId: string,
  prompts: Message[],
  conversationTitles: ReadonlyMap<string, string>,
): string {
  const title = bookmark.title.trim();
  if (title) return title;
  if (bookmark.kind === 'url') return bookmark.target.replace(/^https?:\/\/(www\.)?/i, '').replace(/\/$/, '') || bookmark.target;
  if (bookmark.kind === 'chat') {
    const chat = parseChatLinkTarget(bookmark.target);
    if (!chat) return bookmark.target;
    if (chat.conversationId === conversationId && chat.promptNumber !== undefined) {
      return promptBookmarkTitle(chat.promptNumber, prompts[chat.promptNumber - 1]);
    }
    const name = conversationTitles.get(chat.conversationId)?.trim() || chat.conversationId;
    return chat.promptNumber !== undefined ? `${name} · #${chat.promptNumber}` : name;
  }
  const parsed = parseLocalFileTarget(bookmark.target);
  const raw = (parsed?.path ?? bookmark.target.trim()).replace(/[\\/]+$/, '');
  const name = raw.split(/[\\/]/).pop() || raw;
  return parsed?.line !== undefined ? `${name}:${parsed.line + 1}` : name;
}

export function ConversationBookmarks({
  conversationId,
  notes,
  prompts,
  historyList,
  chats,
  onOpenConversation,
  onOpenImage,
  previewImage,
}: {
  conversationId: string;
  notes: ConversationNotesController;
  prompts: Message[];
  historyList: HistorySessionMeta[];
  chats: ChatTab[];
  onOpenConversation: (conversationId: string, promptNumber?: number) => void;
  onOpenImage: (src: string) => void;
  previewImage: string | null;
}) {
  const [form, setForm] = useState<BookmarkFormState | null>(null);
  const projectBasePath = useSyncExternalStore(subscribeProjectBasePath, () => window.__PROJECT_BASE_PATH ?? '');
  const browserBaseUrl = useContext(BrowserBaseUrl);
  const conversationTitles = useContext(ConversationTitlesContext);
  const { availableAgents } = useChatUi();
  const projectBookmarks = useProjectBookmarks();

  const resolveChatLink = (value: string) =>
    parseChatLinkTarget(value, { baseUrl: browserBaseUrl, hasConversation: (id) => conversationTitles.has(id) });

  const bookmarkHref = (bookmark: ConversationBookmark): string | null => {
    if (bookmark.kind === 'url') return isWebUrl(bookmark.target) ? bookmark.target.trim() : null;
    if (bookmark.kind === 'file') return localFileHref(bookmark.target, projectBasePath);
    if (bookmark.kind === 'chat') {
      const chat = parseChatLinkTarget(bookmark.target);
      return chat && browserBaseUrl ? chatUrl(chat.conversationId, browserBaseUrl, chat.promptNumber) : null;
    }
    return null;
  };

  const openBookmark = (bookmark: ConversationBookmark) => {
    const chat = bookmark.kind === 'chat' || bookmark.kind === 'url' ? resolveChatLink(bookmark.target) : null;
    if (chat) return void onOpenConversation(chat.conversationId, chat.promptNumber);
    if (bookmark.kind === 'url') return void window.__openUrl?.(bookmark.target);
    const parsed = parseLocalFileTarget(bookmark.target);
    openFile(parsed?.path ?? bookmark.target, parsed?.line, bookmark.openIn === 'browser');
  };

  const linkBookmarks = notes.bookmarks.filter((item) => item.kind in BOOKMARK_ICONS && item.kind !== 'image');
  const imageBookmarks = notes.bookmarks.filter((item) => item.kind === 'image');
  const hasLinkBookmarks = projectBookmarks.length > 0 || linkBookmarks.length > 0;
  const hasAnyBookmarks = hasLinkBookmarks || imageBookmarks.length > 0;

  const setScopeBookmarks = (isGlobal: boolean, update: (list: ConversationBookmark[]) => ConversationBookmark[]) =>
    isGlobal ? ACPBridge.saveProjectBookmarks(update(projectBookmarks)) : notes.setBookmarks(update);

  const reorder = (isGlobal: boolean) => (draggedId: string, targetId: string, position: 'before' | 'after') => {
    const list = isGlobal ? projectBookmarks : notes.bookmarks;
    const from = list.findIndex((item) => item.id === draggedId);
    if (from < 0) return;
    const next = [...list];
    const [moved] = next.splice(from, 1);
    const to = next.findIndex((item) => item.id === targetId);
    if (to < 0) return;
    next.splice(position === 'before' ? to : to + 1, 0, moved);
    setScopeBookmarks(isGlobal, () => next);
  };

  const globalDrag = useTabReordering('vertical', reorder(true));
  const localDrag = useTabReordering('vertical', reorder(false));

  const trimmedTarget = form?.target.trim() ?? '';
  const chatLink = resolveChatLink(trimmedTarget);
  const webUrl = !chatLink && isWebUrl(trimmedTarget);
  const localPromptNumber = !chatLink && !webUrl ? parsePromptTarget(trimmedTarget) : null;
  const isLocalFile = !chatLink && !webUrl && localPromptNumber === null && parseLocalFileTarget(trimmedTarget) !== null;

  const submitForm = () => {
    if (!form || !trimmedTarget) return;
    const resolvedChat = chatLink ?? (localPromptNumber !== null ? { conversationId, promptNumber: localPromptNumber } : null);
    const kind: ConversationBookmark['kind'] = resolvedChat ? 'chat' : webUrl ? 'url' : 'file';
    const isGlobal = form.global;
    const wasGlobal = form.id !== null && projectBookmarks.some((b) => b.id === form.id);
    const item: ConversationBookmark = {
      id: form.id ?? createBookmarkId(),
      kind,
      target: resolvedChat ? formatChatTarget(resolvedChat.conversationId, resolvedChat.promptNumber) : trimmedTarget,
      title: form.title.trim(),
      openIn: kind === 'file' ? form.openIn : undefined,
    };
    if (form.id && wasGlobal !== isGlobal) setScopeBookmarks(wasGlobal, (list) => list.filter((b) => b.id !== form.id));
    setScopeBookmarks(isGlobal, (list) => (
      form.id && wasGlobal === isGlobal
        ? list.map((b) => (b.id === form.id ? item : b))
        : [...list.filter((b) => b.id !== item.id), item]
    ));
    setForm(null);
  };

  const handleDelete = (id: string, isGlobal = false) => {
    setScopeBookmarks(isGlobal, (list) => list.filter((item) => item.id !== id));
    if (form?.id === id) setForm(null);
  };

  const handleImagePaste = (event: ReactClipboardEvent, closeDialog = false) => {
    if (event.clipboardData?.getData('text/plain')) return;
    const files = Array.from(event.clipboardData?.items || [])
      .filter((item) => item.type.startsWith('image/'))
      .map((item) => item.getAsFile())
      .filter((file): file is File => file !== null);
    if (files.length === 0) return;

    event.preventDefault();
    event.stopPropagation();
    Promise.all(files.map((file) => new Promise<string | null>((resolve) => {
      const reader = new FileReader();
      reader.onload = () => resolve(typeof reader.result === 'string' ? reader.result : null);
      reader.onerror = () => resolve(null);
      reader.readAsDataURL(file);
    }))).then((urls) => {
      const added = urls.flatMap((target): ConversationBookmark[] =>
        target ? [{ id: createBookmarkId(), kind: 'image', title: '', target }] : []);
      if (added.length === 0) return;
      notes.setBookmarks((prev) => [...prev, ...added]);
    });
    if (closeDialog) setForm(null);
  };

  const chatAgentId = (target: string): string | undefined => {
    const chat = parseChatLinkTarget(target);
    if (!chat) return undefined;
    const open = chats.find((item) => !item.closed && conversationKeyOf(item) === chat.conversationId);
    if (open?.agentId) return open.agentId;
    return historyList.find((item) => item.conversationId === chat.conversationId)?.adapterName || undefined;
  };

  const renderBookmarkLink = (bookmark: ConversationBookmark, shouldSuppressClick: (id: string) => boolean) => {
    const href = bookmarkHref(bookmark);
    const agentId = bookmark.kind === 'chat' ? chatAgentId(bookmark.target) : undefined;
    const hasAgent = Boolean(agentId && availableAgents.some((agent) => agent.id === agentId));
    const Icon = BOOKMARK_ICONS[bookmark.kind] ?? FileText;
    const content = (
      <>
        {hasAgent
          ? <span className="flex items-center justify-center">{getAgentIcon(agentId, availableAgents)}</span>
          : <Icon size={14} className="shrink-0 text-foreground-secondary" aria-hidden="true" />}
        <span className="min-w-0 truncate">{bookmarkLabel(bookmark, conversationId, prompts, conversationTitles)}</span>
      </>
    );
    if (!href) {
      return (
        <button type="button" onClick={() => { if (!shouldSuppressClick(bookmark.id)) openBookmark(bookmark); }} className={rowButtonClassName}>
          {content}
        </button>
      );
    }
    return (
      <a
        href={href}
        target="_blank"
        rel="noopener noreferrer"
        draggable={false}
        data-managed-link
        onClick={(event) => {
          if (shouldSuppressClick(bookmark.id)) {
            event.preventDefault();
          } else if (bookmark.kind !== 'url' || window.__AGENT_DOCK_CLIENT === 'jcef' || resolveChatLink(bookmark.target)) {
            event.preventDefault();
            openBookmark(bookmark);
          }
        }}
        className={`${rowButtonClassName} text-foreground hover:no-underline`}
      >
        {content}
      </a>
    );
  };

  const renderBookmarkRows = (items: ConversationBookmark[], isGlobal: boolean, drag: typeof globalDrag) => items.length > 0 && (
    <div ref={drag.listRef}>
      {items.map((bookmark) => (
        <div
          key={bookmark.id}
          data-reorder-tab-id={bookmark.id}
          onPointerDown={(event) => {
            // React events bubble out of the portaled row menu too, hence `[role=menu]`.
            if (!(event.target as HTMLElement).closest('[data-row-action], [role=menu]')) drag.startReordering(bookmark.id, event);
          }}
          className={`group ${sidebarRowClassName(false)} select-none`}
        >
          {drag.dropTarget?.id === bookmark.id && (
            <span aria-hidden="true" className={`pointer-events-none absolute inset-x-0 z-10 h-px bg-primary ${drag.dropTarget.position === 'before' ? 'top-0' : 'bottom-0'}`} />
          )}
          {renderBookmarkLink(bookmark, drag.shouldSuppressClick)}
          <PopupMenu
            renderTrigger={(trigger) => (
              <RowAction label="Bookmark actions" tooltip="More actions" menu={false} className="group-reveal:mr-1.5" trigger={trigger}>
                <EllipsisVertical size={14} aria-hidden="true" />
              </RowAction>
            )}
          >
            {popupMenuActions([
              {
                label: 'Copy',
                icon: <Copy size={13} aria-hidden="true" />,
                onClick: () => {
                  const text = bookmark.kind === 'chat' ? (bookmarkHref(bookmark) ?? bookmark.target) : bookmark.target;
                  navigator.clipboard?.writeText(text).catch(() => {});
                },
              },
              {
                label: 'Edit',
                icon: <Pencil size={13} aria-hidden="true" />,
                onClick: () => setForm({
                  id: bookmark.id,
                  target: bookmark.target,
                  title: bookmark.title,
                  openIn: bookmark.openIn ?? 'ide',
                  global: isGlobal,
                }),
              },
              {
                label: isGlobal ? 'Remove from all chats' : 'Remove',
                icon: <BookmarkX size={13} aria-hidden="true" />,
                onClick: () => handleDelete(bookmark.id, isGlobal),
              },
            ], true)}
          </PopupMenu>
        </div>
      ))}
    </div>
  );

  return (
    // Shrinks once the notes below reach their minimum height; then only the list scrolls.
    <div tabIndex={-1} onPaste={(event) => { if (!form) handleImagePaste(event); }} className="flex min-h-0 flex-col gap-1.5 outline-none">
      {!hasAnyBookmarks ? (
        <button
          type="button"
          onClick={() => setForm(EMPTY_FORM)}
          className={`flex h-8 w-full shrink-0 items-center justify-center gap-1.5 rounded-[4px] border border-dashed border-border
            px-2 text-foreground-secondary transition-colors hover:border-foreground-secondary hover:bg-hover hover:text-foreground ${rowFocusClassName}`}
        >
          <Plus size={13} aria-hidden="true" className="shrink-0" />
          <span className="truncate">Add bookmark</span>
        </button>
      ) : (
        <>
          <div className="flex min-h-6 shrink-0 items-center justify-between gap-2 text-foreground-secondary">
            <span className="truncate">Bookmarks</span>
            <Tooltip content="Add bookmark" variant="minimal" placement="bottom" className="-mr-0.5">
              <button
                type="button"
                aria-label="Add bookmark"
                onClick={() => setForm(EMPTY_FORM)}
                className={`flex h-6 w-6 items-center justify-center rounded-[4px] text-foreground-secondary hover:bg-hover hover:text-foreground ${rowFocusClassName}`}
              >
                <Plus size={14} aria-hidden="true" />
              </button>
            </Tooltip>
          </div>
          <div className="-mx-2 min-h-0 overflow-y-auto">
            {renderBookmarkRows(projectBookmarks, true, globalDrag)}
            {renderBookmarkRows(linkBookmarks, false, localDrag)}

            {imageBookmarks.length > 0 && (
              <div className={`mx-2 grid grid-cols-[repeat(auto-fill,64px)] gap-1.5 ${hasLinkBookmarks ? 'mt-4' : ''}`}>
                {imageBookmarks.map((bookmark) => (
                  <div
                    key={bookmark.id}
                    className="group relative aspect-square overflow-hidden rounded-[4px] border border-border bg-background-secondary"
                  >
                    <BookmarkedImage target={bookmark.target} onOpen={onOpenImage} previewImage={previewImage} />
                    <Tooltip content="Remove bookmark" variant="minimal" className="absolute right-0.5 top-0.5">
                      <button
                        type="button"
                        aria-label="Remove bookmarked image"
                        onClick={(event) => {
                          event.stopPropagation();
                          handleDelete(bookmark.id);
                        }}
                        className={`flex h-4 w-4 items-center justify-center rounded-[3px]
                          bg-secondary text-foreground-secondary opacity-0 transition-opacity
                          hover:bg-hover hover:text-foreground group-reveal:opacity-100 ${rowFocusClassName}`}
                      >
                        <X size={11} aria-hidden="true" />
                      </button>
                    </Tooltip>
                  </div>
                ))}
              </div>
            )}
          </div>
        </>
      )}

      <FormDialog
        isOpen={form !== null}
        title={form?.id ? 'Edit Bookmark' : 'New Bookmark'}
        onClose={() => setForm(null)}
        footer={(
          <>
            <Button onClick={submitForm} disabled={!trimmedTarget} variant="primary">Save</Button>
            <Button onClick={() => setForm(null)} variant="secondary">Cancel</Button>
          </>
        )}
      >
        {form && (
          <div
            className="flex flex-col gap-3"
            onKeyDown={(event) => {
              if (event.key === 'Enter') {
                event.preventDefault();
                submitForm();
              }
            }}
          >
            <div className={formRowClassName}>
              <span className="text-foreground-secondary">Link <span className="text-error" aria-hidden="true">*</span></span>
              <input
                name="bookmark-target"
                data-autofocus="true"
                value={form.target}
                onChange={(event) => setForm({ ...form, target: event.target.value })}
                onPaste={(event) => { if (!form.id) handleImagePaste(event, true); }}
                placeholder={form.id ? 'URL, file path, or #prompt' : 'URL, file path, #prompt, or paste image'}
                required
                aria-required="true"
              />
            </div>

            <div className={formRowClassName}>
              <span className="text-foreground-secondary">Title</span>
              <input
                name="bookmark-title"
                value={form.title}
                onChange={(event) => setForm({ ...form, title: event.target.value })}
              />
            </div>

            {isLocalFile && (
              <div className={formRowClassName}>
                <span className="text-foreground-secondary">Open with</span>
                <div className="flex flex-wrap items-center gap-x-4 gap-y-1">
                  {(['ide', 'browser'] as const).map((mode) => (
                    <label key={mode} className="inline-flex cursor-pointer items-center gap-1.5">
                      <Radio name="bookmark-open-in" checked={form.openIn === mode} onCheckedChange={() => setForm({ ...form, openIn: mode })} />
                      <span>{mode === 'ide' ? 'IDE' : 'Browser'}</span>
                    </label>
                  ))}
                </div>
              </div>
            )}

            <div className={formRowClassName}>
              <span className="section-medium:hidden" aria-hidden="true" />
              <label className="inline-flex cursor-pointer items-center gap-2">
                <Checkbox checked={form.global} onCheckedChange={(global) => setForm({ ...form, global })} className="!top-0" />
                <span>Show in all chats</span>
              </label>
            </div>
          </div>
        )}
      </FormDialog>
    </div>
  );
}

const BookmarkedImage = memo(function BookmarkedImage({
  target,
  onOpen,
  previewImage,
}: {
  target: string;
  onOpen: (src: string) => void;
  previewImage: string | null;
}) {
  const src = target.startsWith('data:') ? target : storedImageUrl(target);
  const [failedSrc, setFailedSrc] = useState<string | null>(null);

  if (failedSrc === src) {
    return (
      <Tooltip content="Image unavailable" variant="minimal" className="flex h-full w-full">
        <div className="flex h-full w-full items-center justify-center text-foreground-secondary">
          <ImageOff size={15} aria-hidden="true" />
        </div>
      </Tooltip>
    );
  }
  const isOpen = previewImage === src;
  return (
    <button
      type="button"
      onClick={() => onOpen(src)}
      aria-label={isOpen ? 'Close bookmarked image' : 'Open bookmarked image'}
      className={`block h-full w-full ${isOpen ? 'cursor-zoom-out' : 'cursor-zoom-in'} ${rowFocusClassName}`}
    >
      <img src={src} alt="" loading="lazy" onError={() => setFailedSrc(src)} className="h-full w-full object-cover" />
    </button>
  );
});
