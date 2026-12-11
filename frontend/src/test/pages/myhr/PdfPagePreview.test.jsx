import { afterEach, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import DocumentViewerModal from '../../../components/global/DocumentViewerModal';
import documentApi from '../../../api/documentApi';
import { SupportingDocumentList } from '../../../pages/myhr/features/timesheets/TimesheetsPage';
import { loadPdfJs } from '../../../pages/myhr/features/documentRequests/i983/pdfRendering';

vi.mock('../../../pages/myhr/features/documentRequests/i983/pdfRendering', () => ({ loadPdfJs: vi.fn() }));
afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

const file = {
  url: 'blob:sample-pdf', fileName: 'Timesheet.pdf', contentType: 'application/pdf',
  blob: { arrayBuffer: async () => new ArrayBuffer(16) },
};

function mockPdf(numPages) {
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue({});
  const renderPage = vi.fn(() => ({ promise: Promise.resolve(), cancel: vi.fn() }));
  const getPage = vi.fn().mockResolvedValue({ getViewport: () => ({ width: 600, height: 800 }), render: renderPage });
  const destroy = vi.fn().mockResolvedValue(undefined);
  loadPdfJs.mockResolvedValue({
    getDocument: () => ({ promise: Promise.resolve({ getPage, numPages }), destroy }),
  });
  return { getPage, destroy };
}

it('renders PDF pages in the shared viewer and allows moving between pages', async () => {
  const { getPage, destroy } = mockPdf(2);
  const view = render(<DocumentViewerModal isOpen file={file} onClose={vi.fn()} />);
  expect(await screen.findByRole('img', { name: 'PDF page 1 of 2' })).toBeVisible();
  expect(view.container.querySelector('iframe')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Next page' }));
  expect(await screen.findByRole('img', { name: 'PDF page 2 of 2' })).toBeVisible();
  expect(getPage.mock.calls).toEqual([[1], [2]]);
  view.unmount();
  expect(destroy).toHaveBeenCalledOnce();
});

it('opens an attached timesheet PDF inline even with a desktop user agent', async () => {
  vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('Mozilla/5.0 (X11; Linux x86_64) Chrome/131.0.0.0');
  const { destroy } = mockPdf(1);
  const download = vi.spyOn(documentApi, 'download').mockResolvedValue({
    data: new Blob(['%PDF-1.7'], { type: 'application/pdf' }),
  });
  vi.stubGlobal('URL', Object.assign(class extends URL {}, {
    createObjectURL: vi.fn(() => file.url),
    revokeObjectURL: vi.fn(),
  }));

  const { container } = render(<SupportingDocumentList documents={[{ id: 'pdf-1', fileName: file.fileName }]} />);
  fireEvent.click(screen.getByRole('button', { name: 'View document' }));
  expect(await screen.findByRole('img', { name: 'PDF page 1 of 1' })).toBeVisible();
  expect(download).toHaveBeenCalledWith('pdf-1');
  expect(container.querySelector('iframe')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Close preview' }));
  expect(screen.queryByRole('img', { name: 'PDF page 1 of 1' })).not.toBeInTheDocument();
  expect(destroy).toHaveBeenCalledOnce();
});

it('continues to display image attachments directly', () => {
  const image = { url: 'blob:sample-image', fileName: 'Timesheet.png', contentType: 'image/png' };
  render(<DocumentViewerModal isOpen file={image} onClose={vi.fn()} />);
  expect(screen.getByRole('img', { name: 'Timesheet.png' })).toHaveAttribute('src', image.url);
});

it('offers a download fallback only when the viewer supplies a download action', async () => {
  loadPdfJs.mockRejectedValue(new Error('PDF unavailable'));
  const onDownload = vi.fn();
  const view = render(<DocumentViewerModal isOpen file={file} onClose={vi.fn()} />);
  await screen.findByRole('alert');
  expect(screen.queryByRole('button', { name: 'Download original PDF' })).not.toBeInTheDocument();
  view.rerender(<DocumentViewerModal isOpen file={file} onClose={vi.fn()} onDownload={onDownload} />);
  fireEvent.click(screen.getByRole('button', { name: 'Download original PDF' }));
  expect(onDownload).toHaveBeenCalledOnce();
});
