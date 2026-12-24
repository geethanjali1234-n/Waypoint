import { beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { UiVariantContext } from '../../../context/uiVariant';
import { MemoryRouter } from 'react-router-dom';
import myHrEmployeeApi from '../../../api/myHrEmployeeApi';
import myHrProfileChangeApi from '../../../api/myHrProfileChangeApi';
import timesheetApi from '../../../api/timesheetApi';
import payrollReadinessApi from '../../../api/payrollReadinessApi';
import myHrDocumentRequestApi from '../../../api/myHrDocumentRequestApi';
import { saveMyHrAuthentication } from '../../../auth/myHrSession';
import MyHrNavigation from '../../../pages/myhr/components/MyHrNavigation';
import MyHrRoleLandingPage from '../../../pages/myhr/MyHrRoleLandingPage';

vi.mock('../../../api/myHrAuditApi');
vi.mock('../../../api/myHrEmployeeApi');
vi.mock('../../../api/myHrProfileChangeApi');
vi.mock('../../../api/timesheetApi');
vi.mock('../../../api/payrollReadinessApi');
vi.mock('../../../api/myHrDocumentRequestApi');
vi.mock('../../../pages/myhr/MyHrShell', () => ({
  default: ({ children }) => <div data-testid="shell">{children}</div>,
}));

function renderDashboard(role, loginId = 'TD001', activeVariant = 'v1') {
  saveMyHrAuthentication('signed-jwt', { loginId, role });
  return render(<UiVariantContext.Provider value={{ activeVariant }}><MemoryRouter><MyHrNavigation role={role} /><MyHrRoleLandingPage role={role} /></MemoryRouter></UiVariantContext.Provider>);
}

function hero() {
  return document.querySelector('.workspace-dashboard > .wp-page-header, .employee-today > .wp-page-header');
}

describe('MyHrRoleLandingPage hero', () => {
  beforeEach(() => {
    localStorage.clear();
    vi.resetAllMocks();
    myHrDocumentRequestApi.listOfferLetterApprovals.mockResolvedValue({ data: { data: { pending: 0 } } });
    myHrEmployeeApi.list.mockResolvedValue({ data: { data: [] } });
    myHrProfileChangeApi.listForAdmin.mockResolvedValue({ data: { data: [] } });
    myHrProfileChangeApi.listMine.mockResolvedValue({ data: { data: [] } });
    myHrDocumentRequestApi.list.mockResolvedValue({ data: { data: { items: [] } } });
    timesheetApi.list.mockResolvedValue({ data: { data: [] } });
    payrollReadinessApi.getReadiness.mockResolvedValue({ data: { data: { summary: { totalEmployees: 0, readyForPayroll: 0, awaitingApproval: 0 } } } });
  });

  it('greets the Company Admin with its authenticated organization name', async () => {
    myHrEmployeeApi.getMine.mockResolvedValue({ data: { data: {
      organizationId: 'org-1', organizationName: 'SNR Tech', loginId: 'SNRTECH-ADMIN',
    } } });
    renderDashboard('COMPANY_ADMIN', 'TDADMIN');

    expect(within(hero()).getByRole('heading', { name: 'Welcome' })).toBeInTheDocument();
    expect(await within(hero()).findByRole('heading', { name: 'Welcome, SNR Tech' })).toBeInTheDocument();
    expect(await screen.findByRole('link', { name: 'Documents awaiting approval' })).toHaveAttribute('href', '/myhr/admin/offer-letter-approvals?status=PENDING_APPROVAL');
  });

  it('keeps the same professional actions when a legacy visual variant is selected', () => {
    renderDashboard('COMPANY_ADMIN', 'TDADMIN', 'v2');
    expect(screen.getByRole('heading', { name: 'Needs you today' })).toBeInTheDocument();
    expect(document.querySelectorAll('.myhr-role-landing__actions .wp-action-card')).toHaveLength(0);
    expect(screen.queryByText('WAYPOINT / MISSION CONTROL')).not.toBeInTheDocument();
  });

  it('retains the approval history action without duplicate navigation tiles', async () => {
    renderDashboard('COMPANY_ADMIN', 'TDADMIN', 'v3');
    const actions = () => Array.from(document.querySelectorAll('.myhr-role-landing__actions .wp-action-card')).map((node) => node.textContent);
    expect(actions()).toHaveLength(0);
    expect(screen.getByRole('link', { name: 'Document Approvals' })).toHaveAttribute('href', '/myhr/admin/offer-letter-approvals');
    expect(await screen.findByRole('link', { name: 'Review documents' })).toHaveAttribute('href', '/myhr/admin/offer-letter-approvals?status=PENDING_APPROVAL');
    expect(myHrDocumentRequestApi.listOfferLetterApprovals).toHaveBeenCalledOnce();
    expect(screen.queryByRole('button', { name: /Mix it up/ })).not.toBeInTheDocument();
    expect(screen.queryByText(/PORTALS/)).not.toBeInTheDocument();
  });

  it('uses the safe Admin greeting when the authenticated profile has no organization name', async () => {
    myHrEmployeeApi.getMine.mockResolvedValue({ data: { data: { loginId: 'TDADMIN' } } });
    renderDashboard('COMPANY_ADMIN', 'TDADMIN');

    expect(within(hero()).getByRole('heading', { name: 'Welcome' })).toBeInTheDocument();
    expect(await within(hero()).findByRole('heading', { name: 'Welcome, Company Admin' })).toBeInTheDocument();
    expect(await screen.findByRole('link', { name: 'Documents awaiting approval' })).toHaveAttribute('href', '/myhr/admin/offer-letter-approvals?status=PENDING_APPROVAL');
    expect(hero().querySelector('.myhr-role-landing__identity')).toBeNull();
    expect(screen.getByRole('heading', { name: 'Needs you today' })).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: 'Company Admin Dashboard' })).not.toBeInTheDocument();
    expect(myHrEmployeeApi.getMine).toHaveBeenCalledOnce();
  });

  it('uses a safe Company Admin fallback when organization data is missing', async () => {
    myHrEmployeeApi.getMine.mockResolvedValue({ data: { data: {
      organizationId: 'org-1', organizationName: '   ', loginId: 'TDADMIN',
    } } });
    renderDashboard('COMPANY_ADMIN', 'TDADMIN');

    expect(await within(hero()).findByRole('heading', { name: 'Welcome, Company Admin' })).toBeInTheDocument();
    expect(within(hero()).queryByText('TDADMIN')).not.toBeInTheDocument();
  });

  it('does not render organization data outside the authenticated profile response', async () => {
    myHrEmployeeApi.getMine.mockRejectedValue({ response: { status: 404 } });
    renderDashboard('COMPANY_ADMIN', 'TDADMIN');

    expect(await within(hero()).findByRole('heading', { name: 'Welcome, Company Admin' })).toBeInTheDocument();
    expect(within(hero()).queryByText(/SNR Tech|Tardus/i)).not.toBeInTheDocument();
  });

  it.each([
    ['HR', 'John', 'Needs you today'],
    ['EMPLOYEE', 'Lilly', 'Your timesheet this week'],
  ])('never flashes the login ID before the canonical %s first name resolves', async (role, firstName, actionsHeading) => {
    let resolveGetMine;
    myHrEmployeeApi.getMine.mockReturnValue(new Promise((resolve) => { resolveGetMine = resolve; }));
    renderDashboard(role);

    // While the own-profile request is still pending, the hero must show
    // neither the login ID nor a name - just the static "Welcome" greeting.
    expect(within(hero()).getByRole('heading', { name: 'Welcome' })).toBeInTheDocument();
    expect(within(hero()).queryByText('TD001')).not.toBeInTheDocument();

    resolveGetMine({ data: { data: { firstName: `  ${firstName}  ` } } });

    expect(await within(hero()).findByRole('heading', { name: `Welcome, ${firstName}` })).toBeInTheDocument();
    expect(within(hero()).queryByRole('heading', { name: 'Welcome, TD001' })).not.toBeInTheDocument();
    if (role === 'HR') {
      expect(await screen.findByRole('link', { name: 'Timesheets awaiting review' })).toHaveAttribute('href', '/myhr/hr/timesheets?view=team&subtab=actions&status=SUBMITTED');
    } else {
      expect(within(hero()).getByText(/Your week/)).toBeInTheDocument();
    }
    expect(hero().querySelector('.myhr-role-landing__identity')).toBeNull();
    expect(screen.getByRole(role === 'EMPLOYEE' ? 'region' : 'heading', { name: actionsHeading })).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: `${role === 'HR' ? 'HR' : 'Employee'} Dashboard` })).not.toBeInTheDocument();
  });

  it('falls back to the login ID once own-profile loading fails, and keeps actions usable', async () => {
    myHrEmployeeApi.getMine.mockRejectedValue(new Error('profile unavailable'));
    renderDashboard('HR');

    expect(within(hero()).getByRole('heading', { name: 'Welcome' })).toBeInTheDocument();
    await waitFor(() => expect(myHrEmployeeApi.getMine).toHaveBeenCalledOnce());
    expect(await within(hero()).findByRole('heading', { name: 'Welcome, TD001' })).toBeInTheDocument();
    expect(within(hero()).queryByText(/undefined|null/i)).not.toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Employee Management' })).toHaveAttribute('href', '/myhr/hr/employees');
  });

  it('falls back to the login ID when the profile has no usable first name', async () => {
    myHrEmployeeApi.getMine.mockResolvedValue({ data: { data: { firstName: '   ' } } });
    renderDashboard('EMPLOYEE');

    expect(await within(hero()).findByRole('heading', { name: 'Welcome, TD001' })).toBeInTheDocument();
  });

  it('refreshes the Admin approval count once without duplicating it in the action queues', async () => {
    myHrDocumentRequestApi.listOfferLetterApprovals
      .mockResolvedValueOnce({ data: { data: { pending: 2 } } })
      .mockResolvedValueOnce({ data: { data: { pending: 1 } } });
    renderDashboard('COMPANY_ADMIN', 'TDADMIN');
    const approvalQueue = () => screen.getByRole('link', { name: 'Documents awaiting approval' }).closest('li');
    await waitFor(() => expect(within(approvalQueue()).getByText('2')).toBeInTheDocument());
    expect(screen.getAllByText('Documents awaiting approval')).toHaveLength(1);
    expect(myHrDocumentRequestApi.listOfferLetterApprovals).toHaveBeenCalledOnce();
    fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
    await waitFor(() => expect(within(approvalQueue()).getByText('1')).toBeInTheDocument());
    expect(myHrDocumentRequestApi.listOfferLetterApprovals).toHaveBeenCalledTimes(2);
    expect(within(approvalQueue()).getByRole('link', { name: 'Review documents' })).toHaveAttribute('href', '/myhr/admin/offer-letter-approvals?status=PENDING_APPROVAL');
  });
});
