/**
 * Shared date-display helpers.
 *
 * All user-visible date-only values in the app render as MM-DD-YYYY; date+time
 * values render as "MM-DD-YYYY, h:mm A" (CST). This module is the one
 * place that formatting lives, so no page hand-rolls its own date rendering.
 *
 * Backend/API date contracts and storage formats are untouched - this only
 * changes how a date already received from the API is displayed.
 */

const DATE_ONLY_PATTERN = /^\d{4}-\d{2}-\d{2}$/;
const DATE_PARTS = { month: '2-digit', day: '2-digit', year: 'numeric' };
const LONG_DATE_PARTS = { month: 'long', day: 'numeric', year: 'numeric' };
const TIME_PARTS = { hour: 'numeric', minute: '2-digit', hour12: true };

// The IANA Etc/GMT sign is reversed. CST stays at UTC-06:00 year-round.
export const CST = 'Etc/GMT+6';

export function businessDay(now = new Date()) {
  return now.toLocaleDateString('sv-SE', { timeZone: CST });
}

// Calendar arithmetic in the UI uses local getters on a calendar-only Date.
export function businessCalendarDate() {
  return new Date(businessDay() + 'T00:00:00');
}

export function formatEmbeddedDates(text) {
  return text?.replace(/\b(\d{4})-(\d{2})-(\d{2})\b/g, '$2-$3-$1');
}

// Spring LocalDateTime values already represent CST wall time.
export function toDate(value) {
  if (typeof value === 'string') {
    if (DATE_ONLY_PATTERN.test(value)) return new Date(value + 'T00:00:00-06:00');
    if (/^\d{4}-\d\d-\d\d[T ]\d\d:\d\d(:\d\d(\.\d+)?)?$/.test(value)) {
      return new Date(value.replace(' ', 'T') + '-06:00');
    }
  }
  return new Date(value);
}

/**
 * Formats a date-only value (e.g. "2026-09-15", a Date, or an ISO timestamp
 * whose time component should be ignored for display) as MM-DD-YYYY.
 * Returns '' for a missing value, or the original value if it can't be parsed.
 */
export function formatDateOnly(value) {
  if (value === null || value === undefined || value === '') return '';
  const date = toDate(value);
  if (Number.isNaN(date.getTime())) return typeof value === 'string' ? value : '';
  return date.toLocaleDateString('en-US', { ...DATE_PARTS, timeZone: CST }).replace(/\//g, '-');
}

/**
 * Formats a date-only value with the month spelled out (e.g. "September 15,
 * 2026") instead of MM-DD-YYYY. Used only where a document's wording calls
 * for a long-form date - the Offer Letter PDF - everywhere else in the app
 * uses formatDateOnly.
 */
export function formatDateLong(value) {
  if (value === null || value === undefined || value === '') return '';
  const date = toDate(value);
  if (Number.isNaN(date.getTime())) return typeof value === 'string' ? value : '';
  return date.toLocaleDateString('en-US', { ...LONG_DATE_PARTS, timeZone: CST });
}

/**
 * Formats a date+time value (ISO timestamp, with or without an explicit
 * timezone) as "MM-DD-YYYY, h:mm A" in CST. Time
 * information is always preserved - use formatDateOnly for pure calendar dates.
 */
export function formatDateTime(value) {
  if (value === null || value === undefined || value === '') return '';
  const date = toDate(value);
  if (Number.isNaN(date.getTime())) return typeof value === 'string' ? value : '';
  const datePart = date.toLocaleDateString('en-US', { ...DATE_PARTS, timeZone: CST }).replace(/\//g, '-');
  const timePart = date.toLocaleTimeString('en-US', { ...TIME_PARTS, timeZone: CST });
  return `${datePart}, ${timePart}`;
}
