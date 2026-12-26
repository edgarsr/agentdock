import { localFileUrl, localHtmlUrl } from './imageUrls';
import { openFile } from './openFile';

let linkClicksInstalled = false;

const HTML_FILE_PATTERN = /\.html?$/i;
const BROWSER_VIEWABLE_BINARY_PATTERN = /\.(?:png|jpe?g|gif|webp|avif|bmp|ico|svg|pdf)$/i;

function triggerBrowserDownload(filePath: string) {
  const link = document.createElement('a');
  link.href = localFileUrl(filePath);
  link.download = '';
  link.click();
}

/** Opens every clicked link in the IDE or the system browser, so no link replaces the plugin page. */
export function installLinkClickHandler() {
  if (typeof window === 'undefined' || linkClicksInstalled) return;
  linkClicksInstalled = true;

  window.addEventListener('agent-dock-download-file', (event) => {
    if (window.__AGENT_DOCK_CLIENT !== 'browser') return;
    const filePath = (event as CustomEvent<string>).detail;
    if (filePath) triggerBrowserDownload(filePath);
  });

  document.addEventListener('click', (event) => {
    const target = event.target as HTMLElement | null;
    const anchor = target?.closest('a');
    // The button of a held image shows it instead (MarkdownMessage), even in a link.
    if (!anchor || target?.closest('[data-remote-image-src]')) return;

    const rawHref = anchor.getAttribute('href')?.trim();
    if (!rawHref) return;

    // Chat and bookmark links handle their own click (drag-reorder suppression, IDE file opening, native browser behavior)
    // and never replace the plugin page.
    if (anchor.hasAttribute('data-managed-link') && anchor.target === '_blank' && /^(?:https?|file):\/\//i.test(rawHref)) {
      return;
    }

    event.preventDefault();
    event.stopPropagation();

    const href = decodeHtmlHref(rawHref);
    const localFileTarget = parseLocalFileTarget(href, true);
    if (localFileTarget) {
      const isHtml = localFileTarget.line === undefined && HTML_FILE_PATTERN.test(localFileTarget.path);
      const isInlineBinary = localFileTarget.line === undefined && BROWSER_VIEWABLE_BINARY_PATTERN.test(localFileTarget.path);
      if (isHtml || isInlineBinary) {
        if (window.__AGENT_DOCK_CLIENT === 'browser') {
          window.open((isHtml ? localHtmlUrl : localFileUrl)(localFileTarget.path), '_blank', 'noopener');
        } else if (isHtml || /\.svg$/i.test(localFileTarget.path)) {
          openFile(localFileTarget.path, undefined, true, isHtml ? 'html' : 'file');
        } else {
          openFile(localFileTarget.path);
        }
        return;
      }
      openFile(localFileTarget.path, localFileTarget.line);
      return;
    }

    if (/^https?:\/\//i.test(href)) {
      window.__openUrl?.(href);
    }
  }, { capture: true });
}

function decodeHtmlHref(href: string): string {
  const textarea = document.createElement('textarea');
  textarea.innerHTML = href;
  return textarea.value;
}

export function parseLocalFileTarget(href: string, decodeUri = false): { path: string; line?: number } | null {
  const trimmed = href.trim();
  if (!trimmed) {
    return null;
  }

  if (/^file:/i.test(trimmed)) {
    try {
      const url = new URL(trimmed);
      if (url.protocol !== 'file:') return null;
      const hashLineMatch = url.hash.match(/^#L(\d+)(?:-L\d+)?$/i);
      const decodedPath = safeDecodeUriComponent(url.pathname.replace(/^\/([A-Za-z]:\/)/, '$1')).replace(/\\/g, '/');
      const colonLineMatch = hashLineMatch ? null : decodedPath.match(/^(.*?):(\d+)(?::\d+|-\d+)?$/);
      const rawPath = colonLineMatch ? colonLineMatch[1] : decodedPath;
      const line = hashLineMatch
        ? Number(hashLineMatch[1]) - 1
        : colonLineMatch ? Number(colonLineMatch[2]) - 1 : undefined;
      if (!isLikelyLocalFilePath(rawPath)) return null;
      return {
        path: rawPath,
        line: line !== undefined && Number.isFinite(line) && line >= 0 ? line : undefined,
      };
    } catch {
      return null;
    }
  }

  const normalizedHref = normalizeLocalFileHref(trimmed);
  if (!normalizedHref) {
    return null;
  }

  const normalized = normalizedHref.replace(/\\/g, '/');
  const hashLineMatch = normalized.match(/^(.*?)#L(\d+)(?:-L\d+)?$/i);
  const pathWithOptionalLine = hashLineMatch
    ? { path: hashLineMatch[1], line: Number(hashLineMatch[2]) - 1 }
    : { path: normalized, line: undefined };

  const colonLineMatch = pathWithOptionalLine.path.match(/^(.*?):(\d+)(?::\d+|-\d+)?$/);
  const splitPath = colonLineMatch ? colonLineMatch[1] : pathWithOptionalLine.path;
  const rawPath = (decodeUri ? safeDecodeUriComponent(splitPath) : splitPath)
    .replace(/\\/g, '/')
    .replace(/^\/([A-Za-z]:\/)/, '$1');
  const line = colonLineMatch
    ? Number(colonLineMatch[2]) - 1
    : pathWithOptionalLine.line;

  if (/^[a-z][a-z0-9+.-]*:/i.test(rawPath) && !/^[A-Za-z]:\//.test(rawPath)) {
    return null;
  }

  if (!isLikelyLocalFilePath(rawPath)) {
    return null;
  }

  return {
    path: rawPath,
    line: line !== undefined && Number.isFinite(line) && line >= 0 ? line : undefined,
  };
}

const encodeFilePath = (path: string) =>
  path.split('/').map((part) => (part === '.' || part === '..' ? part : encodeURIComponent(part))).join('/');

function toFileUrl(path: string): string | null {
  if (/^[A-Za-z]:\//.test(path)) return `file:///${path.slice(0, 2)}/${encodeFilePath(path.slice(3))}`;
  if (path.startsWith('//')) return path.length > 2 ? `file://${encodeFilePath(path.slice(2))}` : null;
  return path.startsWith('/') ? `file:///${encodeFilePath(path.slice(1))}` : null;
}

/** Resolves a local file target (relative or absolute, optionally with `:line`) into a `file://` URL. */
export function localFileHref(target: string, projectBasePath: string): string | null {
  const raw = (parseLocalFileTarget(target)?.path ?? target.trim()).replace(/\\/g, '/');
  if (!raw) return null;
  try {
    const direct = toFileUrl(raw);
    if (direct) return new URL(direct).href;
    const base = projectBasePath.trim().replace(/\\/g, '/');
    const baseUrl = base ? toFileUrl(base.endsWith('/') ? base : `${base}/`) : null;
    return baseUrl ? new URL(encodeFilePath(raw), baseUrl).href : null;
  } catch {
    return null;
  }
}

function isLikelyLocalFilePath(path: string): boolean {
  if (!path || path.startsWith('#')) return false;
  if (/^[A-Za-z]:\//.test(path)) return true;
  if (path.startsWith('./') || path.startsWith('../') || path.startsWith('/')) return true;
  if (path.includes('/')) return true;

  return /^(?!\.)[^\\/:*?"<>|\r\n]+\.[^\\/:*?"<>|\r\n]+$/.test(path);
}

function safeDecodeUriComponent(value: string): string {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}

function normalizeLocalFileHref(href: string): string | null {
  if (/^[a-z][a-z0-9+.-]*:/i.test(href) && !/^[A-Za-z]:(?:[\\/]|%5[Cc])/.test(href)) {
    return null;
  }

  return href.replace(/^\/([A-Za-z]:[\\/])/, '$1');
}
