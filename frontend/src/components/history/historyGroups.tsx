import { useRef, useState } from 'react';
import { Archive, ArchiveRestore, Copy, FileDown, FolderInput, Pencil, SquareTerminal, Trash2 } from 'lucide-react';
import type { HistorySessionMeta } from '../../types/chat';
import { ACPBridge } from '../../utils/bridge';
import { useChatUrl } from '../ChatLink';
import { popupMenuActions, popupMenuItemClassName } from '../ui/PopupMenu';
import { PinIcon } from '../tabbar/TabIcons';
import { PopupSubmenu, PopupSubmenuOption, PopupSubmenuSeparator } from '../ui/PopupSubmenu';
import { TabTitleInput } from '../tabbar/TabTitleInput';

/** The groups of the history's conversations, alphabetical; a group exists while a conversation is in it. */
export function historyGroups(historyList: HistorySessionMeta[]): string[] {
  return Array.from(new Set(historyList.flatMap((item) => (item.group ? [item.group] : []))))
    .sort((a, b) => a.localeCompare(b));
}

/** The listed group (`''` the ungrouped conversations, `null` all) while it exists, otherwise all. */
export const existingGroup = (groups: string[], group: string | null) =>
  groups.length > 0 && (group === '' || groups.includes(group ?? '')) ? group : null;

/** Shared by history, open chats and connected chats. */
export function ConversationMenuItems({ close, conversationId, item, groups, canOpenCli, allowUnpin = false, onRename, onExport, exportDisabled, onDelete }: {
  close: () => void;
  conversationId: string;
  item?: HistorySessionMeta;
  groups: string[];
  canOpenCli: boolean;
  allowUnpin?: boolean;
  onRename: () => void;
  onExport?: () => void;
  exportDisabled?: boolean;
  onDelete: () => void;
}) {
  const url = useChatUrl(conversationId);
  const rename = { label: 'Rename', icon: <Pencil size={12} aria-hidden="true" />, onClick: onRename };
  const copyOption = (label: string, text?: string) => text ? (
    <PopupSubmenuOption label={label} chosen={false} onClick={() => {
      close();
      navigator.clipboard.writeText(text).catch(() => {});
    }} />
  ) : null;
  const copyMenu = () => (
    <PopupSubmenu key="copy" label="Copy" icon={<Copy size={12} aria-hidden="true" />} compact>
      {copyOption('Chat URL', url)}
      {copyOption('Chat file path', item?.dataFilePath)}
      {copyOption('Chat ID', conversationId)}
    </PopupSubmenu>
  );
  const exportHtml = onExport ? [{ label: 'Export as HTML', icon: <FileDown size={12} aria-hidden="true" />, disabled: exportDisabled, onClick: onExport }] : [];
  if (!item) return popupMenuActions([rename, copyMenu, ...exportHtml], true)(close);
  const { projectPath } = item;
  return popupMenuActions([
    rename,
    ...(!item.pinned || allowUnpin ? [{
      label: item.pinned ? 'Unpin' : 'Pin',
      icon: <PinIcon pinned={Boolean(item.pinned)} />,
      onClick: () => ACPBridge.updateHistoryConversations(projectPath, [conversationId], { pinned: !item.pinned }),
    }] : []),
    () => (
      <PopupSubmenu key="move-to-group" label="Move to group" icon={<FolderInput size={12} aria-hidden="true" />} compact>
        <GroupOptions items={[item]} groups={groups} onMove={close} />
      </PopupSubmenu>
    ),
    ...(canOpenCli ? [{
      label: 'Open in terminal',
      icon: <SquareTerminal size={12} aria-hidden="true" />,
      onClick: () => ACPBridge.openHistoryConversationCli(projectPath, conversationId),
    }] : []),
    copyMenu,
    ...exportHtml,
    {
      label: item.archived ? 'Unarchive' : 'Archive',
      icon: item.archived ? <ArchiveRestore size={12} aria-hidden="true" /> : <Archive size={12} aria-hidden="true" />,
      onClick: () => ACPBridge.updateHistoryConversations(projectPath, [conversationId], { archived: !item.archived }),
    },
    ...(item.deletable !== false ? [{ label: 'Delete', icon: <Trash2 size={12} aria-hidden="true" />, onClick: onDelete }] : []),
  ], true)(close);
}

/**
 * Menu items moving the conversations to one of the groups, out of them ("Ungrouped", `''`) or to a new one: "New
 * group…" turns into a name input. The conversations' common group is chosen.
 */
export function GroupOptions({ items, groups, onMove }: {
  items: HistorySessionMeta[];
  groups: string[];
  onMove: () => void;
}) {
  const [creating, setCreating] = useState(false);
  // Leaving the name input focuses "New group…" again, so the submenu keeps the focus.
  const refocusRef = useRef(false);
  const itemGroups = new Set(items.map((item) => item.group ?? ''));
  const current = itemGroups.size === 1 ? [...itemGroups][0] : null;
  const onSelect = (group: string) => {
    onMove();
    const moved = items.filter((item) => (item.group ?? '') !== group);
    if (moved.length === 0) return;
    ACPBridge.updateHistoryConversations(moved[0].projectPath, moved.map((item) => item.conversationId), { group });
  };

  return (
    <>
      {groups.map((group) => (
        <PopupSubmenuOption key={group} label={group} chosen={group === current} onClick={() => onSelect(group)} />
      ))}
      {groups.length > 0 ? <PopupSubmenuSeparator /> : null}
      <PopupSubmenuOption label="Ungrouped" chosen={current === ''} onClick={() => onSelect('')} />
      {creating ? (
        // Zero intrinsic width: the input fills the submenu without widening it.
        <div className="my-0.5 flex min-h-[26px] w-0 min-w-full items-center">
          <TabTitleInput
            initialTitle=""
            ariaLabel="New group name"
            onCommit={onSelect}
            onClose={() => {
              refocusRef.current = true;
              setCreating(false);
            }}
            className="rounded bg-background px-2 py-1 text-foreground
              focus:!shadow-[inset_0_0_0_1px_var(--ide-Button-default-focusColor)]"
          />
        </div>
      ) : (
        <button
          ref={(element) => {
            if (!element || !refocusRef.current) return;
            refocusRef.current = false;
            element.focus();
          }}
          type="button"
          role="menuitem"
          onClick={() => setCreating(true)}
          className={popupMenuItemClassName(true)}
        >
          <span className="truncate">New group…</span>
        </button>
      )}
    </>
  );
}
