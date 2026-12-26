export function storedImageUrl(ref: string): string {
  return `images/stored/${ref}`;
}

function localResourceUrl(prefix: string, path: string, fallbackName: string, decodeUri = false): string {
  const normalized = toLocalImagePath(path, decodeUri);
  const name = normalized.split('/').pop() || fallbackName;
  return `${prefix}/${encodeURIComponent(name)}?path=${encodeURIComponent(normalized)}`;
}

export function localImageUrl(path: string, decodeUri = false): string {
  return localResourceUrl('images/local', path, 'image', decodeUri);
}

export function localHtmlUrl(path: string, decodeUri = false): string {
  return localResourceUrl('html/local', path, 'preview.html', decodeUri);
}

export function localFileUrl(path: string, decodeUri = false): string {
  return localResourceUrl('files/local', path, 'file', decodeUri);
}

export function isLocalImageHref(src: string): boolean {
  const trimmed = src.trim();
  if (!trimmed || trimmed.startsWith('//') || /^(?:https?:|data:|blob:|images\/)/i.test(trimmed)) return false;
  if (/^file:/i.test(trimmed)) {
    try { return new URL(trimmed).host === ''; } catch { return false; }
  }
  // Reject other URL schemes (e.g. mailto:, javascript:), while allowing Windows drive paths (C:/...).
  return !(/^[a-z][a-z0-9+.-]*:/i.test(trimmed) && !/^[A-Za-z]:[\\/]/.test(trimmed));
}

export function toLocalImagePath(src: string, decodeUri = false): string {
  const trimmed = src.trim();
  if (/^file:/i.test(trimmed)) {
    try {
      return decodeURIComponent(new URL(trimmed).pathname.replace(/^\/([A-Za-z]:\/)/, '$1'));
    } catch {
      return trimmed.replace(/^file:\/\//i, '').replace(/^\/([A-Za-z]:\/)/, '$1');
    }
  }
  let path = trimmed;
  if (decodeUri) {
    try { path = decodeURIComponent(trimmed); } catch { /* keep literal % */ }
  }
  return path.replace(/\\/g, '/').replace(/^\/([A-Za-z]:\/)/, '$1');
}
