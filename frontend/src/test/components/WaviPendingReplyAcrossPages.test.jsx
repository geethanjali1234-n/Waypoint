import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { MemoryRouter, Route, Routes, useNavigate } from 'react-router-dom';
import WaypointChatbot from '../../components/chatbot/WaypointChatbot';
import { WaviConversationProvider } from '../../components/chatbot/WaviConversationContext';
import { sendMyHrChatMessage } from '../../api/myHrChatApi';

vi.mock('../../api/myHrChatApi', () => ({ sendMyHrChatMessage: vi.fn() }));

const EMPLOYEE = { userId: 'employee-1', organizationId: 'org-a', loginId: 'EMP001', role: 'EMPLOYEE' };

// Each My HR page is its own component that renders its own chat panel (MyHrFeaturePage -> MyHrShell ->
// WaypointChatbot), so changing page unmounts one panel and mounts another. Two different components reproduce
// that; one shared component for every route would be reused by React and never re-mount the panel.
function Link({ to, label }) {
  const navigate = useNavigate();
  return <button type="button" onClick={() => navigate(to)}>{label}</button>;
}
function TimesheetsPage() {
  return <section><h1>Timesheets</h1><Link to="/myhr/employee/document-requests" label="Go to Document Requests" /><WaypointChatbot /></section>;
}
function DocumentRequestsPage() {
  return <article><h1>Document Requests</h1><Link to="/myhr/employee/timesheets" label="Go to Timesheets" /><WaypointChatbot /></article>;
}

function renderPages() {
  return render(<WaviConversationProvider><MemoryRouter initialEntries={['/myhr/employee/timesheets']}><Routes>
    <Route path="/myhr/employee/timesheets" element={<TimesheetsPage />} />
    <Route path="/myhr/employee/document-requests" element={<DocumentRequestsPage />} />
  </Routes></MemoryRouter></WaviConversationProvider>);
}

const chatWindow = () => document.getElementById('waypoint-assistant-chat');
function openChat() {
  if (!chatWindow().classList.contains('is-open')) fireEvent.click(screen.getByRole('button', { name: /Open Wavy, Waypoint Assistant/i }));
}
function send(question) {
  fireEvent.change(screen.getByRole('textbox', { name: 'Ask assistant a question' }), { target: { value: question } });
  fireEvent.click(screen.getByRole('button', { name: 'Send message' }));
}
function pendingReply() {
  let resolve;
  sendMyHrChatMessage.mockReturnValueOnce(new Promise((done) => { resolve = done; }));
  return (message) => resolve({ message });
}

beforeEach(() => {
  vi.resetAllMocks();
  localStorage.setItem('myHrAuthenticatedUser', JSON.stringify(EMPLOYEE));
  localStorage.setItem('accessToken', 'test-token');
});
afterEach(() => localStorage.clear());

it('delivers a reply that was on its way when the user changed page', async () => {
  const release = pendingReply();
  renderPages();
  openChat();
  send('Which documents are still pending?');
  expect(screen.getByText('Checking your Waypoint records…')).toBeInTheDocument();

  fireEvent.click(screen.getByRole('button', { name: 'Go to Document Requests' }));
  expect(await screen.findByRole('heading', { name: 'Document Requests' })).toBeInTheDocument();
  // The new page's panel shows the same conversation, still waiting for the answer.
  openChat();
  expect(within(chatWindow()).getByText('Which documents are still pending?')).toBeInTheDocument();
  expect(within(chatWindow()).getByText('Checking your Waypoint records…')).toBeInTheDocument();

  await act(async () => { release('You have 2 pending document requests.'); });
  expect(await within(chatWindow()).findByText('You have 2 pending document requests.')).toBeInTheDocument();
  expect(within(chatWindow()).queryByText('Checking your Waypoint records…')).not.toBeInTheDocument();
  // Exactly one question and one answer: nothing was sent twice or shown twice.
  expect(sendMyHrChatMessage).toHaveBeenCalledTimes(1);
  expect(within(chatWindow()).getAllByText('You have 2 pending document requests.')).toHaveLength(1);
});

it('keeps one question at a time across pages: a new page cannot send while a reply is on its way', async () => {
  const release = pendingReply();
  renderPages();
  openChat();
  send('What is my timesheet status?');
  fireEvent.click(screen.getByRole('button', { name: 'Go to Document Requests' }));
  await screen.findByRole('heading', { name: 'Document Requests' });
  openChat();
  fireEvent.change(screen.getByRole('textbox', { name: 'Ask assistant a question' }), { target: { value: 'And my documents?' } });
  expect(screen.getByRole('button', { name: 'Send message' })).toBeDisabled();
  fireEvent.submit(screen.getByRole('textbox', { name: 'Ask assistant a question' }).closest('form'));
  expect(sendMyHrChatMessage).toHaveBeenCalledTimes(1);
  await act(async () => { release('Your most recent timesheet was approved.'); });
  expect(await within(chatWindow()).findByText('Your most recent timesheet was approved.')).toBeInTheDocument();
});

it('marks a reply that arrives while the panel is closed as unread', async () => {
  const release = pendingReply();
  renderPages();
  openChat();
  send('What is my timesheet status?');
  fireEvent.click(screen.getByRole('button', { name: 'Close assistant' }));
  fireEvent.click(screen.getByRole('button', { name: 'Go to Document Requests' }));
  await screen.findByRole('heading', { name: 'Document Requests' });
  await act(async () => { release('Your most recent timesheet was approved.'); });
  await act(async () => { await new Promise((done) => setTimeout(done, 300)); });
  openChat();
  expect(within(chatWindow()).getByText('Your most recent timesheet was approved.')).toBeInTheDocument();
});

it('still drops a late reply after Restart conversation', async () => {
  const release = pendingReply();
  renderPages();
  openChat();
  send('What is my timesheet status?');
  fireEvent.click(screen.getByRole('button', { name: 'Go to Document Requests' }));
  await screen.findByRole('heading', { name: 'Document Requests' });
  openChat();
  fireEvent.click(screen.getByRole('button', { name: 'Conversation options' }));
  fireEvent.click(screen.getByRole('button', { name: /Restart conversation/ }));
  await act(async () => { release('Your most recent timesheet was approved.'); });
  await act(async () => { await new Promise((done) => setTimeout(done, 300)); });
  expect(screen.queryByText('Your most recent timesheet was approved.')).not.toBeInTheDocument();
});
