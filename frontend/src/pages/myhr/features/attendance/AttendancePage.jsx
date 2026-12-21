import { useMemo, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import MyHrShell from '../../MyHrShell';
import './attendance.css';
import './attendanceFix.css';
import AttendanceDateRangePicker from './AttendanceDateRangePicker';
import AttendanceLivePage from './AttendanceLivePage';

const EVENTS = [
  { name: 'Aisha Rahman', id: 'WP-1042', campus: 'Austin · North', vendor: 'TCS', status: 'In office', in: '08:42 AM', out: '—', duration: '7h 18m', source: 'Face match' },
  { name: 'Marcus Lee', id: 'WP-0998', campus: 'Austin · North', vendor: 'Wipro', status: 'In office', in: '09:07 AM', out: '—', duration: '6h 53m', source: 'Face match' },
  { name: 'Priya Nair', id: 'WP-1120', campus: 'Dallas · Central', vendor: 'Infosys', status: 'Completed', in: '08:31 AM', out: '05:16 PM', duration: '8h 45m', source: 'Face match' },
  { name: 'Daniel Brooks', id: 'WP-0874', campus: 'Dallas · Central', vendor: 'Cognizant', status: 'Needs tap-out', in: '08:56 AM', out: '—', duration: '9h 02m', source: 'Manual review' },
  { name: 'Sofia Martinez', id: 'WP-1184', campus: 'Austin · North', vendor: 'TCS', status: 'Completed', in: '09:14 AM', out: '05:44 PM', duration: '8h 30m', source: 'Face match' },
];

const vendors = ['All vendors', 'TCS', 'Wipro', 'Cognizant', 'Infosys'];

export default function AttendancePage({ role }) {
  return <AttendanceLivePage role={role} />;
}

/* eslint-disable no-unused-vars */
function LegacyAttendancePage({ role }) {
  const [searchParams] = useSearchParams();
  const reportView = searchParams.get('view') === 'report';
  const [vendor, setVendor] = useState('All vendors');
  const [date, setDate] = useState('Today · Dec 7, 2026');
  const [selectedDate, setSelectedDate] = useState('2026-12-07');
  const [showConsole, setShowConsole] = useState(false);
  const [manualEntry, setManualEntry] = useState(null);
  const filtered = useMemo(() => vendor === 'All vendors' ? EVENTS : EVENTS.filter((event) => event.vendor === vendor), [vendor]);

  return <MyHrShell fullWidth>
    <main className="attendance-page"><AttendanceDateRangePicker />
      <div className="attendance-page__eyebrow">WORKFORCE / ATTENDANCE</div>
      <div className="attendance-page__heading">
        <div><h1>Office attendance</h1><p>Face-verified tap-ins, tap-outs, and time in office across every campus.</p></div>
        <div className="attendance-page__actions"><select value={date} onChange={(event) => setDate(event.target.value)} aria-label="Attendance period"><option>Today · Dec 7, 2026</option><option>Yesterday · Dec 6, 2026</option><option>Dec 5, 2026</option></select><label className="attendance-date-picker">Exact date<input type="date" value={selectedDate} onChange={(event) => setSelectedDate(event.target.value)} aria-label="Choose exact attendance date" /></label><button className="attendance-button attendance-button--primary" onClick={() => setShowConsole(true)}>Open representative console</button></div>
      </div>

      <section className="attendance-kpis" aria-label="Attendance summary">
        <article><span>People in office</span><strong>186</strong><small className="is-positive">↑ 8.4% vs yesterday</small></article>
        <article><span>Tap-ins today</span><strong>214</strong><small>96.2% face match rate</small></article>
        <article><span>Needs tap-out</span><strong className="is-warning">12</strong><small>Manual review required</small></article>
        <article><span>Average time</span><strong>7h 42m</strong><small>Across completed visits</small></article>
      </section>

      <section className="attendance-panel attendance-panel--insights">
        <div className="attendance-panel__heading"><div><span className="attendance-page__eyebrow">{reportView ? 'ATTENDANCE REPORT' : 'GLOBAL VIEW'}</span><h2>{reportView ? 'Attendance report by vendor' : 'Attendance by vendor'}</h2></div><Link to={`${role === 'HR' ? '/myhr/hr' : '/myhr/admin'}/attendance?view=${reportView ? 'dashboard' : 'report'}`}>{reportView ? 'Back to dashboard →' : 'View full report →'}</Link></div>
        <div className="vendor-grid">{[['TCS','58','96%','#3b82f6'], ['Wipro','47','94%','#8b5cf6'], ['Cognizant','42','98%','#f59e0b'], ['Infosys','39','97%','#10b981']].map(([name, count, rate, color]) => <Link className="vendor-card" key={name} to={`vendor/${encodeURIComponent(name)}`} target="_blank" rel="noreferrer" aria-label={`Open ${name} employee insights`}><div><strong>{name}</strong><span>{count} in office</span></div><b style={{ '--vendor-color': color }}>{rate}</b><div className="vendor-card__bar"><i style={{ width: rate, background: color }} /></div><small>Face match confidence · View employee insights →</small></Link>)}</div>
      </section>

      <section className="attendance-panel"><div className="attendance-panel__heading"><div><span className="attendance-page__eyebrow">LIVE REGISTER</span><h2>Today’s attendance</h2></div><div className="attendance-filters"><select value={vendor} onChange={(event) => setVendor(event.target.value)} aria-label="Filter by vendor">{vendors.map((item) => <option key={item}>{item}</option>)}</select><button className="attendance-button attendance-button--quiet">Export CSV</button></div></div>
        <div className="attendance-table-wrap"><table className="attendance-table"><thead><tr><th>Employee</th><th>Campus</th><th>Vendor</th><th>Tap-in</th><th>Tap-out</th><th>Time in office</th><th>Status</th><th /></tr></thead><tbody>{filtered.map((event) => <tr key={event.id}><td><strong>{event.name}</strong><small>{event.id} · {event.source}</small></td><td>{event.campus}</td><td><span className="vendor-pill">{event.vendor}</span></td><td>{event.in}</td><td>{event.out}</td><td>{event.duration}</td><td><span className={`status-pill status-pill--${event.status === 'In office' ? 'live' : event.status === 'Needs tap-out' ? 'warning' : 'done'}`}>{event.status}</span></td><td>{event.status === 'Needs tap-out' && <button className="table-link" onClick={() => setManualEntry(event)}>Add tap-out</button>}</td></tr>)}</tbody></table></div>
      </section>
      <p className="attendance-note">Showing a privacy-safe attendance event log. Face images and biometric templates should be encrypted, access-controlled, retained only for the configured policy period, and processed through the organization’s approved recognition provider.</p>
    </main>
    {showConsole && <div className="attendance-modal-backdrop"><section className="attendance-modal" role="dialog" aria-modal="true" aria-labelledby="console-title"><button className="attendance-modal__close" onClick={() => setShowConsole(false)} aria-label="Close">×</button><span className="attendance-page__eyebrow">REPRESENTATIVE CONSOLE</span><h2 id="console-title">Ready for the next employee</h2><div className="camera-placeholder"><div className="camera-placeholder__icon">◉</div><strong>Camera preview</strong><span>Connect the representative laptop camera to begin a face match.</span></div><label className="camera-location">Campus location<select><option>Austin · North Campus</option><option>Dallas · Central Campus</option></select></label><div className="attendance-modal__footer"><span>Representative: Noah Williams · TCS</span><button className="attendance-button attendance-button--primary" onClick={() => setShowConsole(false)}>Start camera</button></div></section></div>}
    {manualEntry && <div className="attendance-modal-backdrop"><section className="attendance-modal attendance-modal--small" role="dialog" aria-modal="true"><span className="attendance-page__eyebrow">MANUAL CORRECTION</span><h2>Add tap-out for {manualEntry.name}</h2><p>This correction will be recorded with your identity, timestamp, reason, and campus location for audit.</p><label>Tap-out time<input type="time" defaultValue="18:00" /></label><label>Reason<select><option>Employee left without tapping out</option><option>Camera or network issue</option></select></label><div className="attendance-modal__footer"><button className="attendance-button attendance-button--quiet" onClick={() => setManualEntry(null)}>Cancel</button><button className="attendance-button attendance-button--primary" onClick={() => setManualEntry(null)}>Save correction</button></div></section></div>}
  </MyHrShell>;
}
/* eslint-enable no-unused-vars */
