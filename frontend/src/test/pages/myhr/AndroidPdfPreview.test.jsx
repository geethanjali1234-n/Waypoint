import { afterEach, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import DocumentViewerModal from '../../../components/global/DocumentViewerModal';
import { getMobileOS } from '../../../utils/deviceDetection';
import { loadPdfJs } from '../../../pages/myhr/features/documentRequests/i983/pdfRendering';

vi.mock('../../../utils/deviceDetection', () => ({ getMobileOS: vi.fn() }));
vi.mock('../../../pages/myhr/features/documentRequests/i983/pdfRendering', () => ({ loadPdfJs: vi.fn() }));
afterEach(() => vi.restoreAllMocks());

const file = {
  url: 'blob:sample-pdf', fileName: 'Timesheet.pdf', contentType: 'application/pdf',
  blob: { arrayBuffer: async () => new ArrayBuffer(16) },
};

it('renders Android PDF pages in Waypoint and allows moving between pages', async () => {
  getMobileOS.mockReturnValue('android');
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue({});
  const renderPage = vi.fn(() => ({ promise: Promise.resolve(), cancel: vi.fn() }));
  const getPage = vi.fn().mockResolvedValue({ getViewport: () => ({ width: 600, height: 800 }), render: renderPage });
  const destroy = vi.fn().mockResolvedValue(undefined);
  loadPdfJs.mockResolvedValue({
    getDocument: () => ({ promise: Promise.resolve({ getPage, numPages: 2 }), destroy }),
  });

  const view = render(<DocumentViewerModal isOpen file={file} onClose={vi.fn()} />);
  expect(await screen.findByRole('img', { name: 'PDF page 1 of 2' })).toBeVisible();
  expect(view.container.querySelector('iframe')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Next page' }));
  expect(await screen.findByRole('img', { name: 'PDF page 2 of 2' })).toBeVisible();
  expect(getPage.mock.calls).toEqual([[1], [2]]);
  view.unmount();
  expect(destroy).toHaveBeenCalledOnce();
});

it('preserves the existing iOS PDF preview', () => {
  getMobileOS.mockReturnValue('ios');
  const { container } = render(<DocumentViewerModal isOpen file={file} onClose={vi.fn()} />);
  expect(container.querySelector('iframe')).toHaveAttribute('src', file.url);
});

it('continues to display image attachments directly on Android', () => {
  getMobileOS.mockReturnValue('android');
  const image = { url: 'blob:sample-image', fileName: 'Timesheet.png', contentType: 'image/png' };
  render(<DocumentViewerModal isOpen file={image} onClose={vi.fn()} />);
  expect(screen.getByRole('img', { name: 'Timesheet.png' })).toHaveAttribute('src', image.url);
});

it('offers a download fallback only when the viewer supplies a download action', async () => {
  getMobileOS.mockReturnValue('android');
  loadPdfJs.mockRejectedValue(new Error('PDF unavailable'));
  const onDownload = vi.fn();
  const view = render(<DocumentViewerModal isOpen file={file} onClose={vi.fn()} />);
  await screen.findByRole('alert');
  expect(screen.queryByRole('button', { name: 'Download original PDF' })).not.toBeInTheDocument();
  view.rerender(<DocumentViewerModal isOpen file={file} onClose={vi.fn()} onDownload={onDownload} />);
  fireEvent.click(screen.getByRole('button', { name: 'Download original PDF' }));
  expect(onDownload).toHaveBeenCalledOnce();
});
