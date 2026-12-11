import { useEffect, useRef, useState } from 'react';
import { loadPdfJs } from '../../pages/myhr/features/documentRequests/i983/pdfRendering';
import './AndroidPdfPreview.css';

export default function AndroidPdfPreview({ blob, url, onDownload }) {
  const [pdf, setPdf] = useState(null);
  const [page, setPage] = useState(1);
  const [status, setStatus] = useState('loading');
  const canvasRef = useRef(null);

  useEffect(() => {
    const controller = new AbortController();
    let task;
    async function load() {
      setPdf(null);
      setPage(1);
      setStatus('loading');
      const source = blob || await fetch(url, { signal: controller.signal }).then((response) => {
        if (!response.ok) throw new Error('PDF unavailable');
        return response.blob();
      });
      const [data, pdfjs] = await Promise.all([source.arrayBuffer(), loadPdfJs()]);
      if (controller.signal.aborted) return;
      task = pdfjs.getDocument({ data, isEvalSupported: false });
      const loaded = await task.promise;
      if (!controller.signal.aborted) setPdf(loaded);
    }
    load().catch(() => { if (!controller.signal.aborted) setStatus('error'); });
    return () => {
      controller.abort();
      void task?.destroy().catch(() => {});
    };
  }, [blob, url]);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!pdf || !canvas) return undefined;
    let active = true;
    let renderTask;
    setStatus('loading');
    async function render() {
      const current = await pdf.getPage(page);
      if (!active) return;
      const original = current.getViewport({ scale: 1 });
      const viewport = current.getViewport({ scale: 1440 / Math.max(original.width, original.height) });
      canvas.width = Math.ceil(viewport.width);
      canvas.height = Math.ceil(viewport.height);
      renderTask = current.render({ canvas, canvasContext: canvas.getContext('2d'), viewport });
      await renderTask.promise;
      if (active) setStatus('ready');
    }
    render().catch(() => { if (active) setStatus('error'); });
    return () => {
      active = false;
      renderTask?.cancel();
    };
  }, [pdf, page]);

  return <div className="android-pdf-preview">
    {pdf?.numPages > 1 && <nav aria-label="PDF pages">
      <button type="button" disabled={page === 1} onClick={() => setPage(page - 1)}>Previous page</button>
      <span aria-live="polite">{page} / {pdf.numPages}</span>
      <button type="button" disabled={page === pdf.numPages} onClick={() => setPage(page + 1)}>Next page</button>
    </nav>}
    {status === 'loading' && <p role="status">Loading PDF preview…</p>}
    {status === 'error' && <>
      <p role="alert">This PDF couldn’t be previewed.</p>
      {onDownload && <button type="button" className="wp-button wp-button--secondary" onClick={onDownload}>Download original PDF</button>}
    </>}
    {pdf && <canvas key={page} ref={canvasRef} hidden={status !== 'ready'} role="img" aria-label={`PDF page ${page} of ${pdf.numPages}`} />}
  </div>;
}
