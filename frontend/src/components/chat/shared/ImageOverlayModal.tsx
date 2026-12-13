import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Check, ChevronLeft, ChevronRight, Copy, Download, X } from 'lucide-react';
import { Tooltip } from './Tooltip';
import { LoadingSpinner } from '../../ui/LoadingSpinner';

interface ImageOverlayModalProps {
  src: string | null;
  onClose: () => void;
  // The images to step through, of which [src] is the one at [index].
  navigation?: { index: number; count: number; onNavigate: (index: number) => void };
}

type ActionStatus = 'copied' | 'downloaded';

const overlayButtonClassName = 'flex h-8 w-8 items-center justify-center rounded bg-secondary text-foreground ' +
  'transition-colors hover:bg-hover hover:text-foreground focus:outline-none focus-visible:ring-2 ' +
  'focus-visible:ring-primary focus-visible:ring-offset-2 focus-visible:ring-offset-black';

// An arrow at an end stays in place, invisible, so that the counter between the arrows stays centred.
const navigationButtonClassName = 'flex h-8 w-8 items-center justify-center rounded opacity-70 transition-opacity ' +
  'hover:opacity-100 focus:outline-none focus-visible:ring-2 focus-visible:ring-primary disabled:invisible';

const LOADING_INDICATOR_DELAY_MS = 300;

const MIN_IMAGE_SIZE = 100;

export const ImageOverlayModal: React.FC<ImageOverlayModalProps> = ({ src, onClose, navigation }) => {
  // The status belongs to the image it was set for.
  const [status, setStatus] = useState<{ action: ActionStatus; src: string } | null>(null);
  const [failedSrc, setFailedSrc] = useState<string | null>(null);
  // The image that has loaded, with its natural size.
  const [loaded, setLoaded] = useState<{ src: string; width: number; height: number } | null>(null);
  // The image that has been loading for longer than the spinner delay.
  const [slowSrc, setSlowSrc] = useState<string | null>(null);
  const containerRef = useRef<HTMLDivElement>(null);
  const prevFocusRef = useRef<HTMLElement | null>(null);
  const timerRef = useRef<number | null>(null);
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;
  const navigationRef = useRef(navigation);
  navigationRef.current = navigation;
  const isOpen = src !== null;
  const shownStatus = status?.src === src ? status.action : null;
  const shownImage = loaded?.src === src ? loaded : null;
  const enlargement = shownImage ? MIN_IMAGE_SIZE / (Math.max(shownImage.width, shownImage.height) || MIN_IMAGE_SIZE) : 1;

  const flashStatus = useCallback((action: ActionStatus, imageSrc: string) => {
    if (timerRef.current !== null) window.clearTimeout(timerRef.current);
    setStatus({ action, src: imageSrc });
    timerRef.current = window.setTimeout(() => setStatus(null), 1800);
  }, []);

  const navigate = useCallback((step: number) => {
    const nav = navigationRef.current;
    const index = nav ? nav.index + step : -1;
    if (!nav || index < 0 || index >= nav.count) return false;
    nav.onNavigate(index);
    return true;
  }, []);

  useEffect(() => {
    if (!isOpen) return;
    prevFocusRef.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const focusTimer = window.setTimeout(() => containerRef.current?.focus(), 0);

    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        onCloseRef.current();
        return;
      }
      const step = e.key === 'ArrowLeft' ? -1 : e.key === 'ArrowRight' ? 1 : 0;
      if (step === 0 || e.altKey || e.ctrlKey || e.metaKey || e.shiftKey) return;
      if (navigate(step)) e.preventDefault();
    };
    window.addEventListener('keydown', onKeyDown);

    return () => {
      window.clearTimeout(focusTimer);
      if (timerRef.current !== null) window.clearTimeout(timerRef.current);
      setStatus(null);
      setLoaded(null);
      window.removeEventListener('keydown', onKeyDown);
      prevFocusRef.current?.focus();
    };
  }, [isOpen, navigate]);

  useEffect(() => {
    if (!src) return;
    const timer = window.setTimeout(() => setSlowSrc(src), LOADING_INDICATOR_DELAY_MS);
    return () => window.clearTimeout(timer);
  }, [src]);

  const handleCopy = useCallback(async () => {
    if (!src || !navigator.clipboard?.write || typeof ClipboardItem === 'undefined') return;
    try {
      const pngPromise = resolveImageBlob(src).then((blob) => (
        blob.type === 'image/png' ? blob : convertBlobToPng(blob)
      ));
      await navigator.clipboard.write([new ClipboardItem({ 'image/png': pngPromise })]);
      flashStatus('copied', src);
    } catch (err) {
      console.warn('[ImageOverlayModal] Copy failed:', err);
    }
  }, [src, flashStatus]);

  const handleDownload = useCallback(async () => {
    if (!src) return;
    try {
      const blob = await resolveImageBlob(src);
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = getDownloadFilename(src);
      link.rel = 'noopener';
      link.click();
      URL.revokeObjectURL(url);
      flashStatus('downloaded', src);
    } catch (err) {
      console.warn('[ImageOverlayModal] Download failed:', err);
    }
  }, [src, flashStatus]);

  if (!src) return null;

  return (
    <div
      ref={containerRef}
      role="dialog"
      aria-modal="true"
      aria-label="Image preview"
      tabIndex={-1}
      className={`absolute inset-0 z-[100] bg-black bg-opacity-50 flex items-center
        justify-center px-8 pt-8 ${navigation ? 'pb-12' : 'pb-8'} cursor-zoom-out outline-none`}
      onClick={onClose}
    >
      <div
        className="absolute right-4 top-4 z-10 flex items-center gap-1.5 px-2 py-2"
        onClick={(e) => e.stopPropagation()}
      >
        <Tooltip content="Copy" variant="minimal">
          <button type="button" aria-label="Copy" className={overlayButtonClassName} onClick={handleCopy}>
            {shownStatus === 'copied' ? <Check size={13} /> : <Copy size={16} />}
          </button>
        </Tooltip>
        <Tooltip content="Download" variant="minimal">
          <button type="button" aria-label="Download" className={overlayButtonClassName} onClick={handleDownload}>
            {shownStatus === 'downloaded' ? <Check size={14} /> : <Download size={16} />}
          </button>
        </Tooltip>
        <Tooltip content="Close" variant="minimal">
          <button type="button" aria-label="Close" className={overlayButtonClassName} onClick={onClose}>
            <X size={14} />
          </button>
        </Tooltip>
      </div>

      {navigation && (
        <div className="absolute bottom-1 left-1/2 z-10 flex -translate-x-1/2 items-center gap-1 text-xs tabular-nums
          text-foreground cursor-default" onClick={(e) => e.stopPropagation()}>
          <button type="button" aria-label="Previous image" className={navigationButtonClassName}
            disabled={navigation.index === 0} onClick={() => navigate(-1)}>
            <ChevronLeft size={16} />
          </button>
          <span>{navigation.index + 1} / {navigation.count}</span>
          <button type="button" aria-label="Next image" className={navigationButtonClassName}
            disabled={navigation.index === navigation.count - 1} onClick={() => navigate(1)}>
            <ChevronRight size={16} />
          </button>
        </div>
      )}

      {failedSrc === src ? (
        <div className="rounded bg-secondary px-3 py-2 text-sm text-foreground-secondary">Image unavailable</div>
      ) : (
        <>
          {!shownImage && slowSrc === src && <LoadingSpinner className="h-6 w-6 text-foreground" />}
          {/* A new element for each image, so that the previous image does not stay shown while the next one loads.
              The enlargement and the border keep a tiny or transparent image noticeable. */}
          <img
            key={src}
            src={src}
            draggable={false}
            alt=""
            onLoad={(e) => setLoaded({ src, width: e.currentTarget.naturalWidth, height: e.currentTarget.naturalHeight })}
            onError={() => setFailedSrc(src)}
            style={shownImage && enlargement > 1
              ? { width: shownImage.width * enlargement, height: shownImage.height * enlargement } : undefined}
            className={`max-h-full max-w-full min-h-0 min-w-0 object-contain rounded-lg border border-border
              ${shownImage ? '' : 'hidden'}`}
          />
        </>
      )}
    </div>
  );
};

function getDownloadFilename(src: string): string {
  const raw = src.split('?')[0].split(/[\\/]/).pop();
  if (!raw) return 'image.png';
  let name = raw;
  try {
    name = decodeURIComponent(raw);
  } catch {
    // Keep raw segment if it contains a literal `%`.
  }
  return /\.(png|jpe?g|gif|webp|bmp|svg)$/i.test(name) ? name : 'image.png';
}

async function resolveImageBlob(src: string): Promise<Blob> {
  const res = await fetch(src);
  if (!res.ok) throw new Error(`Failed to load image (${res.status})`);
  return res.blob();
}

async function convertBlobToPng(blob: Blob): Promise<Blob> {
  const bitmap = await createImageBitmap(blob);
  try {
    const canvas = document.createElement('canvas');
    canvas.width = bitmap.width;
    canvas.height = bitmap.height;
    const ctx = canvas.getContext('2d');
    if (!ctx) throw new Error('Failed to get canvas 2d context');
    ctx.drawImage(bitmap, 0, 0);
    return await new Promise<Blob>((resolve, reject) => {
      canvas.toBlob((result) => {
        if (result) resolve(result);
        else reject(new Error('Failed to convert canvas to PNG blob'));
      }, 'image/png');
    });
  } finally {
    bitmap.close();
  }
}
