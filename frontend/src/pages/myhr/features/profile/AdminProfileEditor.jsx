import { useState } from 'react';
import { Button, Card, EmailInput, TextInput, ValidationMessage } from '../../../../components';
import settingsApi from '../../../../api/myHrOrganizationSettingsApi';
import { getMyHrSession, saveMyHrSession } from '../../../../auth/myHrSession';

export default function AdminProfileEditor({ profile, onCancel, onSaved }) {
  const [values, setValues] = useState({
    adminName: profile.organizationAdminName || profile.name || '',
    organizationName: profile.organizationName || '',
    organizationCode: profile.organizationCode || '',
    organizationEmail: profile.organizationEmail || '',
  });
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');

  const field = (name) => ({
    name, required: true, value: values[name],
    onChange: (event) => setValues({ ...values, [name]: event.target.value }),
  });

  const submit = async (event) => {
    event.preventDefault();
    if (saving) return;
    const organizationCode = values.organizationCode.trim().toUpperCase();
    if (!/^[A-Z0-9][A-Z0-9_-]{0,39}$/.test(organizationCode)) {
      return setError('Start the code with a letter or number. You can also use underscores and hyphens.');
    }
    if (!values.adminName.trim() || !values.organizationName.trim()) {
      return setError('Enter both the admin name and organization name.');
    }
    setSaving(true);
    setError('');
    try {
      const { data } = await settingsApi.updateProfile({
        adminName: values.adminName.trim(), organizationName: values.organizationName.trim(),
        organizationEmail: values.organizationEmail.trim(), organizationCode,
      });
      const saved = data.data;
      const changes = {
        organizationAdminName: saved.adminName, organizationName: saved.organizationName,
        organizationCode: saved.organizationCode, organizationEmail: saved.organizationEmail,
      };
      const session = getMyHrSession();
      if (session && session.userId === profile.userId) saveMyHrSession({ ...session, ...changes });
      onSaved(changes);
    } catch (failure) {
      setError(failure.response?.data?.message || 'Could not save your changes. Please try again.');
      setSaving(false);
    }
  };

  return <Card title="Edit profile">
    <form className="myhr-profile__editor" onSubmit={submit}>
      <div className="myhr-profile__fields">
        <TextInput label="Admin Name" {...field('adminName')} maxLength={160} />
        <EmailInput label="Organization Email" {...field('organizationEmail')} />
        <TextInput label="Organization Name" {...field('organizationName')} maxLength={200} />
        <TextInput label="Organization Code" {...field('organizationCode')} maxLength={40} />
      </div>
      <p>Organization changes apply company-wide. The code affects future employee IDs only.</p>
      {error && <ValidationMessage variant="error" message={error} />}
      <div className="myhr-profile__signature-actions">
        <Button type="button" variant="secondary" disabled={saving} onClick={onCancel}>Cancel</Button>
        <Button type="submit" variant="primary" disabled={saving} loading={saving}>Save changes</Button>
      </div>
    </form>
  </Card>;
}
