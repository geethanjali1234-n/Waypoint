import { beforeEach, describe, expect, it } from 'vitest';
import { render, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { ThemeProvider } from '../../../context/ThemeContext';
import MyHrNavigation from '../../../pages/myhr/components/MyHrNavigation';
import MyHrMobileDrawer from '../../../pages/myhr/components/MyHrMobileDrawer';
import { ROLE_LINKS, myHrBasePath } from '../../../pages/myhr/components/myHrNavigationLinks';

// The desktop sidebar and the phone drawer group links differently, but must offer the same
// destinations. Each case is an access combination MyHrShell can pass to both menus.
const CASES = [
  { role: 'COMPANY_ADMIN' },
  { role: 'HR' },
  { role: 'HR', delegatedAccess: true },
  { role: 'EMPLOYEE' },
  { role: 'EMPLOYEE', payrollReadinessAccess: true },
  { role: 'EMPLOYEE', delegatedAccess: true },
  { role: 'EMPLOYEE', delegatedAccess: true, payrollReadinessAccess: true },
];

beforeEach(() => localStorage.clear());

function hrefs(element) {
  return within(element).getAllByRole('link').map((link) => link.getAttribute('href'));
}

function sidebarDestinations(access) {
  const view = render(<MemoryRouter initialEntries={[`${myHrBasePath(access.role)}/dashboard`]}>
    <MyHrNavigation {...access} />
  </MemoryRouter>);
  const destinations = hrefs(within(view.container).getByRole('navigation', { name: 'Dashboard tools' }));
  view.unmount();
  return destinations;
}

function drawerDestinations(access) {
  const view = render(<ThemeProvider><MemoryRouter initialEntries={[`${myHrBasePath(access.role)}/dashboard`]}>
    <MyHrMobileDrawer {...access} title="WayPoint HR" workspaceLabel="Workspace" onClose={() => {}} />
  </MemoryRouter></ThemeProvider>);
  const destinations = hrefs(within(view.container).getByRole('navigation', { name: 'Workspace navigation' }));
  view.unmount();
  return destinations;
}

const sorted = (values) => [...values].sort();

describe('My HR navigation consistency between desktop and phone', () => {
  it.each(CASES)('offers the same destinations in the phone drawer as in the desktop sidebar: %o', (access) => {
    expect(sorted(drawerDestinations(access))).toEqual(sorted(sidebarDestinations(access)));
  });

  it.each(Object.keys(ROLE_LINKS))('shows every %s link in both menus', (role) => {
    const access = { role, delegatedAccess: role !== 'COMPANY_ADMIN', payrollReadinessAccess: true };
    const expected = ROLE_LINKS[role].map(([key]) => `${myHrBasePath(role)}/${key}`);
    expect(sidebarDestinations(access)).toEqual(expect.arrayContaining(expected));
    expect(drawerDestinations(access)).toEqual(expect.arrayContaining(expected));
  });

  it.each([['COMPANY_ADMIN', '/myhr/admin/knowledge-base'], ['HR', '/myhr/hr/knowledge-base']])(
    'shows Knowledge Base in the %s phone drawer', (role, href) => {
      expect(drawerDestinations({ role })).toContain(href);
    });

  it('keeps Knowledge Base out of every employee phone drawer', () => {
    CASES.filter(({ role }) => role === 'EMPLOYEE').forEach((access) => {
      expect(drawerDestinations(access).some((href) => href.endsWith('/knowledge-base'))).toBe(false);
    });
  });
});
