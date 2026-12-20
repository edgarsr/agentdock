import { ExploringBlock, Message, PlanBlock, RichContentBlock } from '../../types/chat';

export const EARLIER_PROMPTS_BATCH_SIZE = 20;
const SYMBOL_LIMIT = 20000;

export function countUserMessages(messages: Message[], endExclusive: number): number {
  let count = 0;
  for (let i = 0; i < endExclusive; i++) {
    if (messages[i].role === 'user') count++;
  }
  return count;
}

export function expandCutoffByPromptCount(messages: Message[], cutoffIndex: number, promptCount: number): number {
  if (promptCount <= 0 || cutoffIndex <= 0) return cutoffIndex;

  let remainingPrompts = promptCount;
  let nextCutoffIndex = cutoffIndex;

  while (nextCutoffIndex > 0 && remainingPrompts > 0) {
    nextCutoffIndex--;
    if (messages[nextCutoffIndex].role === 'user') {
      remainingPrompts--;
    }
  }

  return nextCutoffIndex;
}

function getBlockSize(block: RichContentBlock): number {
  if (!block) return 0;
  if (['image', 'audio', 'video', 'file'].includes(block.type)) {
    return 500;
  }
  if (block.type === 'code_ref') {
    return 50;
  }
  if (block.type === 'quote') {
    return block.quote.length;
  }
  if (block.type === 'text' || block.type === 'elicitation_answer') {
    return (block as any).text?.length || 0;
  }
  if (block.type === 'steering_prompt') {
    return block.blocks.reduce((size, inner) => size + getBlockSize(inner), 0);
  }
  if (block.type === 'exploring') {
    return 100 * ((block as ExploringBlock).entries?.length ?? 0);
  }
  if (block.type === 'tool_call') {
    return 100;
  }
  if (block.type === 'plan') {
    const plan = block as PlanBlock;
    return plan.entries ? JSON.stringify(plan.entries).length : 0;
  }
  return 0;
}

function getMessageSize(msg: Message): number {
  let size = (msg.content || '').length;
  const allBlocks = [...(msg.blocks || []), ...(msg.contentBlocks || [])];
  for (const b of allBlocks) {
    size += getBlockSize(b);
  }
  return size;
}

/**
 * Computes the starting index for the visible tail of [messages], always keeping at least
 * the last 6 messages and expanding backwards by [revealedPromptCount] user prompts.
 */
export function computeVisibleMessageCutoff(messages: Message[], revealedPromptCount: number): number {
  if (messages.length <= 6) return 0;

  let totalSize = 0;
  let cutoffIndex = 0;

  for (let i = messages.length - 1; i >= 0; i--) {
    if (i >= messages.length - 6) {
      totalSize += getMessageSize(messages[i]);
      continue;
    }

    const size = getMessageSize(messages[i]);
    if (totalSize + size > SYMBOL_LIMIT) {
      cutoffIndex = i + 1;
      // Replies show with their prompt.
      while (cutoffIndex > 0 && messages[cutoffIndex].role !== 'user') cutoffIndex--;
      break;
    }
    totalSize += size;
  }

  return expandCutoffByPromptCount(messages, cutoffIndex, revealedPromptCount);
}

/**
 * Hides earlier `agent_call` blocks targeting the same child chat so only the latest
 * reference renders. Returns overrides only for messages that actually change, preserving
 * object references for untouched messages (and returning null when nothing is superseded).
 */
export function dedupeAgentCallOverrides(messages: Message[]): Map<string, Message> | null {
  const seenTargets = new Set<string>();
  let overrides: Map<string, Message> | null = null;

  for (let i = messages.length - 1; i >= 0; i--) {
    const msg = messages[i];
    const blocks = msg.contentBlocks;
    if (msg.role !== 'assistant' || !blocks?.length) continue;

    let hiddenIndices: Set<number> | null = null;
    for (let j = blocks.length - 1; j >= 0; j--) {
      const block = blocks[j];
      if (block.type === 'agent_call' && block.targetChatId) {
        if (seenTargets.has(block.targetChatId)) {
          if (!hiddenIndices) hiddenIndices = new Set();
          hiddenIndices.add(j);
        } else {
          seenTargets.add(block.targetChatId);
        }
      }
    }

    if (hiddenIndices) {
      if (!overrides) overrides = new Map();
      overrides.set(msg.id, {
        ...msg,
        contentBlocks: blocks.filter((_, idx) => !hiddenIndices!.has(idx)),
      });
    }
  }

  return overrides;
}
