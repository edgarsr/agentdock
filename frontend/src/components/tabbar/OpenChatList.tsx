import { useMemo, useState } from 'react';
import type { PointerEvent as ReactPointerEvent } from 'react';
import { EllipsisVertical, Loader2, X } from 'lucide-react';
import { conversationKeyOf } from '../../types/chat';
import type { AgentOption, ChatTab, HistorySessionMeta, TabUiFlags } from '../../types/chat';
import { ACPBridge } from '../../utils/bridge';
import { requestConversationExport, useExportingConversations } from '../../utils/conversationExport';
import { focusChatOutput } from '../../hooks/useShortcuts';
import ConfirmationModal from '../ConfirmationModal';
import { ChatLink } from '../ChatLink';
import { PopupMenu } from '../ui/PopupMenu';
import { Tooltip } from '../chat/shared/Tooltip';
import { getTabIcon, PinIcon } from './TabIcons';
import { TabTitleInput } from './TabTitleInput';
import { useTabReordering } from './useTabReordering';
import { ConversationMenuItems, historyGroups } from '../history/historyGroups';
import { menuRowClassName, rowButtonClassName, rowFocusClassName, RowAction, sidebarRowClassName } from './rows';

export interface OpenChatListProps {
  /** Open chats and closed pinned ones. */
  chats: ChatTab[];
  historyList: HistorySessionMeta[];
  tabUi: Record<string, TabUiFlags>;
  activeTabId: string;
  agents: AgentOption[];
  onSelectTab: (id: string) => void;
  onReorderTabs: (draggedId: string, targetId: string, position: 'before' | 'after') => void;
  onCloseTab: (id: string) => void;
  onCloseAllChats: () => void;
  onRenameTab: (tabId: string, title: string) => void;
}

/**
 * An open chat's HTML export, permission request, reply in progress, queued prompts or unread reply, the first of them;
 * `className` places it.
 */
export function ChatStatusIndicator({ flags, exporting = false, tooltipPlacement, className }: {
  flags: TabUiFlags | undefined;
  exporting?: boolean;
  tooltipPlacement?: 'top' | 'bottom';
  className: string;
}) {
  const box = 'flex h-3.5 w-3.5 shrink-0 items-center justify-center self-center';
  if (exporting) {
    return (
      <Tooltip variant="minimal" placement={tooltipPlacement} content="Exporting HTML…"
        className={`shrink-0 self-center cursor-default ${className}`}>
        <span data-open-chat-status role="img" aria-label="Exporting HTML" className={box}>
          <Loader2 size={14} className="animate-spin text-foreground-secondary" aria-hidden="true" />
        </span>
      </Tooltip>
    );
  }
  if (flags?.warning) return <span className={`${box} ${className}`}><span className="h-2 w-2 rounded-full bg-warning" /></span>;
  if (flags?.processing) return <span className={`${box} ${className}`}><span className="h-2 w-2 rounded-full bg-foreground-secondary animate-pulse" /></span>;
  if (flags?.queued) {
    return (
      <Tooltip variant="minimal" placement={tooltipPlacement} content="Queued prompts"
        className={`shrink-0 self-center cursor-default ${className}`}>
        <span data-open-chat-status role="img" aria-label="Queued prompts" className={box}>
          <span className="h-2 w-2 rounded-full border border-foreground-secondary" />
        </span>
      </Tooltip>
    );
  }
  if (flags?.unread) return <span className={`${box} ${className}`}><span className="h-2 w-2 rounded-full bg-sky-500" /></span>;
  return null;
}

export interface PendingDeleteChat {
  conversationId: string;
  projectPath: string;
  open: boolean;
}

export function DeleteChatModal({ pending, onClose }: {
  pending: PendingDeleteChat | null;
  onClose: () => void;
}) {
  return (
    <ConfirmationModal
      isOpen={pending !== null}
      title="Delete Chat"
      message={`Do you want to delete this chat?${
        pending?.open ? '\nThis chat is open and will be closed before deletion.' : ''
      }`}
      onConfirm={() => {
        if (!pending) return;
        ACPBridge.deleteHistoryConversations(pending.projectPath, [pending.conversationId]);
        onClose();
      }}
      confirmLabel="Yes"
      cancelLabel="No"
      onCancel={onClose}
    />
  );
}

/**
 * The header names the listed chats and offers "Close all" while any chat is open. Pinned chats always show
 * the pin (unpinning them) before the status indicator; closed ones have no close button. Pinning, renaming, exporting,
 * moving to a group, opening in the terminal and deleting sit in a row menu, in the sidebar and in the tab bar menu
 * (`onAction` given, closing the menu). In the sidebar rows can be reordered by dragging.
 */
export function OpenChatList({
  chats,
  historyList,
  tabUi,
  activeTabId,
  agents,
  onSelectTab,
  onReorderTabs,
  onCloseTab,
  onCloseAllChats,
  onRenameTab,
  onAction,
}: OpenChatListProps & { onAction?: () => void }) {
  const [renamingTabId, setRenamingTabId] = useState<string | null>(null);
  const [pendingDeleteChat, setPendingDeleteChat] = useState<PendingDeleteChat | null>(null);
  const {
    listRef,
    dropTarget,
    startReordering,
    shouldSuppressClick,
  } = useTabReordering('vertical', onReorderTabs);
  const sidebar = !onAction;
  const itemRole = onAction ? 'menuitem' : undefined;
  const tooltipPlacement = sidebar ? 'top' : 'bottom';
  const historyByConversationId = new Map(historyList.map((item) => [item.conversationId, item]));
  const groups = useMemo(() => historyGroups(historyList), [historyList]);
  const exportingConversations = useExportingConversations();

  if (chats.length === 0) return null;

  const hasPinned = chats.some((chat) => historyByConversationId.get(conversationKeyOf(chat))?.pinned);
  const openCount = chats.filter((chat) => !chat.closed).length;
  const heading = !hasPinned ? 'Open chats' : openCount === 0 ? 'Pinned chats' : 'Pinned & open chats';

  // React events bubble out of the portaled row menu too, hence `[role=menu]`.
  const handlePointerDown = (id: string, event: ReactPointerEvent<HTMLDivElement>) => {
    if (!sidebar || event.button !== 0
      || (event.target as HTMLElement).closest('[data-row-action], [data-open-chat-status], input, [role=menu]')) {
      return;
    }
    startReordering(id, event);
  };

  return (
    <div className={sidebar ? undefined : 'mb-1'}>
      <div className="flex min-h-7 items-center pl-3.5 pr-3 text-ide-small text-foreground-secondary">
        <span className="min-w-0 flex-1 truncate">{heading}</span>
        {openCount > 0 ? (
          <Tooltip variant="minimal" placement="bottom" content="Close all">
            <button
              type="button"
              onClick={() => {
                onCloseAllChats();
                onAction?.();
              }}
              className={`flex h-5 w-6 items-center justify-center rounded text-foreground-secondary hover:text-foreground ${rowFocusClassName}`}
              aria-label="Close all"
              role={itemRole}
            >
              <X size={14} aria-hidden="true" />
            </button>
          </Tooltip>
        ) : null}
      </div>

      <div ref={listRef} className={sidebar ? 'pb-1' : undefined}>
        {chats.map((tab) => {
          const flags = tabUi[tab.id];
          const isExporting = !tab.closed && exportingConversations.has(tab.conversationId);
          const hasStatus = isExporting || flags?.warning || flags?.processing || flags?.queued || flags?.unread;
          const conversationId = conversationKeyOf(tab);
          const historyItem = historyByConversationId.get(conversationId);
          const pinned = historyItem?.pinned === true;
          const pinLabel = pinned ? 'Unpin' : 'Pin';
          const togglePin = historyItem
            ? () => ACPBridge.updateHistoryConversations(historyItem.projectPath, [conversationId], { pinned: !pinned })
            : undefined;
          // Pinned chats show the pin; the row menu pins the others.
          const showPinButton = togglePin && pinned;
          // Resuming in the terminal suits only closed chats with a recorded agent session.
          const canOpenCli = !!tab.closed && Boolean(historyItem?.sessionId) && agents.some((agent) => agent.id === historyItem?.adapterName && agent.cliResumeAvailable);
          const isActive = tab.id === activeTabId;

          return (
            <div
              key={tab.id}
              data-reorder-tab-id={tab.id}
              onPointerDown={(event) => handlePointerDown(tab.id, event)}
              className={`group ${sidebar
                ? `mx-2 mb-0.5 cursor-grab select-none active:cursor-grabbing ${sidebarRowClassName(isActive)}`
                : menuRowClassName(isActive)}`}
            >
              {dropTarget?.id === tab.id && dropTarget.position === 'before' ? (
                <span aria-hidden="true" className="pointer-events-none absolute inset-x-0 top-0 z-30 h-px bg-primary" />
              ) : null}
              {dropTarget?.id === tab.id && dropTarget.position === 'after' ? (
                <span aria-hidden="true" className="pointer-events-none absolute inset-x-0 bottom-0 z-30 h-px bg-primary" />
              ) : null}
              {renamingTabId === tab.id ? (
                <div className="flex min-h-8 min-w-0 flex-1 items-center pl-2">
                  <span className="mr-2 flex items-center justify-center">
                    {getTabIcon(tab, agents)}
                  </span>
                  <TabTitleInput
                    initialTitle={tab.title}
                    onCommit={(title) => onRenameTab(tab.id, title)}
                    onClose={() => setRenamingTabId(null)}
                    className="-ml-1 rounded-[3px] bg-background px-1 text-foreground"
                  />
                </div>
              ) : (
                <>
                  <ChatLink
                    conversationId={conversationId}
                    onClick={(event) => {
                      if (shouldSuppressClick(tab.id)) return;
                      onSelectTab(tab.id);
                      // Not on a double click's second click, so the focus stays in the rename input it opens.
                      if (sidebar && event.detail < 2) focusChatOutput();
                      onAction?.();
                    }}
                    className={rowButtonClassName}
                    role={itemRole}
                    aria-current={isActive ? 'page' : undefined}
                  >
                    <span className="flex items-center justify-center">
                      {getTabIcon(tab, agents)}
                    </span>
                    <span className="min-w-0 flex-1 truncate pr-1 group-reveal:pr-0" onDoubleClick={() => setRenamingTabId(tab.id)}>{tab.title}</span>
                  </ChatLink>
                  <PopupMenu
                    renderTrigger={(trigger) => (
                      <RowAction label={`More actions for ${tab.title}`} tooltip="More actions" menu={false}
                        placement={tooltipPlacement} trigger={trigger}>
                        <EllipsisVertical size={14} aria-hidden="true" />
                      </RowAction>
                    )}
                  >
                    {(close) => (
                      <ConversationMenuItems
                        close={close}
                        conversationId={conversationId}
                        item={historyItem}
                        groups={groups}
                        canOpenCli={canOpenCli}
                        onRename={() => setRenamingTabId(tab.id)}
                        onExport={tab.closed ? undefined : () => requestConversationExport(tab.conversationId, tab.title)}
                        exportDisabled={isExporting}
                        onDelete={() => historyItem && setPendingDeleteChat({
                          conversationId,
                          projectPath: historyItem.projectPath,
                          open: !tab.closed,
                        })}
                      />
                    )}
                  </PopupMenu>
                  {tab.closed ? null : (
                    <RowAction label={`Close ${tab.title}`} tooltip="Close" menu={!sidebar} placement={tooltipPlacement}
                      className={hasStatus || showPinButton ? '' : 'group-reveal:mr-1'}
                      onClick={() => onCloseTab(tab.id)}>
                      <X size={14} aria-hidden="true" />
                    </RowAction>
                  )}
                  {showPinButton ? (
                    <RowAction label={`${pinLabel} ${tab.title}`} tooltip={pinLabel} menu={!sidebar} visible={pinned}
                      placement={tooltipPlacement} className={hasStatus ? '' : pinned ? 'mr-1' : 'group-reveal:mr-1'}
                      onClick={togglePin}>
                      <PinIcon pinned={pinned} />
                    </RowAction>
                  ) : null}
                </>
              )}
              <ChatStatusIndicator flags={flags} exporting={isExporting} tooltipPlacement={tooltipPlacement} className="ml-1 mr-2" />
            </div>
          );
        })}
      </div>
      <DeleteChatModal pending={pendingDeleteChat} onClose={() => setPendingDeleteChat(null)} />
    </div>
  );
}
