import '@testing-library/jest-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import AttendanceLivePage from '../../../pages/myhr/features/attendance/AttendanceLivePage';
import attendanceApi from '../../../api/attendanceApi';

vi.mock('../../../api/attendanceApi');

const assignment = { id: 'a1', vendorName: 'TCS', campusName: 'Austin' };
const defaults = () => {
  attendanceApi.summary.mockResolvedValue({ peopleCurrentlyInOffice: 1, totalTapIns: 2, missingTapOuts: 1, averageCompletedDurationMinutes: 420 });
  attendanceApi.listEvents.mockResolvedValue({ items: [{ id: 'event-1', employeeId: 'E-100', campusName: 'Austin', vendorName: 'TCS', tapInAt: '2026-12-08T14:00:00Z', status: 'OPEN', identificationMethod: 'MANUAL' }] });
  attendanceApi.listCampuses.mockResolvedValue([{ name: 'Austin' }]);
  attendanceApi.listAssignments.mockResolvedValue([assignment]);
  attendanceApi.myAssignments.mockResolvedValue([assignment]);
  attendanceApi.openSessions.mockResolvedValue([]);
};

function renderPage(role = 'COMPANY_ADMIN') {
  return render(<MemoryRouter><AttendanceLivePage role={role} /></MemoryRouter>);
}

describe('AttendanceLivePage', () => {
  beforeEach(() => { vi.clearAllMocks(); defaults(); });

  it('maps live summary and event DTOs into the dashboard', async () => {
    renderPage();
    expect(await screen.findByText('E-100')).toBeInTheDocument();
    expect(screen.getAllByText('1')).toHaveLength(2);
    expect(screen.getByText('7h 0m')).toBeInTheDocument();
    expect(screen.getByText('MANUAL')).toBeInTheDocument();
  });

  it('passes date and vendor filters to the backend', async () => {
    const user = userEvent.setup(); renderPage();
    await screen.findByText('E-100');
    await user.click(screen.getByRole('button', { name: /DATE RANGE/i }));
    await user.clear(screen.getByLabelText('Start date')); await user.type(screen.getByLabelText('Start date'), '2026-12-01');
    await user.clear(screen.getByLabelText('End date')); await user.type(screen.getByLabelText('End date'), '2026-12-07');
    await user.click(screen.getByRole('button', { name: 'Apply dates' }));
    await user.selectOptions(screen.getByLabelText('Filter by vendor'), 'TCS');
    await waitFor(() => expect(attendanceApi.listEvents).toHaveBeenLastCalledWith(expect.objectContaining({ startDate: '2026-12-01', endDate: '2026-12-07', vendor: 'TCS' })));
  });

  it('allows an assigned representative to search, tap in, and tap out', async () => {
    const user = userEvent.setup(); attendanceApi.searchEmployees.mockResolvedValue([{ userId: 'employee-1', employeeId: 'E-1', name: 'Employee One' }]); attendanceApi.tapIn.mockResolvedValue({ id: 'event-1', status: 'OPEN' }); attendanceApi.tapOut.mockResolvedValue({ id: 'event-1', status: 'COMPLETED' });
    renderPage('EMPLOYEE'); await screen.findByText('Representative console'); await user.click(screen.getByRole('button', { name: /Open representative console/i }));
    await user.type(screen.getByPlaceholderText('Name or employee ID'), 'Employee'); await user.click(await screen.findByRole('button', { name: /Employee One/ })); await user.click(screen.getByRole('button', { name: 'Tap in' }));
    await waitFor(() => expect(attendanceApi.tapIn).toHaveBeenCalledWith({ employeeUserId: 'employee-1', vendorName: 'TCS', campusName: 'Austin' }));
    await user.click(await screen.findByRole('button', { name: 'Tap out' })); await waitFor(() => expect(attendanceApi.tapOut).toHaveBeenCalledWith('event-1'));
  });

  it('submits manual tap-out corrections with a reason', async () => {
    const user = userEvent.setup(); attendanceApi.manualTapOut.mockResolvedValue({ id: 'event-1', status: 'MANUALLY_CLOSED' });
    renderPage(); await screen.findByText('E-100'); await user.click(screen.getByRole('button', { name: 'Add tap-out' })); await user.clear(screen.getByLabelText('Correction reason')); await user.type(screen.getByLabelText('Correction reason'), 'Employee left without tapping out'); await user.click(screen.getByRole('button', { name: 'Save correction' }));
    await waitFor(() => expect(attendanceApi.manualTapOut).toHaveBeenCalledWith('event-1', expect.objectContaining({ reason: 'Employee left without tapping out' })));
  });

  it('does not expose manager reports or correction controls to an employee role', async () => { renderPage('EMPLOYEE'); await screen.findByText('Representative console'); expect(screen.queryByText('People in office')).not.toBeInTheDocument(); expect(screen.queryByRole('button', { name: 'Add tap-out' })).not.toBeInTheDocument(); });

  it('exposes insights management only to HR/Admin roles', async () => {
    renderPage('COMPANY_ADMIN'); expect(await screen.findByRole('button', { name: 'Manage Insights Access' })).toBeInTheDocument();
    cleanup(); renderPage('EMPLOYEE'); await screen.findByText('Representative console'); expect(screen.queryByRole('button', { name: 'Manage Insights Access' })).not.toBeInTheDocument();
  });

  it('opens and closes the employee representative console', async () => {
    const user = userEvent.setup();
    renderPage('EMPLOYEE');
    await screen.findByText('Representative console');
    await user.click(screen.getByRole('button', { name: 'Open representative console' }));
    expect(screen.getByRole('dialog')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Close representative console' }));
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('starts camera only after explicit action and releases tracks on stop and close', async () => {
    const user = userEvent.setup(); const track = { stop: vi.fn() }; const stream = { getTracks: () => [track] };
    navigator.mediaDevices = { getUserMedia: vi.fn().mockResolvedValue(stream) };
    HTMLMediaElement.prototype.play = vi.fn().mockResolvedValue(undefined);
    renderPage('EMPLOYEE'); await screen.findByText('Representative console');
    await user.click(screen.getByRole('button', { name: 'Open representative console' }));
    expect(navigator.mediaDevices.getUserMedia).not.toHaveBeenCalled();
    await user.click(screen.getByRole('button', { name: 'Start Camera' }));
    await waitFor(() => expect(navigator.mediaDevices.getUserMedia).toHaveBeenCalledWith({ video: true, audio: false }));
    await user.click(screen.getByRole('button', { name: 'Stop Camera' })); expect(track.stop).toHaveBeenCalled();
    await user.click(screen.getByRole('button', { name: 'Close representative console' }));
  });

  it('shows camera denial without affecting manual attendance controls', async () => {
    const user = userEvent.setup(); navigator.mediaDevices = { getUserMedia: vi.fn().mockRejectedValue(Object.assign(new Error(), { name: 'NotAllowedError' })) };
    renderPage('EMPLOYEE'); await screen.findByText('Representative console'); await user.click(screen.getByRole('button', { name: 'Open representative console' })); await user.click(screen.getByRole('button', { name: 'Start Camera' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Camera permission was denied'); expect(screen.getByRole('button', { name: 'Tap in' })).toBeInTheDocument();
  });
});
