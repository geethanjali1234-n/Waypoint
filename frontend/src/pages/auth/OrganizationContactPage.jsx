import { Link } from 'react-router-dom';
import { PageHeader } from '../../components';
import AuthLayout from './components/AuthLayout';
import AuthSidePanel from './components/AuthSidePanel';

const email = 'waypointmyhr@gmail.com';

export default function OrganizationContactPage() {
  return (
    <AuthLayout sidePanel={
      <AuthSidePanel workspaceLabel="MY HR" heading="Get started with Waypoint."
        description="Our team will help set up your organization and its first administrator." showLogo />
    }>
      <PageHeader title="Contact Waypoint"
        subtitle="A Waypoint administrator creates your organization account. Email us your organization name and a contact person to get started." />
      <p><a href={`mailto:${email}?subject=Organization%20account%20request`}>{email}</a></p>
      <p>Already have an account? <Link to="/myhr/login">Sign in</Link></p>
    </AuthLayout>
  );
}
