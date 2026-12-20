import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { Check, Code, Copy, ExternalLink, Eye } from 'lucide-react';
import { ACPBridge } from '../../../utils/bridge';
import hljs from '../../../utils/highlight';
import { toLocalImagePath } from '../../../utils/imageUrls';
import { openFile } from '../../../utils/openFile';
import { sanitizeCodeHtml } from '../../../utils/sanitizeHtml';
import { Tooltip } from '../shared/Tooltip';

interface Props {
  item: { path: string };
}

function localHtmlUrl(path: string): string {
  const normalized = toLocalImagePath(path);
  const name = normalized.split('/').pop() || 'preview.html';
  return `html/local/${encodeURIComponent(name)}?path=${encodeURIComponent(normalized)}`;
}

interface ChatTheme {
  bg: string;
  fg: string;
  fontFamily: string;
  fontSize: string;
  colorScheme: 'dark' | 'light';
  scrollbarColor: string;
  islands: boolean;
}

const MIN_HEIGHT = 64;
const MAX_HEIGHT = 480;
const DEFAULT_HEIGHT = 160;
const IFRAME_CSP = "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:;";

function isDarkColor(cssColor: string): boolean {
  const match = cssColor.match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)/i);
  if (!match) return true;
  const [r, g, b] = [Number(match[1]), Number(match[2]), Number(match[3])];
  return (0.299 * r + 0.587 * g + 0.114 * b) < 128;
}

function readChatTheme(): ChatTheme {
  const style = getComputedStyle(document.body);
  const rootStyle = getComputedStyle(document.documentElement);
  const bg = style.backgroundColor || '#1e1f22';
  const fg = style.color || '#bcbec4';
  const fontFamily = style.fontFamily || 'system-ui, sans-serif';
  const fontSize = style.fontSize || '13px';
  const scrollbarColor = rootStyle.getPropertyValue('--ide-scrollbar-color').trim() || 'rgba(128,128,128,0.4)';
  const islands = document.documentElement.classList.contains('ide-theme-islands');
  return { bg, fg, fontFamily, fontSize, colorScheme: isDarkColor(bg) ? 'dark' : 'light', scrollbarColor, islands };
}

function buildSrcDoc(rawHtml: string, frameId: string, theme: ChatTheme): string {
  const sbSize = theme.islands ? '8px' : '6px';
  const sbThumbExtra = theme.islands
    ? 'background-clip:content-box;border:1px solid transparent;border-radius:999px;'
    : 'border-radius:0;';
  const sbTrackExtra = theme.islands ? '*::-webkit-scrollbar-track:vertical{margin-bottom:2px;}' : '';
  const scrollbarCss =
    `@media (pointer:fine){` +
    `*::-webkit-scrollbar{width:${sbSize};height:${sbSize};}` +
    `*::-webkit-scrollbar-track{background:transparent;}` +
    `*::-webkit-scrollbar-thumb{background-color:${theme.scrollbarColor};opacity:0.8;${sbThumbExtra}}` +
    `*::-webkit-scrollbar-thumb:hover{opacity:1;}` +
    `*::-webkit-scrollbar-corner{background:transparent;}${sbTrackExtra}}`;

  const headInject =
    `<meta http-equiv="Content-Security-Policy" content="${IFRAME_CSP}">` +
    `<style>:where(html){height:auto;color-scheme:${theme.colorScheme};}:where(html,body){margin:0;padding:0;background-color:${theme.bg};color:${theme.fg};font-family:${theme.fontFamily};font-size:${theme.fontSize};}${scrollbarCss}</style>`;

  const safeId = JSON.stringify(frameId);
  const scriptInject = `<script>(function(){` +
    `var id=${safeId},last=0,raf=0;` +
    `function send(){raf=0;var b=document.body,d=document.documentElement;if(!b||!d)return;` +
    `var mb=parseFloat(getComputedStyle(b).marginBottom)||0;` +
    `var h=Math.ceil(Math.max(d.getBoundingClientRect().height,b.getBoundingClientRect().bottom+mb));` +
    `if(h>0&&h!==last){last=h;parent.postMessage({type:'agentdock-html-resize',id:id,height:h},'*');}}` +
    `function schedule(){if(!raf)raf=requestAnimationFrame(send);}` +
    `document.addEventListener('click',function(e){` +
    `var a=e.target&&e.target.closest?e.target.closest('a[href]'):null;if(!a)return;` +
    `var href=a.getAttribute('href')||'';if(href.startsWith('#'))return;` +
    `e.preventDefault();if(/^https?:\\/\\//i.test(a.href)){parent.postMessage({type:'agentdock-html-open-url',id:id,url:a.href},'*');}});` +
    `if(typeof ResizeObserver!=='undefined'&&document.body){new ResizeObserver(schedule).observe(document.body);}` +
    `window.addEventListener('load',schedule);schedule();` +
    `})();<` + `/script>`;

  let doc = rawHtml;
  const doctypeMatch = /^\s*<!doctype[^>]*>/i.exec(doc);
  const headMatch = /<head(?:\s[^>]*)?>/i.exec(doc);
  if (headMatch) {
    const idx = headMatch.index + headMatch[0].length;
    doc = doc.slice(0, idx) + headInject + doc.slice(idx);
    if (!doctypeMatch) doc = `<!DOCTYPE html>${doc}`;
  } else if (doctypeMatch) {
    const idx = doctypeMatch.index + doctypeMatch[0].length;
    doc = doc.slice(0, idx) + headInject + doc.slice(idx);
  } else {
    doc = `<!DOCTYPE html>${headInject}${doc}`;
  }

  const bodyClose = /<\/body>/i.exec(doc);
  if (bodyClose) {
    doc = doc.slice(0, bodyClose.index) + scriptInject + doc.slice(bodyClose.index);
  } else {
    doc = doc + scriptInject;
  }
  return doc;
}

function fileNameFromPath(path: string): string {
  const normalized = path.replace(/\\/g, '/');
  return normalized.split('/').pop() || path;
}

export function ToolOutputHtml({ item }: Props) {
  const frameId = useId();
  const iframeRef = useRef<HTMLIFrameElement>(null);
  const url = useMemo(() => localHtmlUrl(item.path), [item.path]);
  const label = fileNameFromPath(item.path);

  const [rawHtml, setRawHtml] = useState<string | null>(null);
  const [notFound, setNotFound] = useState(false);
  const [height, setHeight] = useState(DEFAULT_HEIGHT);
  const [theme, setTheme] = useState<ChatTheme>(() => readChatTheme());
  const [copied, setCopied] = useState(false);
  const [showSource, setShowSource] = useState(false);

  useEffect(() => {
    let active = true;
    setNotFound(false);
    setRawHtml(null);
    setHeight(DEFAULT_HEIGHT);
    fetch(url, { cache: 'no-store' })
      .then((res) => (res.ok ? res.text() : Promise.reject(new Error('not-found'))))
      .then((text) => {
        if (active) setRawHtml(text);
      })
      .catch(() => {
        if (active) setNotFound(true);
      });
    return () => { active = false; };
  }, [url]);

  useEffect(() => ACPBridge.onThemeChanged(() => setTheme(readChatTheme())), []);

  useEffect(() => {
    const onMessage = (event: MessageEvent) => {
      if (event.source !== iframeRef.current?.contentWindow) return;
      const data = event.data;
      if (!data || data.id !== frameId) return;
      if (data.type === 'agentdock-html-resize' && typeof data.height === 'number' && Number.isFinite(data.height)) {
        const clamped = Math.max(MIN_HEIGHT, Math.min(MAX_HEIGHT, Math.round(data.height)));
        setHeight(clamped);
      } else if (data.type === 'agentdock-html-open-url' && typeof data.url === 'string' && /^https?:\/\//i.test(data.url)) {
        if (window.__openUrl) {
          window.__openUrl(data.url);
        } else {
          window.open(data.url, '_blank', 'noopener,noreferrer');
        }
      }
    };
    window.addEventListener('message', onMessage);
    return () => window.removeEventListener('message', onMessage);
  }, [frameId]);

  const srcDoc = useMemo(
    () => (rawHtml !== null ? buildSrcDoc(rawHtml, frameId, theme) : null),
    [rawHtml, frameId, theme],
  );

  const highlightedSource = useMemo(() => {
    if (!showSource || rawHtml === null) return '';
    return sanitizeCodeHtml(hljs.highlight(rawHtml, { language: 'html', ignoreIllegals: true }).value);
  }, [showSource, rawHtml]);

  const handleCopyPath = () => {
    navigator.clipboard?.writeText(item.path).then(() => {
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1500);
    }).catch(() => {});
  };

  const handleOpenInBrowser = () => {
    if (window.__AGENT_DOCK_CLIENT === 'browser') {
      window.open(url, '_blank', 'noopener');
    } else {
      openFile(item.path, undefined, true);
    }
  };

  if (notFound) {
    return (
      <div className="rounded-[6px] border border-border px-2.5 py-1.5 text-xs text-foreground-secondary truncate">
        Preview file not found: {label}
      </div>
    );
  }

  return (
    <div className="group relative w-full min-w-0 overflow-hidden rounded-[6px] mt-2 mb-4">
      <div
        className={`absolute top-2 right-6 z-10 flex items-center gap-1 rounded-[6px] bg-background py-0.5 px-1 transition-opacity ${
          showSource || copied
            ? 'opacity-100'
            : '[@media(hover:hover)]:opacity-0 group-hover:opacity-100 focus-within:opacity-100'
        }`}
      >
        <Tooltip content={showSource ? 'View preview' : 'View source'} variant="minimal">
          <button
            type="button"
            onClick={() => setShowSource((prev) => !prev)}
            className="rounded p-1.5 text-foreground-secondary hover:bg-background-secondary hover:text-foreground transition-colors"
            aria-label={showSource ? 'View preview' : 'View source'}
          >
            {showSource ? <Eye size={13} /> : <Code size={13} />}
          </button>
        </Tooltip>
        <Tooltip content={copied ? 'Copied' : 'Copy path'} variant="minimal">
          <button
            type="button"
            onClick={handleCopyPath}
            className="rounded p-1.5 text-foreground-secondary hover:bg-background-secondary hover:text-foreground transition-colors"
            aria-label="Copy path"
          >
            {copied ? <Check size={13} /> : <Copy size={13} />}
          </button>
        </Tooltip>
        <Tooltip content="Open in browser" variant="minimal">
          <button
            type="button"
            onClick={handleOpenInBrowser}
            className="rounded p-1.5 text-foreground-secondary hover:bg-background-secondary hover:text-foreground transition-colors"
            aria-label="Open in browser"
          >
            <ExternalLink className="relative -top-px" size={13} />
          </button>
        </Tooltip>
      </div>
      {showSource ? (
        rawHtml !== null && (
          <pre className="syntax-highlighted m-0 max-h-[480px] overflow-auto rounded-[6px] border border-border bg-editor-bg p-3 text-xs leading-relaxed">
            <code className="hljs language-html" dangerouslySetInnerHTML={{ __html: highlightedSource }} />
          </pre>
        )
      ) : (
        srcDoc !== null && (
          <iframe
            ref={iframeRef}
            title={label}
            sandbox="allow-scripts allow-forms"
            srcDoc={srcDoc}
            className="block w-full border-0"
            style={{ height: `${height}px` }}
          />
        )
      )}
    </div>
  );
}
