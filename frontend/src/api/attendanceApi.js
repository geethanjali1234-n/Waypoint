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
  summary: (params) => unwrap(apiClient.get('/myhr/attendance/summary', { params })),
};

export default attendanceApi;
