import { useEffect, useState } from 'react';
import { Button, Card, ValidationMessage } from '../../../../components';
import api from '../../../../api/myHrOrganizationAccessApi';
import EmployeeAccessPicker from './EmployeeAccessPicker';

const permissions = {
  DIRECTORY_VIEW: 'View employee directory',
  DOCUMENT_VIEW: 'View released employee documents',
  DOCUMENT_DOWNLOAD: 'Use document download action',
  TIMESHEET_VIEW: 'View submitted timesheets',
  TIMESHEET_REVIEW: 'Approve and reject submitted timesheets',
  PAYROLL_READINESS_VIEW: 'View payroll readiness',
  PAYROLL_READINESS_SEND_REMINDERS: 'Send payroll readiness reminders',
};
const scopes = { ASSIGNED: 'Assigned employees', SELECTED: 'Selected employees', ORGANIZATION: 'Entire organization' };

export default function AccessSettingsCard({ employeeId }) {
  const [record, setRecord] = useState(null);
  const [grants, setGrants] = useState({});
  const [employees, setEmployees] = useState({});
  const [notice, setNotice] = useState(null);
  const [saving, setSaving] = useState(false);
  const [reload, setReload] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    api.get(employeeId, controller.signal).then(({ data }) => {
      setRecord(data.data);
      setGrants(data.data.grants);
      setEmployees(data.data.selectedEmployees || {});
    }).catch((failure) => {
      if (!controller.signal.aborted) setNotice({ type: 'error',
        message: failure.response?.data?.message || 'Could not load delegated access.' });
    });
    return () => controller.abort();
  }, [employeeId, reload]);

  function editGrants(update) {
    setNotice((current) => current?.type === 'success' ? null : current);
    setGrants(update);
  }

  function change(permission, scope) {
    editGrants((current) => {
      const updated = { ...current };
      if (scope) updated[permission] = { scope, employeeIds: [] };
      else delete updated[permission];
      return updated;
    });
  }

  function changeEmployeeSelection(permission, update) {
    editGrants((current) => ({
      ...current, [permission]: { scope: 'SELECTED', employeeIds: update(current[permission].employeeIds) },
    }));
  }

  async function save(event) {
    event.preventDefault();
    setNotice(null);
    setSaving(true);
    try {
      const { data } = await api.save(employeeId, { version: record.version, grants });
      if (data?.success === false || !data?.data) {
        setNotice({ type: 'error', message: data?.message || 'Could not save organization access.' });
        return;
      }
      setRecord(data.data);
      setGrants(data.data.grants);
      setEmployees(data.data.selectedEmployees || {});
      setNotice({ type: 'success', message: 'Organization access saved.' });
    } catch (failure) {
      setNotice({ type: 'error', message: failure.response?.data?.message || 'Could not save delegated access.' });
    } finally {
      setSaving(false);
    }
  }

  function reloadSavedAccess() {
    setRecord(null);
    setNotice(null);
    setReload((value) => value + 1);
  }

  return <Card title="Organization access">
    <p>Grant access to work records separately from the employee's primary role.</p>
    {!record && notice?.type === 'error' && <>
      <ValidationMessage variant="error" message={notice.message} />
      <Button variant="secondary" onClick={reloadSavedAccess}>Reload saved access</Button>
    </>}
    {!record && !notice && <p role="status">Loading organization access...</p>}
    {record && <form onSubmit={save} className="access-settings">
      <fieldset disabled={saving} className="access-settings__fieldset">
        <legend>Additional permissions</legend>
        {Object.entries(permissions).map(([permission, label]) => <div key={permission} className="access-settings__permission">
          <label className="access-settings__scope"><span>{label}</span><select value={grants[permission]?.scope || ''}
            onChange={(event) => change(permission, event.target.value)}>
            <option value="">No additional access</option>
            {Object.entries(scopes).map(([key, title]) => <option key={key} value={key}>{title}</option>)}
          </select></label>
          {grants[permission]?.scope === 'SELECTED' && <EmployeeAccessPicker
            accountId={employeeId} label={label} selected={grants[permission].employeeIds} employees={employees}
            onSelect={(employee) => {
              setEmployees((current) => ({ ...current, [employee.id]: employee }));
              changeEmployeeSelection(permission, (ids) => [...new Set([...ids, employee.id])]);
            }}
            onRemove={(id) => changeEmployeeSelection(permission, (ids) => ids.filter((value) => value !== id))} />}
        </div>)}
        <div className="delegated-access__toolbar">
          <Button type="button" variant="secondary" onClick={() => editGrants((current) => ({
            ...current, DIRECTORY_VIEW: { scope: 'ORGANIZATION', employeeIds: [] },
            DOCUMENT_VIEW: { scope: 'ORGANIZATION', employeeIds: [] },
            TIMESHEET_VIEW: { scope: 'ORGANIZATION', employeeIds: [] },
          }))}>Use organization-wide view preset</Button>
          <Button type="button" variant="secondary" onClick={() => editGrants({})}>Clear grants</Button>
          <Button type="submit" loading={saving}
            disabled={Object.values(grants).some((grant) => grant.scope === 'SELECTED' && !grant.employeeIds.length)}>
            {saving ? 'Saving access…' : 'Save access'}
          </Button>
        </div>
      </fieldset>
      <div role="status" className={notice?.type === 'success' ? 'access-settings__saved' : undefined}>
        {notice?.type === 'success' && notice.message}
      </div>
      {notice?.type === 'error' && <>
        <ValidationMessage variant="error" message={notice.message} />
        <Button variant="secondary" onClick={reloadSavedAccess}>Reload saved access</Button>
      </>}
    </form>}
  </Card>;
}
