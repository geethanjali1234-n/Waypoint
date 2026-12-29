import { useEffect, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import MyHrShell from '../../MyHrShell';
import attendanceApi from '../../../../api/attendanceApi';
import './attendance.css';
import './attendanceFix.css';

export default function AttendanceInsightPage() {
  const { vendor = '' } = useParams(); const name = decodeURIComponent(vendor);
  const [campus, setCampus] = useState(''); const [events, setEvents] = useState([]); const [error, setError] = useState('');
  const [range] = useState({ startDate: new Date().toISOString().slice(0, 10), endDate: new Date().toISOString().slice(0, 10) });
  useEffect(() => { attendanceApi.insightEvents({ ...range, vendor: name, campus }).then((page) => setEvents(page?.items || [])).catch((e) => setError(e?.response?.data?.message || 'Unable to load attendance insights.')); }, [name, campus, range]);
  const campuses = [...new Set(events.map((x) => x.campusName))];
  return <MyHrShell fullWidth><main className="attendance-page"><Link className="attendance-back-link" to="/myhr/employee/attendance">← Back to office attendance</Link><div className="attendance-page__heading"><div><div className="attendance-page__eyebrow">VENDOR INSIGHTS / {name.toUpperCase()}</div><h1>{name} attendance</h1><p>Read-only attendance insights for your authorized scope.</p></div></div><section className="attendance-panel"><div className="attendance-panel__heading"><h2>{name}</h2><select value={campus} onChange={(e) => setCampus(e.target.value)} aria-label="Filter by campus"><option value="">All permitted campuses</option>{campuses.map((x) => <option key={x}>{x}</option>)}</select></div>{error && <p role="alert">{error}</p>}{events.length === 0 ? <p>No attendance records for the permitted scope.</p> : <div className="attendance-table-wrap"><table className="attendance-table"><thead><tr><th>Employee</th><th>Campus</th><th>Tap-in</th><th>Tap-out</th><th>Duration</th><th>Status</th></tr></thead><tbody>{events.map((x) => <tr key={x.id}><td>{x.employeeId || x.employeeUserId}</td><td>{x.campusName}</td><td>{x.tapInAt ? new Date(x.tapInAt).toLocaleString() : '—'}</td><td>{x.tapOutAt ? new Date(x.tapOutAt).toLocaleString() : '—'}</td><td>{x.durationMinutes == null ? '—' : `${x.durationMinutes} min`}</td><td>{x.status}</td></tr>)}</tbody></table></div>}</section></main></MyHrShell>;
}
