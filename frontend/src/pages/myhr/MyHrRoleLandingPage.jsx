import { useEffect, useState } from 'react';
import myHrEmployeeApi from '../../api/myHrEmployeeApi';
import { getMyHrSession } from '../../auth/myHrSession';
import MyHrShell from './MyHrShell';
import WorkspaceDashboard from './components/WorkspaceDashboard';
import EmployeeTodayPanel from './components/EmployeeTodayPanel';
import attendanceApi from '../../api/attendanceApi';

const ROLE_PATHS = { COMPANY_ADMIN: '/myhr/admin', HR: '/myhr/hr', EMPLOYEE: '/myhr/employee' };

export default function MyHrRoleLandingPage({ role }) {
  const session = getMyHrSession();
  const basePath = ROLE_PATHS[role];
  const loginId = session?.loginId || 'there';
  const [welcomeName, setWelcomeName] = useState(null);
  const [attendanceAssignments, setAttendanceAssignments] = useState([]);

  useEffect(() => {
    let active = true;
    Promise.resolve().then(() => myHrEmployeeApi.getMine()).then((response) => {
      if (!active) return;
      const profile = response.data?.data;
      setWelcomeName(role === 'COMPANY_ADMIN' ? profile?.organizationName?.trim() || 'Company Admin' : profile?.firstName?.trim() || loginId);
    }).catch(() => active && setWelcomeName(role === 'COMPANY_ADMIN' ? 'Company Admin' : loginId));
    return () => { active = false; };
  }, [loginId, role]);

  useEffect(() => {
    if (role !== 'EMPLOYEE') return undefined;
    let active = true;
    attendanceApi.myAssignments()
      .then((assignments) => { if (active) setAttendanceAssignments(Array.isArray(assignments) ? assignments : []); })
      .catch(() => { if (active) setAttendanceAssignments([]); });
    return () => { active = false; };
  }, [role]);

  return <MyHrShell>
    {role === 'EMPLOYEE'
      ? <EmployeeTodayPanel name={welcomeName} basePath={basePath} attendanceAssignments={attendanceAssignments} />
      : <WorkspaceDashboard role={role} name={welcomeName} basePath={basePath} />}
  </MyHrShell>;
}
