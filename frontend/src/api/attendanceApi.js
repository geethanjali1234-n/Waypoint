import apiClient from './apiClient';

const unwrap = (request) => request.then((response) => response.data.data);

const attendanceApi = {
  listCampuses: (activeOnly = false) => unwrap(apiClient.get('/myhr/attendance/campuses', { params: { activeOnly } })),
  createCampus: (payload) => unwrap(apiClient.post('/myhr/attendance/campuses', payload)),
  listAssignments: (activeOnly = false) => unwrap(apiClient.get('/myhr/attendance/representatives', { params: { activeOnly } })),
  myAssignments: () => unwrap(apiClient.get('/myhr/attendance/representatives/me')),
  consoleContext: () => unwrap(apiClient.get('/myhr/attendance/representatives/console-context')),
  createAssignment: (payload) => unwrap(apiClient.post('/myhr/attendance/representatives', payload)),
  deactivateAssignment: (assignmentId) => unwrap(apiClient.delete(`/myhr/attendance/representatives/${assignmentId}`)),
  searchEmployees: (q) => unwrap(apiClient.get('/myhr/attendance/employees/search', { params: q ? { q } : undefined })),
  listEmployees: () => unwrap(apiClient.get('/myhr/employees')),
  tapIn: (payload) => unwrap(apiClient.post('/myhr/attendance/events/tap-in', payload)),
  tapOut: (eventId) => unwrap(apiClient.post(`/myhr/attendance/events/${eventId}/tap-out`)),
  manualTapOut: (eventId, payload) => unwrap(apiClient.post(`/myhr/attendance/events/${eventId}/manual-tap-out`, payload)),
  listEvents: (params) => unwrap(apiClient.get('/myhr/attendance/events', { params })),
  openSessions: () => unwrap(apiClient.get('/myhr/attendance/events/open')),
  insightEvents: (params) => unwrap(apiClient.get('/myhr/attendance/insights/events', { params })),
  grantInsightPermission: (payload) => unwrap(apiClient.post('/myhr/attendance/insights/permissions', payload)),
  listInsightPermissions: () => unwrap(apiClient.get('/myhr/attendance/insights/permissions')),
  revokeInsightPermission: (id) => unwrap(apiClient.delete(`/myhr/attendance/insights/permissions/${id}`)),
  summary: (params) => unwrap(apiClient.get('/myhr/attendance/summary', { params })),
  listEnrollments: () => unwrap(apiClient.get('/myhr/attendance/enrollments')),
  myEnrollments: () => unwrap(apiClient.get('/myhr/attendance/enrollments/me')),
  startEnrollment: (payload) => unwrap(apiClient.post('/myhr/attendance/enrollments', payload)),
  recordEnrollmentConsent: (payload) => unwrap(apiClient.post('/myhr/attendance/enrollments/consent', payload)),
  revokeEnrollment: (id) => unwrap(apiClient.delete(`/myhr/attendance/enrollments/${id}`)),
  withdrawEnrollmentConsent: (id) => unwrap(apiClient.post(`/myhr/attendance/enrollments/${id}/withdraw`)),
  faceEligibility: (params) => unwrap(apiClient.get('/myhr/attendance/face-verification/eligibility', { params })),
};

export default attendanceApi;
