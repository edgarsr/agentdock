import { parsePromptTarget } from './promptBookmarks';

export interface ChatLinkTarget {
  conversationId: string;
  promptNumber?: number;
}

const CHAT_SCHEME_PATTERN = /^chat:([^#\s]+)(#.*)?$/i;

function decodeSegment(value: string): string {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}

function projectSegmentOf(pathname: string): string | null {
  const first = pathname.split('/').filter(Boolean)[0];
  return first ? decodeSegment(first) : null;
}

function parseChatPath(pathname: string, hash: string): { projectSegment: string; target: ChatLinkTarget } | null {
  const parts = pathname.split('/').filter(Boolean);
  if (parts.length !== 3 || parts[1] !== 'chat') return null;
  const conversationId = decodeSegment(parts[2]).trim();
  if (!conversationId) return null;
  const promptNumber = parsePromptTarget(hash) ?? undefined;
  return { projectSegment: decodeSegment(parts[0]), target: { conversationId, promptNumber } };
}

/** Browser page root path (`/<project>/`) from `<base href>`, or `null` in JCEF. */
export function browserBasePath(): string | null {
  return document.querySelector('base')?.getAttribute('href') || null;
}

/** Reads `/<project>/chat/<conversationId>#<prompt>` from the current browser URL. */
export function readCurrentChatLocation(): ChatLinkTarget | null {
  const basePath = browserBasePath();
  if (!basePath) return null;
  const expectedProject = projectSegmentOf(basePath);
  const parsed = parseChatPath(window.location.pathname, window.location.hash);
  return parsed && parsed.projectSegment === expectedProject ? parsed.target : null;
}

/** Builds `<base>chat/<conversationId>(#<prompt>)?` from either a base path (`/<project>/`) or base URL. */
export function chatUrl(conversationId: string, base: string, promptNumber?: number): string {
  return `${base}chat/${encodeURIComponent(conversationId)}${promptNumber ? `#${promptNumber}` : ''}`;
}

export function formatChatTarget(conversationId: string, promptNumber?: number): string {
  return `chat:${conversationId}${promptNumber ? `#${promptNumber}` : ''}`;
}

/** Returns the prompt number if `target` points to a prompt in `conversationId` (`chat:<id>#N`). */
export function promptNumberInConversation(target: string, conversationId: string): number | null {
  const chat = parseChatLinkTarget(target);
  return chat && chat.conversationId === conversationId && chat.promptNumber !== undefined ? chat.promptNumber : null;
}

/** Parses `chat:<id>(#<N>)?` or a current-project Agent Dock browser URL into a chat link target. */
export function parseChatLinkTarget(
  value: string,
  options?: { baseUrl?: string | null; hasConversation?: (conversationId: string) => boolean },
): ChatLinkTarget | null {
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  const schemeMatch = trimmed.match(CHAT_SCHEME_PATTERN);
  if (schemeMatch) {
    if (!schemeMatch[2]) return { conversationId: schemeMatch[1] };
    const promptNumber = parsePromptTarget(schemeMatch[2]);
    return promptNumber !== null ? { conversationId: schemeMatch[1], promptNumber } : null;
  }
  if (!/^https?:\/\//i.test(trimmed)) return null;
  try {
    const url = new URL(trimmed);
    if (url.hostname !== 'localhost' && url.hostname !== '127.0.0.1') return null;
    const parsed = parseChatPath(url.pathname, url.hash);
    if (!parsed) return null;
    const currentProject = options?.baseUrl ? projectSegmentOf(new URL(options.baseUrl).pathname) : null;
    if (currentProject && parsed.projectSegment === currentProject) return parsed.target;
    if (options?.hasConversation?.(parsed.target.conversationId)) return parsed.target;
    return null;
  } catch {
    return null;
  }
}

/** Resolves the shareable `http://localhost:PORT/<project>/` base URL without the `?k=` access code. */
export function browserBaseUrlFrom(rawAddress: string): string | null {
  const basePath = browserBasePath();
  if (basePath) return `${window.location.origin}${basePath}`;
  if (!rawAddress) return null;
  try {
    const url = new URL(rawAddress);
    const pathname = url.pathname.endsWith('/') ? url.pathname : `${url.pathname}/`;
    return `${url.origin}${pathname}`;
  } catch {
    return null;
  }
}
