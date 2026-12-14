import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import settings from '../../../api/myHrOrganizationSettingsApi';
import RetentionCard from '../../../pages/myhr/features/admin/RetentionCard';

vi.mock('../../../api/myHrOrganizationSettingsApi');

const preview = {
  timesheetsThrough: '2026-06-14', documentsThrough: '2025-12-14',
  timesheets: 3, attachments: 5, requests: 2, files: 4, token: 'reviewed',
};

describe('Record retention', () => {
  it('requires a preview and explicit confirmation before enabling cleanup', async () => {
    settings.previewRetention.mockResolvedValue({ data: { data: preview } });
    settings.enableRetention.mockResolvedValue({});
    render(<RetentionCard />);
    fireEvent.click(screen.getByText('Preview cleanup'));
    expect(await screen.findByText(/Timesheets \(3\).*Attachments \(5\)/)).toBeInTheDocument();
    expect(screen.getByText(/Document requests \(2\).*Files \(4\)/)).toBeInTheDocument();
    const enable = screen.getByRole('button', { name: /Delete eligible/ });
    expect(enable).toBeDisabled();
    expect(settings.enableRetention).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('checkbox'));
    fireEvent.click(enable);
    expect(await screen.findByText(/Daily cleanup enabled/)).toBeInTheDocument();
    expect(settings.enableRetention).toHaveBeenCalledWith('reviewed');
  });

  it('can pause an active policy', async () => {
    settings.previewRetention.mockResolvedValue({ data: { data: { ...preview, enabled: true } } });
    settings.pauseRetention.mockResolvedValue({});
    render(<RetentionCard />);
    fireEvent.click(screen.getByText('Preview cleanup'));
    fireEvent.click(await screen.findByText('Pause daily cleanup'));
    expect(await screen.findByText(/Daily cleanup paused/)).toBeInTheDocument();
    expect(settings.pauseRetention).toHaveBeenCalledOnce();
  });
});
