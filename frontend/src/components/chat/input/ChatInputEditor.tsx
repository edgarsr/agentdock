import { KeyboardEvent, RefObject, useMemo } from 'react';
import { LexicalComposer } from '@lexical/react/LexicalComposer';
import { RichTextPlugin } from '@lexical/react/LexicalRichTextPlugin';
import { ContentEditable } from '@lexical/react/LexicalContentEditable';
import { HistoryPlugin } from '@lexical/react/LexicalHistoryPlugin';
import { OnChangePlugin } from '@lexical/react/LexicalOnChangePlugin';
import { LexicalErrorBoundary } from '@lexical/react/LexicalErrorBoundary';
import { ListPlugin } from '@lexical/react/LexicalListPlugin';
import { ListItemNode, ListNode } from '@lexical/list';
import { LexicalEditor } from 'lexical';
import { ChatAttachment, NoteFormatting } from '../../../types/chat';
import { listClassName } from '../shared/markdownLists';
import { ChatInputActionsContext } from './ChatInputActionsContext';
import { $composerText } from './composerContent';
import { ImageNode } from './ImageNode';
import { ReferenceNode } from './ReferenceNode';
import {
  AttachmentsSyncPlugin,
  AutoHeightPlugin,
  ClickToFocusPlugin,
  ClearEditorPlugin,
  CopyCutPlugin,
  ExternalReferencePlugin,
  InlineAttachmentBackspacePlugin,
  KeyboardPlugin,
  ListEditingPlugin,
  LoadComposerDraftPlugin,
  PasteLogPlugin,
  FormattingGuardPlugin,
  RegisterEditorPlugin,
} from './ChatInputPlugins';

interface ChatInputEditorProps {
  conversationId: string;
  composerRevision: number;
  editorContainerRef: RefObject<HTMLDivElement>;
  inputValue: string;
  formatting?: NoteFormatting;
  composerLoadRevision: number;
  attachments: ChatAttachment[];
  sendMode: 'enter' | 'ctrl-enter';
  isActive: boolean;
  isDragOver: boolean;
  isSlashMenuOpen: boolean;
  onInputChange: (value: string, formatting?: NoteFormatting) => void;
  onAttachmentsChange: (items: ChatAttachment[]) => void;
  onImageClick: (src: string) => void;
  onOpenFile: (filePath: string, line?: number) => void;
  onHeightChange?: (contentHeight: number) => void;
  onSend?: () => void;
  onKeyDownCapture?: (event: KeyboardEvent<HTMLDivElement>) => void;
  onEditorReady?: (editor: LexicalEditor) => void;
  placeholder?: string;
  inlineOnly?: boolean;
  compact?: boolean;
}

export function ChatInputEditor({
  conversationId,
  composerRevision,
  editorContainerRef,
  inputValue,
  formatting,
  composerLoadRevision,
  attachments,
  sendMode,
  isActive,
  isDragOver,
  isSlashMenuOpen,
  onInputChange,
  onAttachmentsChange,
  onImageClick,
  onOpenFile,
  onHeightChange,
  onSend,
  onKeyDownCapture,
  onEditorReady,
  placeholder = 'Type your task here, @ to add files, / for commands',
  inlineOnly = false,
  compact = false,
}: ChatInputEditorProps) {
  const allowFormatting = formatting !== undefined;
  const initialConfig = useMemo(() => ({
    namespace: `ChatInput-${conversationId}`,
    nodes: [ImageNode, ReferenceNode, ListNode, ListItemNode],
    theme: {
      paragraph: 'm-0',
      text: { base: 'text-foreground', ...(allowFormatting && { bold: 'font-bold', italic: 'italic' }) },
      // The item that holds a nested list has no marker of its own.
      list: { ul: listClassName(false), ol: listClassName(true), nested: { listitem: 'list-none' } },
    },
    onError: (error: Error) => console.error(error),
  }), [conversationId, composerRevision, allowFormatting]);

  return (
    <div ref={editorContainerRef} onKeyDownCapture={onKeyDownCapture}
      className={`relative flex min-h-0 flex-1 cursor-text flex-col overflow-y-auto rounded-t-ide transition-colors
        ${isDragOver ? 'bg-accent/5 ring-2 ring-inset ring-accent/50' : ''}`}
    >
      <ChatInputActionsContext.Provider value={{ onImageClick, onOpenFile, attachments }}>
        <LexicalComposer key={`chat-input-${conversationId}-${composerRevision}`} initialConfig={initialConfig}>
          <RichTextPlugin contentEditable={
              <ContentEditable className={`outline-none ${compact ? 'py-1 pr-1' : 'p-3'} text-foreground [&>:last-child]:mb-0`} spellCheck={false}/>
            }
            placeholder={
              <div className={`pointer-events-none absolute ${compact ? 'left-0 top-1' : 'left-3 top-3'} text-foreground-secondary`}>
                {placeholder}
              </div>
            }
            ErrorBoundary={LexicalErrorBoundary}
          />
          <HistoryPlugin />
          <ListPlugin />
          <ListEditingPlugin attachments={attachments} />
          {onEditorReady && <RegisterEditorPlugin onReady={onEditorReady} />}
          <OnChangePlugin ignoreSelectionChange={allowFormatting} onChange={(editorState) => {
            editorState.read(() => {
              const styles = allowFormatting ? { ranges: [] } : undefined;
              const text = $composerText(styles);
              if (styles) onInputChange(text, styles.ranges);
              else if (text !== inputValue) onInputChange(text);
            });
          }} />
          <ClearEditorPlugin inputValue={inputValue} />
          <AttachmentsSyncPlugin attachments={attachments} onAttachmentsChange={onAttachmentsChange} />
          <LoadComposerDraftPlugin
            revision={composerLoadRevision}
            inputValue={inputValue}
            formatting={formatting}
            attachments={attachments}
            selectEnd={isActive}
          />
          <CopyCutPlugin attachments={attachments} />
          <PasteLogPlugin attachments={attachments} onAttachmentsChange={onAttachmentsChange}
            inlineOnly={inlineOnly} allowFormatting={allowFormatting} />
          <KeyboardPlugin onSend={onSend} sendMode={sendMode} disabled={isSlashMenuOpen} />
          <FormattingGuardPlugin allowFormatting={allowFormatting} />
          <InlineAttachmentBackspacePlugin />
          <ExternalReferencePlugin
            isActive={isActive}
            attachments={attachments}
            onAttachmentsChange={onAttachmentsChange}
          />
          {onHeightChange && (
            <AutoHeightPlugin
              onHeightChange={onHeightChange}
              scrollContainerRef={editorContainerRef}
            />
          )}
          <ClickToFocusPlugin containerRef={editorContainerRef} />
        </LexicalComposer>
      </ChatInputActionsContext.Provider>
    </div>
  );
}
