import { beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import OrganizationRegistrationPage from '../../../pages/auth/OrganizationRegistrationPage';
import authApi from '../../../api/authApi';

vi.mock('../../../api/authApi');
const navigate = vi.fn();
vi.mock('react-router-dom', async (importOriginal) => ({
  ...(await importOriginal()), useNavigate: () => navigate,
}));

describe('OrganizationRegistrationPage', () => {
  beforeEach(() => vi.clearAllMocks());

  it('keeps company and Admin emails separate, verifies OTP, and redirects to existing My HR login', async () => {
    authApi.startOrganizationRegistration.mockResolvedValue({ data: { data: {
      registrationId: 'registration-1', adminEmail: 'admin@acme.example', expiresAt: '2026-09-23T12:30:00',
    } } });
    authApi.completeOrganizationRegistration.mockResolvedValue({ data: { data: {
      organizationId: 'org-1', organizationCode: 'ACME-123456', adminLoginId: 'ACMEADMIN',
    } } });
    const user = userEvent.setup();
    render(<MemoryRouter><OrganizationRegistrationPage /></MemoryRouter>);

    await fillRequiredForm(user);
    await user.click(screen.getByRole('button', { name: 'Send verification code' }));

    expect(await screen.findByRole('heading', { name: 'Verify Admin email' })).toBeInTheDocument();
    expect(authApi.startOrganizationRegistration).toHaveBeenCalledWith(expect.objectContaining({
      organizationEmail: 'contact@acme.example', adminEmail: 'admin@acme.example',
      industry: 'Healthcare', einNumber: '12-3456789', eVerifyNumber: '1533740', payrollPeriod: 'MONTHLY',
      phoneNumber: '+442079460958', adminName: 'Jane Admin', adminPhoneNumber: '+919876543210', description: '',
    }));
    const submitted = authApi.startOrganizationRegistration.mock.calls[0][0];
    expect(submitted).not.toHaveProperty('adminLoginId');
    expect(submitted).not.toHaveProperty('password');
    expect(submitted).not.toHaveProperty('confirmPassword');
    expect(screen.queryByLabelText(/Admin login ID/)).not.toBeInTheDocument();
    expect(screen.queryByLabelText(/^Password/)).not.toBeInTheDocument();
    expect(screen.queryByText('123456')).not.toBeInTheDocument();

    await user.type(screen.getByLabelText(/Verification code/), '123456');
    await user.click(screen.getByRole('button', { name: 'Verify and create account' }));

    expect(authApi.completeOrganizationRegistration).toHaveBeenCalledWith({
      registrationId: 'registration-1', otp: '123456',
    });
    expect(navigate).toHaveBeenCalledWith('/waypoint-admin/organizations', { replace: true });
  });

  it('validates required fields before calling the backend', async () => {
    const user = userEvent.setup();
    render(<MemoryRouter><OrganizationRegistrationPage /></MemoryRouter>);
    await user.click(screen.getByRole('button', { name: 'Send verification code' }));
    expect(await screen.findByText('Organization name is required')).toBeInTheDocument();
    expect(screen.getByText('Industry is required')).toBeInTheDocument();
    expect(screen.getByText('EIN must be 9 digits, e.g. 12-3456789')).toBeInTheDocument();
    expect(screen.getByText('Payroll period is required')).toBeInTheDocument();
    expect(screen.getByText('Admin name is required')).toBeInTheDocument();
    expect(screen.getByText('Admin contact number is required')).toBeInTheDocument();
    expect(screen.getByText('E-Verify number is required')).toBeInTheDocument();
    expect(authApi.startOrganizationRegistration).not.toHaveBeenCalled();
  });

  it('limits the EIN to nine digits and formats it as the user types', async () => {
    const user = userEvent.setup();
    render(<MemoryRouter><OrganizationRegistrationPage /></MemoryRouter>);

    const ein = screen.getByRole('textbox', { name: 'EIN number' });
    await user.type(ein, '12ab345678999');

    expect(ein).toHaveValue('12-3456789');
  });

  it('limits the E-Verify number to seven digits and removes non-numeric characters', async () => {
    const user = userEvent.setup();
    render(<MemoryRouter><OrganizationRegistrationPage /></MemoryRouter>);

    const eVerify = screen.getByRole('textbox', { name: 'E-Verify number' });
    await user.type(eVerify, '12ab3456789');

    expect(eVerify).toHaveValue('1234567');
  });

  it('sends an optional PNG logo with the registration', async () => {
    authApi.startOrganizationRegistration.mockResolvedValue({ data: { data: {
      registrationId: 'registration-1', adminEmail: 'admin@acme.example',
    } } });
    const user = userEvent.setup();
    render(<MemoryRouter><OrganizationRegistrationPage /></MemoryRouter>);
    const logo = new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], 'logo.png', { type: 'image/png' });
    await user.upload(screen.getByLabelText(/Organization logo/), logo);
    await fillRequiredForm(user);
    await user.click(screen.getByRole('button', { name: 'Send verification code' }));

    await screen.findByRole('heading', { name: 'Verify Admin email' });
    const [, sentLogo] = authApi.startOrganizationRegistration.mock.calls[0];
    expect(sentLogo).toBe(logo);
  });

  it('rejects a logo that is not PNG or JPEG without sending it', async () => {
    const user = userEvent.setup({ applyAccept: false });
    render(<MemoryRouter><OrganizationRegistrationPage /></MemoryRouter>);
    const gif = new File(['GIF89a'], 'logo.gif', { type: 'image/gif' });
    await user.upload(screen.getByLabelText(/Organization logo/), gif);

    expect(await screen.findByText('Use a PNG or JPEG logo no larger than 2 MB.')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Remove photo' })).not.toBeInTheDocument();
  });

  it('resends through the bounded registration endpoint', async () => {
    authApi.startOrganizationRegistration.mockResolvedValue({ data: { data: {
      registrationId: 'registration-1', adminEmail: 'admin@acme.example',
    } } });
    authApi.resendOrganizationRegistrationOtp.mockResolvedValue({ data: { data: {} } });
    const user = userEvent.setup();
    render(<MemoryRouter><OrganizationRegistrationPage /></MemoryRouter>);
    await fillRequiredForm(user);
    await user.click(screen.getByRole('button', { name: 'Send verification code' }));
    await user.click(await screen.findByRole('button', { name: 'Resend code' }));
    expect(authApi.resendOrganizationRegistrationOtp).toHaveBeenCalledWith('registration-1');
  });
});

async function fillRequiredForm(user) {
  const set = (label, value) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
  set(/Organization name/, 'Acme Health');
  set(/Company contact email/, 'contact@acme.example');
  await user.selectOptions(screen.getByRole('combobox', { name: 'Company calling code' }), 'GB');
  set(/Company phone/, '02079460958');
  set(/Street address/, '100 Main St');
  set(/^City/, 'Chicago');
  set(/^State/, 'Illinois');
  set(/ZIP code/, '60601');
  await user.selectOptions(screen.getByLabelText(/Company size/), 'MEDIUM');
  set(/^Industry/, 'Healthcare');
  set(/EIN number/, '12-3456789');
  set(/E-Verify number/, '1533740');
  await user.selectOptions(screen.getByLabelText(/Payroll period/), 'MONTHLY');
  set(/Admin name/, 'Jane Admin');
  set(/Admin login email/, 'admin@acme.example');
  await user.selectOptions(screen.getByRole('combobox', { name: 'Admin calling code' }), 'IN');
  set(/Admin contact number/, '9876543210');
}
