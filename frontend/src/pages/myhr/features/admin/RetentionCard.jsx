import { useState } from 'react';
import { Button, Card, ValidationMessage } from '../../../../components';
import settings from '../../../../api/myHrOrganizationSettingsApi';
import { formatDateOnly } from '../../../../utils/dateFormat';

export default function RetentionCard() {
  const [preview, setPreview] = useState(null);
  const [confirmed, setConfirmed] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');

  const run = async (action) => {
    if (busy) return;
    setBusy(true);
    setError('');
    setNotice('');
    setConfirmed(false);
    try {
      if (action === 'preview') {
        const result = await settings.previewRetention();
        setPreview(result.data.data);
      } else if (action === 'enable') {
        await settings.enableRetention(preview.token);
        setPreview(null);
        setNotice('Daily cleanup enabled. Review the preview again to check for remaining records.');
      } else {
        await settings.pauseRetention();
        setPreview(null);
        setNotice('Daily cleanup paused. Previously deleted records cannot be restored.');
      }
    } catch (failure) {
      setPreview(null);
      setError(failure.response?.data?.message || 'Could not confirm cleanup status. Refresh the preview before trying again.');
    } finally {
      setBusy(false);
    }
  };

  return <Card title="Record retention">
    <div className="organization-settings__retention">
      <p>Timesheets and their attachments are kept for <strong>6 months</strong>. Document requests and other HR files are kept for <strong>1 year</strong>.</p>
      <p>Records age from their last update, files from upload. Files linked to records still in use are kept until those records expire.</p>
      <Button type="button" variant="secondary" disabled={busy} onClick={() => run('preview')}>
        {preview ? 'Refresh preview' : 'Preview cleanup'}
      </Button>
      {busy && <p role="status">Checking retention settings?</p>}
      {error && <ValidationMessage variant="error" message={error} />}
      {notice && <p role="status">{notice}</p>}
      {preview && !busy && <>
        <h3>Daily cleanup is {preview.enabled ? 'enabled' : 'off'}</h3>
        <dl className="organization-settings__details">
          <div><dt>Through {formatDateOnly(preview.timesheetsThrough)}</dt>
            <dd>Timesheets ({preview.timesheets}) ? Attachments ({preview.attachments})</dd></div>
          <div><dt>Through {formatDateOnly(preview.documentsThrough)}</dt>
            <dd>Document requests ({preview.requests}) ? Files ({preview.files})</dd></div>
        </dl>
        {preview.enabled
          ? <Button type="button" variant="secondary" onClick={() => run('pause')}>Pause daily cleanup</Button>
          : <>
            <p>Enabling cleanup permanently deletes the eligible records shown above, including drafts and pending requests. Cleanup then runs daily for this organization. Keep separate copies of records you must retain longer.</p>
            <label><input type="checkbox" checked={confirmed} onChange={(event) => setConfirmed(event.target.checked)} />
              I reviewed these counts and authorize permanent deletion and daily cleanup.</label>
            <Button type="button" variant="secondary" disabled={!confirmed || !preview.token} onClick={() => run('enable')}>
              Delete eligible records and enable daily cleanup
            </Button>
          </>}
      </>}
    </div>
  </Card>;
}
