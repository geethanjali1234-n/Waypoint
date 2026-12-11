import { useEffect, useState } from 'react';
import { Button, Modal, StatusBadge, TextArea, ValidationMessage } from '../../../../components';
import DocumentViewerModal from '../../../../components/global/DocumentViewerModal';
import useDialogFocus from '../../../../hooks/useDialogFocus';
import api from '../../../../api/myHrOrganizationAccessApi';
import MyHrFeaturePage from '../MyHrFeaturePage';
import './delegatedAccess.css';

const sections = [
  { title: 'Employee directory', permissions: ['DIRECTORY_VIEW'], load: api.directory },
  { title: 'Employee documents', permissions: ['DOCUMENT_VIEW'], load: api.documents },
  { title: 'Timesheets', permissions: ['TIMESHEET_VIEW', 'TIMESHEET_REVIEW'], load: api.timesheets },
];
const safePreview = new Set(['application/pdf', 'image/png', 'image/jpeg', 'image/gif', 'text/plain']);
const formatError = (failure, fallback) => failure.response?.data?.message || fallback;
const fileExtensions = {
  'application/pdf': '.pdf', 'image/png': '.png', 'image/jpeg': '.jpg', 'image/gif': '.gif',
  'application/vnd.openxmlformats-officedocument.wordprocessingml.document': '.docx',
};

function saveFile(blob, filename) {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export default function DelegatedAccessPage() {
  const [permissions, setPermissions] = useState(null);
  const [tab, setTab] = useState(null);
  const [page, setPage] = useState(0);
  const [rows, setRows] = useState(null);
  const [refresh, setRefresh] = useState(0);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [preview, setPreview] = useState(null);
  const [review, setReview] = useState(null);
  const [comment, setComment] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [working, setWorking] = useState(false);

  const available = permissions ? sections.filter((section) => section.permissions.some((item) => permissions.includes(item))) : [];
  const active = available.find(({ title }) => tab === title) || available[0];

  useEffect(() => {
    let controller;
    function load() {
      controller?.abort();
      controller = new AbortController();
      const { signal } = controller;
      api.mine(signal).then(({ data }) => {
        if (signal.aborted) return;
        setPermissions(data.data);
        setReview(null);
        setPreview(null);
        setRows(null);
        setError('');
      }).catch((failure) => {
        if (!signal.aborted) {
          setPermissions(null);
          setReview(null);
          setPreview(null);
          setRows(null);
          setError(formatError(failure, 'Could not load delegated access.'));
        }
      });
    }
    load();
    window.addEventListener('focus', load);
    return () => { controller.abort(); window.removeEventListener('focus', load); };
  }, []);

  useEffect(() => {
    if (!active) return undefined;
    const controller = new AbortController();
    setRows(null);
    active.load(page, controller.signal).then(({ data }) => {
      if (!controller.signal.aborted) setRows(data.data);
    }).catch((failure) => {
      if (!controller.signal.aborted) setError(formatError(failure, 'Could not load records.'));
    });
    return () => controller.abort();
  }, [active, page, refresh, permissions]);

  useEffect(() => () => {
    if (preview?.url) URL.revokeObjectURL(preview.url);
  }, [preview]);

  function closeReview() {
    if (!working) setReview(null);
  }
  useDialogFocus(Boolean(review && !preview), closeReview);

  async function openFile(load, download = false) {
    setError('');
    try {
      const { data, headers } = await load();
      const fileName = /filename="([^"]+)"/i.exec(headers?.['content-disposition'] || '')?.[1];
      if (download) {
        saveFile(data, fileName || ('employee-document' + (fileExtensions[data.type] || '')));
      } else {
        if (!safePreview.has(data.type)) {
          setError('This file type cannot be previewed here.');
          return;
        }
        const text = data.type === 'text/plain' ? await data.text() : null;
        setPreview({ fileName: fileName || 'Document preview', contentType: data.type, blob: data,
          text, url: text === null ? URL.createObjectURL(data) : null });
      }
    } catch (failure) {
      const body = failure.response?.data;
      const details = body instanceof Blob && body.type.includes('application/json')
        ? await body.text().then(JSON.parse).catch(() => null) : body;
      setError(details?.message || 'Could not open the document. Access may have changed.');
    }
  }

  async function decide(status) {
    setWorking(true);
    setError('');
    try {
      await api.review(review.id, { status, comment: comment.trim(), documentReviewConfirmed: confirmed });
      setReview(null);
      setNotice('Timesheet decision saved.');
      setRefresh((value) => value + 1);
    } catch (failure) {
      setError(formatError(failure, 'Could not save the decision.'));
    } finally {
      setWorking(false);
    }
  }

  return <MyHrFeaturePage title="Delegated access" hideBack>
    {error && <ValidationMessage variant="error" message={error} />}
    {notice && <ValidationMessage variant="success" message={notice} />}
    {permissions === null && !error && <p role="status">Loading access...</p>}
    {permissions && !active && <p>You have no active delegated permissions for these workspaces.</p>}
    {active && <>
      <nav aria-label="Delegated workspaces" className="delegated-access__toolbar">
        {available.map(({ title }) => <Button key={title} type="button"
          variant={active.title === title ? 'primary' : 'secondary'} aria-pressed={active.title === title}
          onClick={() => { setTab(title); setPage(0); setRows(null); setError(''); setNotice(''); }}>{title}</Button>)}
      </nav>
      {rows === null && !error && <p role="status">Loading records...</p>}
      {rows?.length === 0 && <p>No records are available in this scope.</p>}
      {rows?.length > 0 && <div className="delegated-access__table">
        {active.title === 'Employee directory' && <table>
          <thead><tr><th>Employee ID</th><th>Name</th><th>Designation</th><th>Work email</th></tr></thead>
          <tbody>{rows.map((row) => <tr key={row.employeeId}>
            <td>{row.employeeId}</td><th scope="row">{row.name}</th><td>{row.designation}</td><td>{row.workEmail}</td>
          </tr>)}</tbody>
        </table>}
        {active.title === 'Employee documents' && <table>
          <thead><tr><th>Document</th><th>Employee</th><th>Actions</th></tr></thead>
          <tbody>{rows.map((row) => <tr key={row.requestId}>
            <th scope="row">{row.title}</th>
            <td>{row.employeeName || row.employeeLoginId || 'Unavailable'}
              {row.employeeName && row.employeeLoginId && row.employeeName !== row.employeeLoginId &&
                <small className="delegated-access__employee-id">{row.employeeLoginId}</small>}</td><td>
              <Button type="button" variant="secondary" onClick={() => openFile(() => api.document(row.requestId, false))}>Preview</Button>{' '}
              {row.canDownload && <Button type="button" variant="secondary"
                onClick={() => openFile(() => api.document(row.requestId, true), true)}>Download</Button>}
            </td>
          </tr>)}</tbody>
        </table>}
        {active.title === 'Timesheets' && <table>
          <thead><tr><th>Employee</th><th>Period</th><th>Hours</th><th>Status</th><th>Actions</th></tr></thead>
          <tbody>{rows.map(({ timesheet, canReview }) => <tr key={timesheet.id}>
            <th scope="row">{timesheet.employeeName || timesheet.employeeId}
              {timesheet.employeeName && timesheet.employeeId &&
                <small className="delegated-access__employee-id">{timesheet.employeeId}</small>}</th>
            <td>{timesheet.periodStartDate} to {timesheet.periodEndDate}</td>
            <td>{timesheet.totalHours}</td><td><StatusBadge status={timesheet.status} /></td>
            <td><Button type="button" variant="secondary" onClick={() => {
              setReview({ ...timesheet, canReview }); setComment(''); setConfirmed(false); setError('');
            }}>{canReview ? 'Review' : 'View'}</Button></td>
          </tr>)}</tbody>
        </table>}
      </div>}
      <div className="delegated-access__toolbar">
        <Button type="button" variant="secondary" disabled={!page} onClick={() => setPage(page - 1)}>Previous</Button>
        <span>Page {page + 1}</span>
        <Button type="button" variant="secondary" disabled={rows?.length !== 25 || page >= 1000}
          onClick={() => setPage(page + 1)}>Next</Button>
      </div>
    </>}
    {review && <Modal isOpen title="Timesheet details" onClose={closeReview}>
      <p>{review.employeeName || review.employeeId} / {review.periodStartDate} to {review.periodEndDate}</p>
      <ul>{review.entries?.map((entry, index) => <li key={index}>
        {entry.workDate} / {entry.hoursWorked} hours {entry.description && <>/ {entry.description}</>}
      </li>)}</ul>
      {(review.supportingDocuments || []).map((document) => <Button key={document.id}
        type="button" variant="secondary" onClick={() => openFile(() => api.supportingDocument(review.id, document.id))}>
        Preview {document.fileName}
      </Button>)}
      {review.canReview && active?.title === 'Timesheets' && permissions?.includes('TIMESHEET_REVIEW') && <>
        <TextArea label="Review note" name="delegated-review-note" value={comment} maxLength={500}
          onChange={(event) => setComment(event.target.value)} />
        <label><input type="checkbox" checked={confirmed}
          onChange={(event) => setConfirmed(event.target.checked)} /> I manually reviewed the supporting document</label>
        <div className="delegated-access__toolbar">
          <Button type="button" disabled={working} onClick={() => decide('APPROVED')}>Approve</Button>
          <Button type="button" variant="secondary" disabled={working || !comment.trim()}
            onClick={() => decide('REJECTED')}>Reject</Button>
        </div>
      </>}
      {error && <ValidationMessage variant="error" message={error} />}
    </Modal>}
    <DocumentViewerModal isOpen={Boolean(preview)} file={preview} onClose={() => setPreview(null)} />
  </MyHrFeaturePage>;
}
