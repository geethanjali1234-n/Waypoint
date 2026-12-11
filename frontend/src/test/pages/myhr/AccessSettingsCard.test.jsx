import { beforeEach, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import AccessSettingsCard from '../../../pages/myhr/features/access/AccessSettingsCard';
import api from '../../../api/myHrOrganizationAccessApi';

vi.mock('../../../api/myHrOrganizationAccessApi', () => ({
  default: { get: vi.fn(), save: vi.fn(), candidates: vi.fn() },
}));

beforeEach(() => vi.resetAllMocks());

it('saves separate document permissions and revokes them using the latest version', async () => {
  const view = { DOCUMENT_VIEW: { scope: 'ORGANIZATION', employeeIds: [] } };
  api.get.mockResolvedValue({ data: { data: { version: null, grants: {} } } });
  api.save.mockResolvedValueOnce({ data: { data: { version: 0, grants: view } } })
    .mockResolvedValueOnce({ data: { data: { version: 1, grants: {} } } });
  render(<AccessSettingsCard employeeId="staff" />);

  fireEvent.change(await screen.findByLabelText('View released employee documents'), {
    target: { value: 'ORGANIZATION' },
  });
  fireEvent.click(screen.getByRole('button', { name: 'Save access' }));
  const confirmation = await screen.findByText('Organization access saved.');
  expect(confirmation).toHaveAttribute('role', 'status');
  expect(confirmation.closest('form')).toContainElement(screen.getByRole('button', { name: 'Save access' }));
  expect(api.save).toHaveBeenNthCalledWith(1, 'staff', { version: null, grants: view });
  expect(screen.getByLabelText('Use document download action')).toHaveValue('');

  fireEvent.click(screen.getByRole('button', { name: 'Clear grants' }));
  expect(screen.queryByText('Organization access saved.')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: 'Save access' }));
  await waitFor(() => expect(api.save).toHaveBeenNthCalledWith(2, 'staff', { version: 0, grants: {} }));
});

it('loads saved names and keeps suggestions open while selecting multiple employees', async () => {
  const lucia = { id: 'lucia', name: 'Lucia Garcia', loginId: 'EMP003', role: 'EMPLOYEE' };
  const maya = { id: 'maya', name: 'Maya Garcia', loginId: 'EMP007', role: 'EMPLOYEE' };
  const rafael = { id: 'rafael', name: 'Rafael Garcia', loginId: 'HR004', role: 'HR' };
  const grants = { DIRECTORY_VIEW: { scope: 'SELECTED', employeeIds: [lucia.id] } };
  api.get.mockResolvedValue({ data: { data: { version: 2, grants, selectedEmployees: { lucia } } } });
  api.candidates.mockResolvedValue({ data: { data: [maya, rafael] } });
  const saved = { DIRECTORY_VIEW: { scope: 'SELECTED', employeeIds: [maya.id, rafael.id] } };
  api.save.mockResolvedValue({ data: { data: { version: 3, grants: saved, selectedEmployees: { maya, rafael } } } });
  render(<AccessSettingsCard employeeId="staff" />);

  expect(await screen.findByRole('button', { name: /Remove Lucia Garcia.*EMP003/ })).toBeInTheDocument();
  const input = screen.getByRole('combobox', { name: /Find by employee name or login ID for View employee directory/ });
  fireEvent.change(input, { target: { value: 'Gar' } });
  const first = await screen.findByRole('option', { name: /Maya Garcia.*EMP007/ });
  expect(api.candidates).toHaveBeenCalledWith('Gar', 'staff', expect.any(AbortSignal));
  fireEvent.keyDown(input, { key: 'ArrowDown' });
  fireEvent.keyDown(input, { key: 'Enter' });
  expect(first).toHaveAttribute('aria-selected', 'true');
  const second = screen.getByRole('option', { name: /Rafael Garcia.*HR004/ });
  fireEvent.pointerMove(second);
  expect(second).toHaveAttribute('data-highlighted', 'true');
  fireEvent.click(second);

  fireEvent.keyDown(input, { key: 'Escape' });
  const selections = screen.getByRole('list', { name: 'Selected employees' });
  expect(within(selections).getAllByRole('listitem')).toHaveLength(3);
  fireEvent.click(within(selections).getByRole('button', { name: /Remove Lucia Garcia/ }));
  fireEvent.click(screen.getByRole('button', { name: 'Save access' }));
  await waitFor(() => expect(api.save).toHaveBeenCalledWith('staff', { version: 2, grants: saved }));
  expect(await within(selections).findByRole('button', { name: /Remove Maya Garcia.*EMP007/ })).toBeInTheDocument();
});

it('shows progress and keeps a rejected save next to the save button', async () => {
  api.get.mockResolvedValue({ data: { data: { version: 1, grants: {} } } });
  let finishSave;
  api.save.mockReturnValue(new Promise((resolve) => { finishSave = resolve; }));
  render(<AccessSettingsCard employeeId="staff" />);
  const permission = await screen.findByLabelText('View employee directory');
  fireEvent.change(permission, { target: { value: 'ASSIGNED' } });
  fireEvent.click(screen.getByRole('button', { name: 'Save access' }));

  expect(screen.getByRole('button', { name: 'Saving access…' })).toBeDisabled();
  expect(screen.queryByText('Organization access saved.')).not.toBeInTheDocument();

  finishSave({ data: { success: false, message: 'Access changed. Reload it before saving.' } });
  const error = await screen.findByRole('alert');
  expect(error).toHaveTextContent('Access changed. Reload it before saving.');
  expect(error.closest('form')).toContainElement(screen.getByRole('button', { name: 'Save access' }));
  expect(permission).toHaveValue('ASSIGNED');
  expect(screen.queryByText('Organization access saved.')).not.toBeInTheDocument();
});
