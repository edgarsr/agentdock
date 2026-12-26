export function openFile(path: string, line?: number, osDefault?: boolean, browserResource?: 'html' | 'file'): void {
  if (typeof window.__openFile !== 'function') return;
  window.__openFile(JSON.stringify({ filePath: path, line, osDefault, browserResource }));
}
