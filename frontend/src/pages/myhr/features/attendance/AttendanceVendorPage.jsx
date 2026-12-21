import { useMemo, useState } from 'react';
import { Link, useLocation, useParams } from 'react-router-dom';
import MyHrShell from '../../MyHrShell';
import './attendance.css';
import './attendanceFix.css';
import AttendanceVendorLivePage from './AttendanceVendorLivePage';

const EMPLOYEES = [['Aisha Rahman','WP-1042','Austin · North','38h 42m','96%','4.8 days'],['Sofia Martinez','WP-1184','Austin · North','36h 18m','98%','4.5 days'],['Arjun Patel','WP-1091','Dallas · Central','34h 56m','94%','4.2 days'],['Maya Chen','WP-1218','Austin · North','32h 40m','97%','4.0 days'],['Jordan Smith','WP-0956','Dallas · Central','29h 15m','91%','3.7 days']];
const PERIODS = ['This week', 'This month', 'This year'];

export default function AttendanceVendorPage() {
  return <AttendanceVendorLivePage />;
}

/* eslint-disable no-unused-vars */
function LegacyAttendanceVendorPage() {
  const { vendor = 'TCS' } = useParams();
  const location = useLocation();
  const [period, setPeriod] = useState('This week');
  const [selectedDate, setSelectedDate] = useState('2026-12-07');
  const [campus, setCampus] = useState('All campuses');
  const [employee, setEmployee] = useState('All employees');
  const name = decodeURIComponent(vendor);
  const attendancePath = location.pathname.startsWith('/myhr/hr/') ? '/myhr/hr/attendance' : '/myhr/admin/attendance';
  const names = [...new Set(EMPLOYEES.map((item) => item[0]))];
  const employees = useMemo(() => EMPLOYEES.filter((item) => campus === 'All campuses' || item[2] === campus).filter((item) => employee === 'All employees' || item[0] === employee), [campus, employee]);
  const bars = period === 'This year' ? [['Jan','82%'],['Feb','76%'],['Mar','88%'],['Apr','91%'],['May','84%'],['Jun','94%'],['Jul','89%'],['Aug','96%'],['Sep','92%'],['Oct','97%'],['Nov','90%'],['Dec','86%']] : period === 'This month' ? [['Week 1','78%'],['Week 2','92%'],['Week 3','85%'],['Week 4','96%']] : [['Mon','86%'],['Tue','94%'],['Wed','91%'],['Thu','97%'],['Fri','72%']];
  return <MyHrShell fullWidth><main className="attendance-page"><Link className="attendance-back-link" to="../attendance">← Back to office attendance</Link><div className="attendance-page__heading"><div><div className="attendance-page__eyebrow">VENDOR INSIGHTS / {name.toUpperCase()}</div><h1>{name} attendance</h1><p>Employee presence, hours, and face-verification performance across the selected period.</p></div><div className="attendance-page__actions"><select value={period} onChange={(event) => setPeriod(event.target.value)} aria-label="Select period">{PERIODS.map((item) => <option key={item}>{item}</option>)}</select><button className="attendance-button attendance-button--quiet">Export report</button></div></div><section className="attendance-kpis"><article><span>Employees tracked</span><strong>58</strong><small>Across 2 campuses</small></article><article><span>Average time in office</span><strong>7h 36m</strong><small className="is-positive">↑ 4.2% vs prior period</small></article><article><span>Attendance consistency</span><strong>91%</strong><small>Scheduled days completed</small></article><article><span>Face matches</span><strong>96%</strong><small>2 exceptions requiring review</small></article></section><section className="attendance-panel"><div className="attendance-panel__heading"><div><span className="attendance-page__eyebrow">EMPLOYEE INSIGHTS</span><h2>{period} · {name}</h2></div><div className="attendance-filters"><select value={campus} onChange={(event) => setCampus(event.target.value)} aria-label="Filter by campus"><option>All campuses</option><option>Austin · North</option><option>Dallas · Central</option></select><select value={employee} onChange={(event) => setEmployee(event.target.value)} aria-label="Filter by employee"><option>All employees</option>{names.map((item) => <option key={item}>{item}</option>)}</select></div></div><div className="attendance-table-wrap"><table className="attendance-table"><thead><tr><th>Employee</th><th>Campus</th><th>Hours this week</th><th>Face match rate</th><th>Average days present</th><th>Trend</th></tr></thead><tbody>{employees.map((item) => <tr key={item[1]}><td><strong>{item[0]}</strong><small>{item[1]}</small></td><td>{item[2]}</td><td><strong>{item[3]}</strong></td><td><span className="status-pill status-pill--done">{item[4]}</span></td><td>{item[5]}</td><td><span className="attendance-trend">↗ On track</span></td></tr>)}</tbody></table></div></section><section className="attendance-panel"><div className="attendance-panel__heading"><div><span className="attendance-page__eyebrow">TIME IN OFFICE</span><h2>Hours across {period.toLowerCase()}</h2></div></div><div className="attendance-chart"><div className="attendance-chart__bars">{bars.map(([label, height]) => <div className="attendance-chart__column" key={label}><div className="attendance-chart__bar" style={{ height }}><span>{height}</span></div><small>{label}</small></div>)}</div></div></section></main></MyHrShell>;
}
/* eslint-enable no-unused-vars */
