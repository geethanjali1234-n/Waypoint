import apiClient from './apiClient';

const base = '/myhr/access';
const requestBase = '/myhr/document-requests';
const sheets = '/myhr/timesheets';

export default {
  mine: (signal) => apiClient.get(base + '/me', { signal }),
  get: (id, signal) => apiClient.get(base + '/accounts/' + encodeURIComponent(id), { signal }),
  save: (id, data) => apiClient.put(base + '/accounts/' + encodeURIComponent(id), data),
  candidates: (search, excludeUserId, signal) => apiClient.get(base + '/employees',
    { params: { search, excludeUserId }, signal }),
  directory: (page, signal) => apiClient.get(base + '/directory', { params: { page }, signal }),
  documents: (page, signal) => apiClient.get(requestBase + '/delegated', { params: { page }, signal }),
  document: (requestId, download) => apiClient.get(requestBase + '/delegated/' + encodeURIComponent(requestId) + '/content',
    { params: { download }, responseType: 'blob' }),
  timesheets: (page, signal) => apiClient.get(sheets + '/delegated', { params: { page }, signal }),
  supportingDocument: (sheet, id) => apiClient.get(
    sheets + '/' + encodeURIComponent(sheet) + '/supporting-documents/' + encodeURIComponent(id), { responseType: 'blob' }),
  review: (sheet, decision) => apiClient.patch(sheets + '/' + encodeURIComponent(sheet) + '/review', decision),
};
