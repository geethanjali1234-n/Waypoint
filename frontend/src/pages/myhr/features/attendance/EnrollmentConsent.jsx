import { useEffect, useState } from 'react';
import attendanceApi from '../../../../api/attendanceApi';

export default function EnrollmentConsent() {
  const [item, setItem] = useState(null); const [error, setError] = useState('');
  useEffect(() => { if (typeof attendanceApi.myEnrollments !== 'function') return undefined; Promise.resolve(attendanceApi.myEnrollments()).then((x) => setItem((x || []).find((v) => v.enrollmentStatus === 'PENDING_CONSENT' || v.consentStatus === 'CONSENTED') || null)).catch((e) => setError(e?.response?.data?.message || 'Unable to load consent notice.')); return undefined; }, []);
  const respond = async (action) => { try { const x = await attendanceApi.recordEnrollmentConsent({ enrollmentId: item.id, action, policyVersion: item.consentPolicyVersion }); setItem(x); } catch (e) { setError(e?.response?.data?.message || 'Unable to record your response.'); } };
  const withdraw = async () => { if (!window.confirm('Withdraw your biometric enrollment consent? Manual attendance will remain available.')) return; try { setItem(await attendanceApi.withdrawEnrollmentConsent(item.id)); } catch (e) { setError(e?.response?.data?.message || 'Unable to withdraw consent.'); } };
  if (!item && !error) return null;
  return <section className="attendance-panel" aria-label="Biometric enrollment consent"><span className="attendance-page__eyebrow">EMPLOYEE ACTION REQUIRED</span><h2>Biometric enrollment consent</h2>{error && <p role="alert">{error}</p>}{item && <><p>An organization-approved biometric notice is available for your review. Policy version: {item.consentPolicyVersion}</p><p>You may refuse or withdraw consent. Manual attendance remains available.</p>{item.consentStatus === 'CONSENTED' ? <button className="attendance-button attendance-button--quiet" onClick={withdraw}>Withdraw Consent</button> : <><button className="attendance-button attendance-button--primary" onClick={() => respond('ACCEPT')}>Consent to enrollment</button><button className="attendance-button attendance-button--quiet" onClick={() => respond('REFUSE')}>Refuse</button></>}</>}</section>;
}
