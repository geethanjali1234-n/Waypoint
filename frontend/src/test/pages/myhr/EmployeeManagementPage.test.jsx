import { beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import EmployeeManagementPage from '../../../pages/myhr/features/employeeManagement/EmployeeManagementPage';
import myHrAccountApi from '../../../api/myHrAccountApi';
import { saveMyHrAuthentication } from '../../../auth/myHrSession';

vi.mock('../../../api/myHrAccountApi');

const managers = [
  { userId: 'hr-self', loginId: 'TD001', firstName: 'Anil', lastName: 'Patel' },
  { userId: 'hr-sarah', loginId: 'TD002', firstName: 'Sarah', lastName: 'Jones', roleLabel: 'HR' },
  { userId: 'company-admin', loginId: 'TDADMIN', roleLabel: 'Company Admin' },
];

function renderPage(role) {
  saveMyHrAuthentication('signed-jwt', { loginId: role === 'COMPANY_ADMIN' ? 'TDADMIN' : 'TD001', role });
  return render(<MemoryRouter><EmployeeManagementPage role={role} /></MemoryRouter>);
}

async function openAccountForm(user) {
  await user.click(screen.getByRole('button', { name: 'Create Account' }));
  return screen.getByRole('dialog', { name: 'Create Account' });
}

async function fillRequiredProfile(user, dialog, phoneNumber = '312-555-0100') {
  const set = (label, value) => fireEvent.change(within(dialog).getByLabelText(label), { target: { value } });
  set(/First Name/, ' John ');
  set(/Last Name/, ' Smith ');
  set(/Personal Email/, ' JOHN@EXAMPLE.COM ');
  set(/Phone Number/, phoneNumber);
  set(/Designation/, ' Software Engineer ');
  await user.selectOptions(within(dialog).getByLabelText(/Employment Type/), 'FULL_TIME');
  set(/Start Date/, '2026-09-08');
  set(/Street Address/, ' 1 Main Street ');
  set(/^City/, ' Austin ');
  set(/^State/, ' Texas ');
  set(/ZIP Code/, ' 78701 ');
}

async function continueAndCreate(user) {
  await user.click(screen.getByRole('button', { name: 'Continue' }));
  const review = await screen.findByRole('dialog', { name: 'Account Setup / Review' });
  await user.click(within(review).getByRole('button', { name: 'Create Account' }));
}

describe('EmployeeManagementPage account creation', () => {
  beforeEach(() => {
    localStorage.clear();
    vi.clearAllMocks();
    myHrAccountApi.getEligibleReportingManagers.mockResolvedValue({ data: { data: managers } });
  });

  it('confirms a corrected welcome address and retries delivery without recreating the employee', async () => {
    const user = userEvent.setup();
    const account = { userId: 'employee-1', loginId: 'TD011', employeeId: 'TD011', role: 'EMPLOYEE', email: 'john@example.com' };
    myHrAccountApi.createEmployeeAccount.mockResolvedValue({ data: { data: { ...account, emailDelivered: true } } });
    const updated = { ...account, email: 'smith@example.com' };
    myHrAccountApi.resendWelcome.mockResolvedValueOnce({ data: { data: { ...updated, emailDelivered: false } } })
      .mockResolvedValueOnce({ data: { data: { ...updated, emailDelivered: true } } });
    renderPage('HR');
    const dialog = await openAccountForm(user);
    await fillRequiredProfile(user, dialog);
    await user.selectOptions(within(dialog).getByLabelText(/Reporting Manager/), 'hr-self');
    await continueAndCreate(user);
    fireEvent.click(await screen.findByRole('button', { name: /Edit email & resend/ }));
    const modal = within(screen.getByRole('dialog', { name: 'Resend sign-in details' }));
    fireEvent.change(modal.getByLabelText(/Personal Email/), { target: { value: updated.email } });
    fireEvent.click(modal.getByText('Save and resend'));
    expect(myHrAccountApi.resendWelcome).not.toHaveBeenCalled();
    fireEvent.change(modal.getByLabelText(/Confirm new email/), { target: { value: updated.email } });
    fireEvent.click(modal.getByText('Save and resend'));
    expect(await modal.findByRole('alert')).toHaveTextContent('delivery failed');
    expect(myHrAccountApi.resendWelcome).toHaveBeenCalledWith(account.userId, account.email, updated.email);
    fireEvent.click(modal.getByText('Resend email'));
    expect(await screen.findByText(/emailed to smith@example.com/)).toBeInTheDocument();
    expect(myHrAccountApi.resendWelcome).toHaveBeenLastCalledWith(account.userId, updated.email, updated.email);
    expect(myHrAccountApi.createEmployeeAccount).toHaveBeenCalledTimes(1);
  });

  it('gives Company Admin only HR and Employee role options', async () => {
    const user = userEvent.setup();
    renderPage('COMPANY_ADMIN');
    const dialog = await openAccountForm(user);
    const roleSelect = within(dialog).getByLabelText(/Role/);

    expect(within(roleSelect).getAllByRole('option').map((option) => option.textContent))
      .toEqual(['Select Role', 'HR', 'Employee']);
    expect(within(roleSelect).queryByRole('option', { name: 'Company Admin' })).not.toBeInTheDocument();
  });

  it('shows a clear US phone number format in the account form', async () => {
    const user = userEvent.setup();
    renderPage('HR');
    const dialog = await openAccountForm(user);
    const phone = within(dialog).getByLabelText(/Phone Number/);

    expect(phone).toHaveAttribute('placeholder', '(555) 123-4567');
    await user.type(phone, '312-555-0100123');
    expect(phone).toHaveValue('(312) 555-0100');
  });

  it('limits pasted phone digits and blocks a short phone number before review', async () => {
    const user = userEvent.setup();
    renderPage('HR');
    const dialog = await openAccountForm(user);
    const phone = within(dialog).getByLabelText(/Phone Number/);
    fireEvent.change(phone, { target: { value: '+1 (312) 555-0100 999' } });
    expect(phone).toHaveValue('(312) 555-0100');
    fireEvent.change(phone, { target: { value: '312555010' } });
    fireEvent.click(within(dialog).getByRole('button', { name: 'Continue' }));
    expect(within(dialog).getByText('Enter exactly 10 digits after the country code')).toBeInTheDocument();
    expect(myHrAccountApi.createEmployeeAccount).not.toHaveBeenCalled();
  });

  it('accepts only letters and spaces in account names', async () => {
    const user = userEvent.setup();
    renderPage('HR');
    const dialog = await openAccountForm(user);

    await user.type(within(dialog).getByLabelText(/First Name/), 'J@ne123 Doe!');
    expect(within(dialog).getByLabelText(/First Name/)).toHaveValue('Jne Doe');
    expect(within(dialog).queryByText('Letters and spaces only')).not.toBeInTheDocument();
  });

  it('accepts five-digit ZIP and six-digit India PIN codes in the account form', async () => {
    const user = userEvent.setup();
    renderPage('HR');
    const dialog = await openAccountForm(user);
    const zipCode = within(dialog).getByLabelText(/ZIP Code/);

    await user.type(zipCode, '78A701234');
    expect(zipCode).toHaveValue('787012');
    await user.clear(zipCode);
    await user.paste('560 001');
    expect(zipCode).toHaveValue('560001');
    expect(within(dialog).queryByText('5 digits')).not.toBeInTheDocument();
  });

  it('suggests state names by abbreviation or prefix and supports mouse and keyboard selection', async () => {
    const user = userEvent.setup();
    renderPage('HR');
    const dialog = await openAccountForm(user);
    const state = within(dialog).getByLabelText(/^State/);
    await user.type(state, 'CA');
    await user.click(within(dialog).getByRole('option', { name: 'California (CA)' }));
    expect(state).toHaveValue('California');
    expect(state).toHaveAttribute('aria-expanded', 'false');
    await user.clear(state);
    await user.type(state, 'tx{ArrowDown}{Enter}');
    expect(state).toHaveValue('Texas');
    await user.clear(state);
    await user.type(state, 'new y');
    expect(within(dialog).getByRole('option', { name: 'New York (NY)' })).toBeInTheDocument();
    await user.keyboard('{Escape}');
    expect(state).toHaveAttribute('aria-expanded', 'false');
    expect(dialog).toBeInTheDocument();
  });

  it('accepts only letters and spaces in city and state', async () => {
    const user = userEvent.setup();
    renderPage('HR');
    const dialog = await openAccountForm(user);

    await user.type(within(dialog).getByLabelText(/^City/), 'Aust!n123');
    await user.type(within(dialog).getByLabelText(/^State/), 'Tex@s12');
    expect(within(dialog).getByLabelText(/^City/)).toHaveValue('Austn');
    expect(within(dialog).getByLabelText(/^State/)).toHaveValue('Texs');
  });

  it('creates HR with the explicitly selected reporting manager', async () => {
    const user = userEvent.setup();
    myHrAccountApi.createHrAccount.mockResolvedValue({ data: { data: {
      loginId: 'LOGIN-010', employeeId: 'EMP-010', role: 'HR', temporaryPassword: 'Temporary9!',
    } } });
    renderPage('COMPANY_ADMIN');
    const dialog = await openAccountForm(user);
    await user.selectOptions(within(dialog).getByLabelText(/Role/), 'HR');
    await fillRequiredProfile(user, dialog);
    const managerSelect = await within(dialog).findByLabelText(/Reporting Manager/);
    expect(managerSelect).toHaveValue('');
    expect(within(managerSelect).getByRole('option', { name: /Sarah Jones.*HR/ })).toBeInTheDocument();
    expect(within(managerSelect).getByRole('option', { name: /TDADMIN.*Company Admin/ })).toBeInTheDocument();
    await user.click(within(dialog).getByRole('button', { name: 'Continue' }));
    expect(await within(dialog).findByText('Reporting Manager is required')).toBeInTheDocument();
    await user.selectOptions(managerSelect, 'hr-sarah');
    await continueAndCreate(user);

    expect(myHrAccountApi.createHrAccount).toHaveBeenCalledWith(expect.objectContaining({
      firstName: 'John', lastName: 'Smith', personalEmail: 'john@example.com',
    }), 'hr-sarah');
    expect(myHrAccountApi.createEmployeeAccount).not.toHaveBeenCalled();
  });

  it('requires an active HR selection before Company Admin creates Employee', async () => {
    const user = userEvent.setup();
    renderPage('COMPANY_ADMIN');
    const dialog = await openAccountForm(user);
    await user.selectOptions(within(dialog).getByLabelText(/Role/), 'EMPLOYEE');
    await fillRequiredProfile(user, dialog);
    await user.click(within(dialog).getByRole('button', { name: 'Continue' }));

    expect(await within(dialog).findByText('Reporting Manager is required')).toBeInTheDocument();
  });

  it('creates Employee with an overseas phone and the selected reporting HR userId', async () => {
    const user = userEvent.setup();
    myHrAccountApi.createEmployeeAccount.mockResolvedValue({ data: { data: {
      loginId: 'TD011', role: 'EMPLOYEE', temporaryPassword: 'Temporary9!',
    } } });
    renderPage('COMPANY_ADMIN');
    const dialog = await openAccountForm(user);
    await user.selectOptions(within(dialog).getByLabelText(/Role/), 'EMPLOYEE');
    await user.selectOptions(within(dialog).getByRole('combobox', { name: 'Country calling code' }), 'IN');
    await fillRequiredProfile(user, dialog, '9876543210123');
    await user.selectOptions(await within(dialog).findByLabelText(/Reporting Manager/), 'hr-sarah');
    await continueAndCreate(user);

    expect(myHrAccountApi.createEmployeeAccount).toHaveBeenCalledWith(
      expect.objectContaining({ phoneNumber: '+919876543210' }), 'hr-sarah');
    expect(myHrAccountApi.createEmployeeAccount.mock.calls[0][0]).not.toHaveProperty('workEmail');
  });

  it('fixes HR account creation to Employee and permits self or another returned HR manager', async () => {
    const user = userEvent.setup();
    myHrAccountApi.createEmployeeAccount.mockResolvedValue({ data: { data: {
      loginId: 'TD011', role: 'EMPLOYEE', temporaryPassword: 'Temporary9!',
    } } });
    renderPage('HR');
    const dialog = await openAccountForm(user);
    const role = within(dialog).getByLabelText(/Role/);
    expect(role).toBeDisabled();
    expect(role).toHaveValue('Employee');
    const managerSelect = await within(dialog).findByLabelText(/Reporting Manager/);
    expect(within(managerSelect).getByRole('option', { name: 'Anil Patel' })).toHaveValue('hr-self');
    expect(within(managerSelect).getByRole('option', { name: 'Sarah Jones · HR' })).toHaveValue('hr-sarah');
    expect(within(managerSelect).queryByRole('option', { name: /TD001/ })).not.toBeInTheDocument();
    expect(within(managerSelect).queryByRole('option', { name: /TD002/ })).not.toBeInTheDocument();
    await fillRequiredProfile(user, dialog);
    await user.selectOptions(managerSelect, 'hr-sarah');
    await continueAndCreate(user);

    expect(myHrAccountApi.createEmployeeAccount).toHaveBeenCalledWith(expect.any(Object), 'hr-sarah');
    expect(myHrAccountApi.createHrAccount).not.toHaveBeenCalled();
  });

  it('does not expose Create Account to Employee', () => {
    renderPage('EMPLOYEE');
    expect(screen.queryByRole('button', { name: 'Create Account' })).not.toBeInTheDocument();
  });

  it('shows field errors for missing, whitespace-only, and invalid values', async () => {
    const user = userEvent.setup();
    renderPage('COMPANY_ADMIN');
    const dialog = await openAccountForm(user);
    await user.selectOptions(within(dialog).getByLabelText(/Role/), 'HR');
    await user.type(within(dialog).getByLabelText(/First Name/), '   ');
    await user.type(within(dialog).getByLabelText(/Personal Email/), 'invalid-email');
    await user.click(within(dialog).getByRole('button', { name: 'Continue' }));

    expect(within(dialog).getByText('First Name is required')).toBeInTheDocument();
    expect(within(dialog).getByText('Last Name is required')).toBeInTheDocument();
    expect(within(dialog).getByText('Enter a valid personal email address')).toBeInTheDocument();
    expect(myHrAccountApi.createHrAccount).not.toHaveBeenCalled();
  });

  it('shows all backend employment types', async () => {
    const user = userEvent.setup();
    renderPage('HR');
    const dialog = await openAccountForm(user);
    const select = within(dialog).getByLabelText(/Employment Type/);
    expect(within(select).getAllByRole('option').map((option) => option.value))
      .toEqual(['', 'FULL_TIME', 'PART_TIME', 'CONTRACT', 'INTERNSHIP']);
  });

  it('says the sign-in details were emailed when delivery succeeded, without any password', async () => {
    const user = userEvent.setup();
    myHrAccountApi.createHrAccount.mockResolvedValue({ data: { data: {
      loginId: 'LOGIN-011', employeeId: 'EMP-011', role: 'HR', email: 'john@example.com', emailDelivered: true,
    } } });
    renderPage('COMPANY_ADMIN');
    const dialog = await openAccountForm(user);
    await user.selectOptions(within(dialog).getByLabelText(/Role/), 'HR');
    await fillRequiredProfile(user, dialog);
    await user.selectOptions(await within(dialog).findByLabelText(/Reporting Manager/), 'company-admin');
    await continueAndCreate(user);

    const success = await screen.findByRole('dialog', { name: 'Account Created Successfully' });
    expect(within(success).getByRole('status')).toHaveTextContent('emailed to john@example.com');
    expect(within(success).queryByRole('alert')).not.toBeInTheDocument();
  });

  it('shows returned IDs without displaying or persisting the temporary password', async () => {
    const user = userEvent.setup();
    myHrAccountApi.createHrAccount.mockResolvedValue({ data: { data: {
      loginId: 'LOGIN-010', employeeId: 'EMP-010', role: 'HR', temporaryPassword: 'Temporary9!',
    } } });
    renderPage('COMPANY_ADMIN');
    const dialog = await openAccountForm(user);
    await user.selectOptions(within(dialog).getByLabelText(/Role/), 'HR');
    await fillRequiredProfile(user, dialog);
    await user.selectOptions(await within(dialog).findByLabelText(/Reporting Manager/), 'hr-sarah');
    await continueAndCreate(user);

    const success = await screen.findByRole('dialog', { name: 'Account Created Successfully' });
    expect(within(success).getByText('User ID').nextElementSibling).toHaveTextContent('LOGIN-010');
    expect(within(success).getByText('Employee ID').nextElementSibling).toHaveTextContent('EMP-010');
    expect(within(success).getByText('Employee ID').nextElementSibling).not.toHaveTextContent('LOGIN-010');
    expect(within(success).getByRole('alert')).toHaveTextContent('welcome email could not be delivered');
    expect(within(success).getByRole('alert')).not.toHaveTextContent('Temporary9!');
    expect(screen.queryByText('Temporary Password')).not.toBeInTheDocument();
    expect(screen.queryByText('Temporary9!')).not.toBeInTheDocument();
    expect(JSON.stringify(localStorage)).not.toContain('Temporary9!');
    expect(sessionStorage.length).toBe(0);
    await user.click(screen.getByRole('button', { name: 'Done' }));
    expect(screen.queryByText('Temporary9!')).not.toBeInTheDocument();
  });
});
