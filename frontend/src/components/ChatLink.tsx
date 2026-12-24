import { createContext, useContext, useSyncExternalStore, type HTMLAttributes, type ReactNode } from 'react';
import type { AgentOption } from '../types/chat';
import { ACPBridge } from '../utils/bridge';
import { browserBaseUrlFrom, chatUrl } from '../utils/chatLinks';

export const BrowserBaseUrl = createContext<string | null>(null);
export const ConversationTitlesContext = createContext<ReadonlyMap<string, string>>(new Map());

export interface ChatUiContextValue {
  availableAgents: AgentOption[];
  openConversation: (conversationId: string, promptNumber?: number) => void;
}

export const ChatUiContext = createContext<ChatUiContextValue>({
  availableAgents: [],
  openConversation: () => {},
});

export function useChatUi() {
  return useContext(ChatUiContext);
}

/** Resolve the project address once for all links, including long history lists. */
export function BrowserBaseUrlProvider({ children }: { children: ReactNode }) {
  const address = useSyncExternalStore(ACPBridge.onBrowserAddress, ACPBridge.getBrowserAddress);
  return <BrowserBaseUrl.Provider value={browserBaseUrlFrom(address)}>{children}</BrowserBaseUrl.Provider>;
}

export function useChatUrl(conversationId: string) {
  const base = useContext(BrowserBaseUrl);
  return base ? chatUrl(conversationId, base) : undefined;
}

/** Regular clicks switch chats locally. The browser handles the link's context menu and modified clicks. */
export function ChatLink({ conversationId, onClick, className, ...props }: HTMLAttributes<HTMLElement> & {
  conversationId: string;
}) {
  const href = useChatUrl(conversationId);
  if (!onClick) return <div {...props} className={className} />;
  if (!href) return <button {...props} type="button" className={className} onClick={onClick} />;
  return (
    <a
      {...props}
      href={href}
      target="_blank"
      rel="noopener noreferrer"
      draggable={false}
      data-managed-link
      className={`${className} text-foreground hover:no-underline`}
      onClick={(event) => {
        if (window.__AGENT_DOCK_CLIENT === 'browser' && (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey)) return;
        event.preventDefault();
        onClick(event);
      }}
      onKeyDown={(event) => {
        if (event.key !== ' ') return;
        event.preventDefault();
        event.currentTarget.click();
      }}
    />
  );
}
