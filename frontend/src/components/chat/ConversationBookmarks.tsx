import { memo, useState, useSyncExternalStore } from 'react';
import type { ClipboardEvent as ReactClipboardEvent } from 'react';
import { Copy, EllipsisVertical, FileText, Globe, ImageOff, MessageSquare, Pencil, Plus, Trash2, X } from 'lucide-react';
import type { ConversationNotesController } from '../../hooks/useConversationNotes';
import type { ConversationBookmark, Message } from '../../types/chat';
import { localFileHref, parseLocalFileTarget } from '../../utils/linkClicks';
import { openFile } from '../../utils/openFile';
import { createBookmarkId, parsePromptTarget, promptBookmarkTitle } from '../../utils/promptBookmarks';
import { storedImageUrl } from '../../utils/imageUrls';
import { RowAction, rowButtonClassName, rowFocusClassName, sidebarRowClassName } from '../tabbar/rows';
import { useTabReordering } from '../tabbar/useTabReordering';
import { Button } from '../ui/Button';
import { FormDialog } from '../ui/FormDialog';
import { PopupMenu, popupMenuActions } from '../ui/PopupMenu';
import { Radio } from '../ui/Radio';
import { Tooltip } from './shared/Tooltip';

interface BookmarkFormState {
  id: string | null;
  target: string;
  title: string;
  openIn: 'ide' | 'browser';
}

const isWebUrl = (value: string) => /^https?:\/\//i.test(value.trim());
const formRowClassName = 'grid grid-cols-[72px_minmax(0,1fr)] items-center gap-2 section-medium:grid-cols-1 section-medium:gap-1';
const BOOKMARK_ICONS = { url: Globe, prompt: MessageSquare, file: FileText, image: FileText } as const;

const subscribeProjectBasePath = (onChange: () => void) => {
  window.addEventListener('agent-dock-project-base-path', onChange);
  return () => window.removeEventListener('agent-dock-project-base-path', onChange);
};

function bookmarkLabel(bookmark: ConversationBookmark, prompts: Message[]): string {
  const title = bookmark.title.trim();
  if (title) return title;
  if (bookmark.kind === 'url') return bookmark.target.replace(/^https?:\/\/(www\.)?/i, '').replace(/\/$/, '') || bookmark.target;
  if (bookmark.kind === 'prompt') {
    const promptNumber = parsePromptTarget(bookmark.target);
    return promptNumber !== null ? promptBookmarkTitle(promptNumber, prompts[promptNumber - 1]) : bookmark.target;
  }
  const parsed = parseLocalFileTarget(bookmark.target);
  const raw = (parsed?.path ?? bookmark.target.trim()).replace(/[\\/]+$/, '');
  const name = raw.split(/[\\/]/).pop() || raw;
  return parsed?.line !== undefined ? `${name}:${parsed.line + 1}` : name;
}

function openBookmark(bookmark: ConversationBookmark, onOpenPrompt: (promptNumber: number) => void) {
  if (bookmark.kind === 'url') {
    window.__openUrl?.(bookmark.target);
    return;
  }
  if (bookmark.kind === 'prompt') {
    const promptNumber = parsePromptTarget(bookmark.target);
    if (promptNumber !== null) onOpenPrompt(promptNumber);
    return;
  }
  const parsed = parseLocalFileTarget(bookmark.target);
  openFile(parsed?.path ?? bookmark.target, parsed?.line, bookmark.openIn === 'browser');
}

export function ConversationBookmarks({
  notes,
  prompts,
  onOpenPrompt,
  onOpenImage,
  previewImage,
}: {
  notes: ConversationNotesController;
  prompts: Message[];
  onOpenPrompt: (promptNumber: number) => void;
  onOpenImage: (src: string) => void;
  previewImage: string | null;
}) {
  const [form, setForm] = useState<BookmarkFormState | null>(null);
  const projectBasePath = useSyncExternalStore(subscribeProjectBasePath, () => window.__PROJECT_BASE_PATH ?? '');
  const linkBookmarks = notes.bookmarks.filter((item) => item.kind !== 'image');
  const imageBookmarks = notes.bookmarks.filter((item) => item.kind === 'image');

  const reorder = (draggedId: string, targetId: string, position: 'before' | 'after') => {
    const sourceIndex = notes.bookmarks.findIndex((item) => item.id === draggedId);
    if (sourceIndex < 0) return;
    const next = [...notes.bookmarks];
    const [moved] = next.splice(sourceIndex, 1);
    const targetIndex = next.findIndex((item) => item.id === targetId);
    if (targetIndex < 0) return;
    next.splice(position === 'before' ? targetIndex : targetIndex + 1, 0, moved);
    notes.setBookmarks(next);
  };

  const { listRef, dropTarget, startReordering, shouldSuppressClick } = useTabReordering('vertical', reorder);

  const trimmedTarget = form?.target.trim() ?? '';
  const webUrl = isWebUrl(trimmedTarget);
  const isPromptLink = !webUrl && parsePromptTarget(trimmedTarget) !== null;
  const isLocalFile = !webUrl && !isPromptLink && parseLocalFileTarget(trimmedTarget) !== null;

  const submitForm = () => {
    if (!form || !trimmedTarget) return;
    const kind: ConversationBookmark['kind'] = webUrl ? 'url' : isPromptLink ? 'prompt' : 'file';
    const item: ConversationBookmark = {
      id: form.id ?? createBookmarkId(),
      kind,
      target: trimmedTarget,
      title: form.title.trim(),
      openIn: kind === 'file' ? form.openIn : undefined,
    };
    notes.setBookmarks(form.id
      ? notes.bookmarks.map((b) => (b.id === form.id ? item : b))
      : [...notes.bookmarks, item]);
    setForm(null);
  };

  const handleDelete = (id: string) => {
    notes.setBookmarks(notes.bookmarks.filter((item) => item.id !== id));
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

  const renderBookmarkLink = (bookmark: ConversationBookmark) => {
    const href = bookmark.kind === 'url'
      ? (isWebUrl(bookmark.target) ? bookmark.target.trim() : null)
      : bookmark.kind === 'file' ? localFileHref(bookmark.target, projectBasePath) : null;
    const Icon = BOOKMARK_ICONS[bookmark.kind];
    const content = (
      <>
        <Icon size={14} className="shrink-0 text-foreground-secondary" aria-hidden="true" />
        <span className="min-w-0 truncate">{bookmarkLabel(bookmark, prompts)}</span>
      </>
    );
    if (!href) {
      return (
        <button type="button" onClick={() => { if (!shouldSuppressClick(bookmark.id)) openBookmark(bookmark, onOpenPrompt); }} className={rowButtonClassName}>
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
        data-bookmark-link
        onClick={(event) => {
          if (shouldSuppressClick(bookmark.id)) {
            event.preventDefault();
          } else if (bookmark.kind === 'file' || window.__AGENT_DOCK_CLIENT === 'jcef') {
            event.preventDefault();
            openBookmark(bookmark, onOpenPrompt);
          }
        }}
        className={`${rowButtonClassName} text-foreground hover:no-underline`}
      >
        {content}
      </a>
    );
  };

  return (
    // Shrinks once the notes below reach their minimum height; then only the list scrolls.
    <div tabIndex={-1} onPaste={(event) => { if (!form) handleImagePaste(event); }} className="flex min-h-0 flex-col gap-1.5 outline-none">
      {notes.bookmarks.length === 0 ? (
        <button
          type="button"
          onClick={() => setForm({ id: null, target: '', title: '', openIn: 'ide' })}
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
                onClick={() => setForm({ id: null, target: '', title: '', openIn: 'ide' })}
                className={`flex h-6 w-6 items-center justify-center rounded-[4px] text-foreground-secondary hover:bg-hover hover:text-foreground ${rowFocusClassName}`}
              >
                <Plus size={14} aria-hidden="true" />
              </button>
            </Tooltip>
          </div>
          <div className="-mx-2 min-h-0 overflow-y-auto">
          {linkBookmarks.length > 0 && (
            <div ref={listRef}>
              {linkBookmarks.map((bookmark) => (
                <div
                  key={bookmark.id}
                  data-reorder-tab-id={bookmark.id}
                  onPointerDown={(event) => {
                    // React events bubble out of the portaled row menu too, hence `[role=menu]`.
                    if (!(event.target as HTMLElement).closest('[data-row-action], [role=menu]')) startReordering(bookmark.id, event);
                  }}
                  className={`group ${sidebarRowClassName(false)} select-none`}
                >
                  {dropTarget?.id === bookmark.id && (
                    <span aria-hidden="true" className={`pointer-events-none absolute inset-x-0 z-10 h-px bg-primary ${dropTarget.position === 'before' ? 'top-0' : 'bottom-0'}`} />
                  )}
                  {renderBookmarkLink(bookmark)}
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
                        onClick: () => { navigator.clipboard?.writeText(bookmark.target).catch(() => {}); },
                      },
                      {
                        label: 'Edit',
                        icon: <Pencil size={13} aria-hidden="true" />,
                        onClick: () => setForm({
                          id: bookmark.id,
                          target: bookmark.target,
                          title: bookmark.title,
                          openIn: bookmark.openIn ?? 'ide',
                        }),
                      },
                      {
                        label: 'Delete',
                        icon: <Trash2 size={13} aria-hidden="true" />,
                        onClick: () => handleDelete(bookmark.id),
                      },
                    ], true)}
                  </PopupMenu>
                </div>
              ))}
            </div>
          )}

          {imageBookmarks.length > 0 && (
            <div className={`mx-2 grid grid-cols-[repeat(auto-fill,64px)] gap-1.5 ${linkBookmarks.length > 0 ? 'mt-4' : ''}`}>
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
        title={form?.id ? 'Edit Chat Bookmark' : 'New Chat Bookmark'}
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
                placeholder=""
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
