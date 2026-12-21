import '@testing-library/jest-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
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
    renderPage('EMPLOYEE'); await screen.findByText('E-100'); await user.click(screen.getByRole('button', { name: /Open representative console/i }));
    await user.type(screen.getByPlaceholderText('Name or employee ID'), 'Employee'); await user.click(await screen.findByRole('button', { name: /Employee One/ })); await user.click(screen.getByRole('button', { name: 'Tap in' }));
    await waitFor(() => expect(attendanceApi.tapIn).toHaveBeenCalledWith({ employeeUserId: 'employee-1', vendorName: 'TCS', campusName: 'Austin' }));
    await user.click(await screen.findByRole('button', { name: 'Tap out' })); await waitFor(() => expect(attendanceApi.tapOut).toHaveBeenCalledWith('event-1'));
  });

  it('submits manual tap-out corrections with a reason', async () => {
    const user = userEvent.setup(); attendanceApi.manualTapOut.mockResolvedValue({ id: 'event-1', status: 'MANUALLY_CLOSED' });
    renderPage(); await screen.findByText('E-100'); await user.click(screen.getByRole('button', { name: 'Add tap-out' })); await user.clear(screen.getByLabelText('Correction reason')); await user.type(screen.getByLabelText('Correction reason'), 'Employee left without tapping out'); await user.click(screen.getByRole('button', { name: 'Save correction' }));
    await waitFor(() => expect(attendanceApi.manualTapOut).toHaveBeenCalledWith('event-1', expect.objectContaining({ reason: 'Employee left without tapping out' })));
  });

  it('does not expose correction controls to an employee role', async () => { renderPage('EMPLOYEE'); await screen.findByText('E-100'); expect(screen.queryByRole('button', { name: 'Add tap-out' })).not.toBeInTheDocument(); });
});
