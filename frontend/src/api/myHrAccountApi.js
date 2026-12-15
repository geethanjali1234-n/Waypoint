import apiClient from './apiClient';

const myHrAccountApi = {
  createHrAccount: (profile, reportingManagerUserId) =>
    apiClient.post('/myhr/accounts/hr', { profile, reportingManagerUserId }),
  createEmployeeAccount: (profile, reportingManagerUserId) =>
    apiClient.post('/myhr/accounts/employees', { profile, reportingManagerUserId }),
  resendWelcome: (userId, previousEmail, email) =>
    apiClient.post('/myhr/accounts/' + encodeURIComponent(userId) + '/welcome-email', { previousEmail, email }),
  getEligibleReportingManagers: () => apiClient.get('/myhr/accounts/reporting-managers'),
};

export default myHrAccountApi;
