import React from 'react';
import { RichContentBlock } from '../../../types/chat';
import { SubAgentBlock } from './SubAgentBlock';
import { PlanBlockComponent } from './PlanBlock';
import { MarkdownMessage } from '../MarkdownMessage';
import { plainTextFromBlocks } from '../../../hooks/chatSession/messageBasics';
import { PromptDetails, UserPromptBubble, steeringPromptMessage } from '../UserMessage';
import { storedImageUrl } from '../../../utils/imageUrls';
import { imageDataSrc } from '../../../utils/toolCallImages';
import { ToolOutputHtml } from './ToolOutputHtml';

interface Props {
  block: RichContentBlock;
  senderAgentId?: string;
  onImageClick?: (src: string) => void;
  // The agent is still sending the block.
  streaming?: boolean;
  // Expands a message the user added to the turn.
  forceExpanded?: boolean;
}

export const ContentBlockRenderer: React.FC<Props> = ({ block, senderAgentId, onImageClick, streaming = false, forceExpanded = false }) => {
  switch (block.type) {
    case 'session_message':
      return block.message.recipientSessionId === block.sourceSessionId ? (
        <div className="flex flex-col">
          <UserPromptBubble
            message={{
              id: block.message.messageId,
              role: 'user',
              content: block.blocks.length ? plainTextFromBlocks(block.blocks) : '[Prompt hidden or not provided by the agent]',
              ...(block.blocks.length ? { blocks: block.blocks } : {}),
              ...(senderAgentId ? { senderAgentId } : {}),
            }}
            onImageClick={onImageClick ?? (() => {})}
            forceExpanded={forceExpanded}
          />
        </div>
      ) : null;
    case 'elicitation_answer':
      return <div className="group mt-4 ml-auto flex w-fit max-w-full flex-col items-end">
        <div className="max-w-full rounded-[12px] bg-[var(--user-message-bg)] px-4 pt-3 pb-4 text-foreground">
          <div className="whitespace-pre-wrap break-words [overflow-wrap:anywhere]" data-search-text>
            {block.answers?.length ? block.answers.map(({ question, answer }, index) => <React.Fragment key={index}>
              {index > 0 && '\n\n'}<span className="text-foreground-secondary">{question}</span>{'\n'}{answer}
            </React.Fragment>) : block.text}
          </div>
        </div>
        <PromptDetails message={{ id: '', role: 'user', content: block.text, timestamp: block.timestamp }} />
      </div>;
    case 'steering_prompt':
      return <div className="mt-4 flex flex-col">
        <UserPromptBubble message={steeringPromptMessage(block)} onImageClick={onImageClick ?? (() => {})}
          forceExpanded={forceExpanded} />
      </div>;
    case 'text':
      return <MarkdownMessage content={block.text} enableCodeCopy searchable streaming={streaming} />;
    case 'tool_call':
      return <SubAgentBlock block={block} senderAgentId={senderAgentId} />;
    case 'plan':
      return <PlanBlockComponent block={block} />;
    case 'html':
      return <ToolOutputHtml item={block} />;
    case 'image': {
      const src = block.storedImage
        ? storedImageUrl(block.storedImage)
        : block.data ? imageDataSrc(block.data, block.mimeType) : '';
      if (!src) return null;
      return (
        <div className="w-fit max-w-full mx-auto rounded-lg overflow-hidden">
          <img
            src={src}
            alt="AI Attachment"
            className={`block max-w-full h-auto ${onImageClick ? 'cursor-zoom-in' : ''}`}
            onClick={onImageClick ? () => onImageClick(src) : undefined}
          />
        </div>
      );
    }
    case 'audio':
      return (
        <div className="rounded-lg overflow-hidden max-w-md">
          <audio controls
            src={block.data.startsWith('data:') ? block.data : `data:${block.mimeType};base64,${block.data}`}
            className="w-full"
          />
        </div>
      );
    case 'video':
      return (
        <div className="rounded-lg overflow-hidden max-w-md">
          <video controls
            src={block.data.startsWith('data:') ? block.data : `data:${block.mimeType};base64,${block.data}`}
            className="w-full h-auto"
          />
        </div>
      );
    default:
      return null;
  }
};
