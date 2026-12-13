import { Component, ReactNode, useEffect, useRef, useState } from 'react';
import { Button } from './ui/Button';

/** Without it, an error while rendering would leave an empty page; a reload restores the UI. */
class RenderErrorBoundary extends Component<{ children: ReactNode }, { failed: boolean }> {
  state = { failed: false };

  static getDerivedStateFromError() {
    return { failed: true };
  }

  render() {
    if (!this.state.failed) return this.props.children;
    return (
      <div className="flex h-full flex-col items-center justify-center gap-3 bg-background text-foreground">
        <span className="text-foreground-secondary">Agent Dock stopped after an error</span>
        <Button variant="primary" onClick={() => window.__reloadUi?.()}>Reload</Button>
      </div>
    );
  }
}

/**
 * Shows the UI, or, while another page (the IDE or a browser tab) shows it, an offer to take it over.
 * A browser page that has lost the IDE says so until it reconnects and reloads.
 */
export function UiOwnerGate({ children }: { children: ReactNode }) {
  const [elsewhere, setElsewhere] = useState(() => !!window.__agentDockElsewhere);
  const [disconnected, setDisconnected] = useState(() => !!window.__agentDockDisconnected);
  const contentRef = useRef<HTMLDivElement>(null);
  const overlayRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const onElsewhere = () => setElsewhere(true);
    const onDisconnected = () => setDisconnected(true);
    window.addEventListener('agent-dock-elsewhere', onElsewhere);
    window.addEventListener('agent-dock-disconnected', onDisconnected);
    if (window.__agentDockElsewhere) onElsewhere();
    if (window.__agentDockDisconnected) onDisconnected();
    return () => {
      window.removeEventListener('agent-dock-elsewhere', onElsewhere);
      window.removeEventListener('agent-dock-disconnected', onDisconnected);
    };
  }, []);

  const showOverlay = disconnected && !elsewhere && !!window.__settingsBridgeReady;

  useEffect(() => {
    const content = contentRef.current;
    if (content) {
      if (showOverlay) content.setAttribute('inert', '');
      else content.removeAttribute('inert');
    }
    if (showOverlay) overlayRef.current?.focus();
  }, [showOverlay]);

  if (elsewhere) {
    return (
      <div className="flex h-full flex-col items-center justify-center gap-3 bg-background text-foreground">
        <span className="text-foreground-secondary">Agent Dock is open elsewhere</span>
        <Button variant="primary" onClick={() => window.__takeOverUi?.()}>Take over here</Button>
      </div>
    );
  }

  if (disconnected && !window.__settingsBridgeReady) {
    return (
      <div className="flex h-full flex-col items-center justify-center gap-3 bg-background text-foreground">
        <span className="text-foreground-secondary">The IDE is not reachable</span>
        <Button variant="primary" onClick={() => window.__reloadUi?.()}>Reload</Button>
      </div>
    );
  }

  return (
    <>
      <div ref={contentRef} className="h-full">
        <RenderErrorBoundary>{children}</RenderErrorBoundary>
      </div>
      {showOverlay && (
        <div
          ref={overlayRef}
          role="alertdialog"
          aria-modal="true"
          tabIndex={-1}
          className="fixed inset-0 z-[200] flex items-center justify-center p-4 outline-none"
          style={{ backgroundColor: 'color-mix(in srgb, var(--ide-Panel-background) 75%, transparent)' }}
        >
          <div className="flex flex-col items-center gap-3 rounded-ide border border-border bg-background px-6 py-5 text-foreground">
            <span className="text-foreground-secondary">The IDE is not reachable</span>
            <Button variant="primary" onClick={() => window.__reloadUi?.()}>Reload</Button>
          </div>
        </div>
      )}
    </>
  );
}
