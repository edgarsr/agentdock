import { useMemo, useState } from 'react';
import { EllipsisVertical } from 'lucide-react';
import { conversationKeyOf } from '../../types/chat';
import type { ChatTab, HistorySessionMeta, TabUiFlags } from '../../types/chat';
import { ACPBridge } from '../../utils/bridge';
import { requestConversationExport, useExportingConversations } from '../../utils/conversationExport';
import { focusChatOutput } from '../../hooks/useShortcuts';
import { ChatLink, useChatUi } from '../ChatLink';
import { ConversationMenuItems, historyGroups } from '../history/historyGroups';
import { ChatStatusIndicator, DeleteChatModal } from '../tabbar/OpenChatList';
import type { PendingDeleteChat } from '../tabbar/OpenChatList';
import { RowAction, rowButtonClassName, sidebarRowClassName } from '../tabbar/rows';
import { getAgentIcon } from '../tabbar/TabIcons';
import { TabTitleInput } from '../tabbar/TabTitleInput';
import { PopupMenu } from '../ui/PopupMenu';

interface ConnectedChatsProps {
  conversationId: string;
  historyList: HistorySessionMeta[];
  chats: ChatTab[];
  tabUi: Record<string, TabUiFlags>;
  onRenameTab: (tabId: string, title: string) => void;
}

/** Chats that have communicated with the current chat via agent-to-agent messaging. */
export function ConnectedChats({
  conversationId,
  historyList,
  chats,
  tabUi,
  onRenameTab,
}: ConnectedChatsProps) {
  const { availableAgents, openConversation } = useChatUi();
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [pendingDeleteChat, setPendingDeleteChat] = useState<PendingDeleteChat | null>(null);

  const connectedItems = useMemo(() => {
    const currentItem = historyList.find((item) => item.conversationId === conversationId);
    const directIds = new Set(currentItem?.connectedChatIds ?? []);
    if (currentItem?.parentChatId) directIds.add(currentItem.parentChatId);

    return historyList
      .filter((item) => {
        if (item.conversationId === conversationId) return false;
        return directIds.has(item.conversationId)
          || item.parentChatId === conversationId
          || Boolean(item.connectedChatIds?.includes(conversationId));
      })
      .sort((a, b) => a.createdAt - b.createdAt);
  }, [conversationId, historyList]);

  const groups = useMemo(() => historyGroups(historyList), [historyList]);
  const exportingConversations = useExportingConversations();

  if (connectedItems.length === 0) return null;

  return (
    <div className="flex min-h-0 flex-col gap-1.5">
      <div className="flex min-h-6 shrink-0 items-center justify-between gap-2 text-foreground-secondary">
        <span className="truncate">Connected chats</span>
      </div>
      <div className="-mx-2 min-h-0 max-h-40 overflow-y-auto">
        {connectedItems.map((item) => {
          const openTab = chats.find((chat) => !chat.closed && conversationKeyOf(chat) === item.conversationId);
          const title = openTab?.title || item.title;
          const agentId = openTab?.agentId || item.adapterName;
          const flags = openTab ? tabUi[openTab.id] : undefined;
          const isExporting = Boolean(openTab && exportingConversations.has(openTab.conversationId));
          const hasStatus = isExporting || Boolean(flags?.warning || flags?.processing || flags?.queued || flags?.unread);
          const canOpenCli = !openTab
            && Boolean(item.sessionId)
            && availableAgents.some((agent) => agent.id === item.adapterName && agent.cliResumeAvailable);

          return (
            <div key={item.conversationId} className={`group ${sidebarRowClassName(false)} select-none`}>
              {renamingId === item.conversationId ? (
                <div className="flex min-h-8 min-w-0 flex-1 items-center pl-2">
                  <span className="mr-2 flex items-center justify-center">
                    {getAgentIcon(agentId, availableAgents)}
                  </span>
                  <TabTitleInput
                    initialTitle={title}
                    onCommit={(nextTitle) => {
                      if (openTab) onRenameTab(openTab.id, nextTitle);
                      else ACPBridge.updateHistoryConversations(item.projectPath, [item.conversationId], { newTitle: nextTitle });
                    }}
                    onClose={() => setRenamingId(null)}
                    className="-ml-1 rounded-[3px] bg-background px-1 text-foreground"
                  />
                </div>
              ) : (
                <>
                  <ChatLink
                    conversationId={item.conversationId}
                    onClick={() => {
                      openConversation(item.conversationId);
                      focusChatOutput();
                    }}
                    className={rowButtonClassName}
                  >
                    <span className="flex items-center justify-center">
                      {getAgentIcon(agentId, availableAgents)}
                    </span>
                    <span className="min-w-0 flex-1 truncate pr-1 group-reveal:pr-0">{title}</span>
                  </ChatLink>
                  <PopupMenu
                    renderTrigger={(trigger) => (
                      <RowAction
                        label={`More actions for ${title}`}
                        tooltip="More actions"
                        menu={false}
                        placement="top"
                        className={hasStatus ? '' : 'group-reveal:mr-1.5'}
                        trigger={trigger}
                      >
                        <EllipsisVertical size={14} aria-hidden="true" />
                      </RowAction>
                    )}
                  >
                    {(close) => (
                      <ConversationMenuItems
                        close={close}
                        conversationId={item.conversationId}
                        item={item}
                        groups={groups}
                        canOpenCli={canOpenCli}
                        allowUnpin
                        onRename={() => setRenamingId(item.conversationId)}
                        onExport={openTab ? () => requestConversationExport(openTab.conversationId, title) : undefined}
                        exportDisabled={isExporting}
                        onDelete={() => setPendingDeleteChat({
                          conversationId: item.conversationId,
                          projectPath: item.projectPath,
                          open: Boolean(openTab),
                        })}
                      />
                    )}
                  </PopupMenu>
                </>
              )}
              <ChatStatusIndicator flags={flags} exporting={isExporting} tooltipPlacement="top" className="ml-1 mr-2" />
            </div>
          );
        })}
      </div>
      <DeleteChatModal pending={pendingDeleteChat} onClose={() => setPendingDeleteChat(null)} />
    </div>
  );
}
