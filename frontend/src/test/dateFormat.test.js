import { expect, it } from 'vitest';
import { businessDay, formatDateOnly, formatDateTime, formatEmbeddedDates } from '../utils/dateFormat';

it('uses fixed CST across midnight in summer and winter', () => {
  expect(formatDateTime('2026-07-01T05:59:00Z')).toBe('06-30-2026, 11:59 PM');
  expect(formatDateTime('2026-12-15T11:30:00+05:30')).toBe('12-15-2026, 12:00 AM');
  expect(businessDay(new Date('2026-07-01T05:59:00Z'))).toBe('2026-06-30');
});

it('keeps CST wall times and calendar dates intact', () => {
  expect(formatDateTime('2026-12-15T00:01:00')).toBe('12-15-2026, 12:01 AM');
  expect(formatDateOnly('2024-02-29')).toBe('02-29-2024');
  expect(formatEmbeddedDates('2026-11-02 to 2026-11-30')).toBe('11-02-2026 to 11-30-2026');
});
