import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { daysBetween, parseDateKey } from '../../../pages/myhr/features/timesheets/timesheetPeriodRules';

// The same fixture Wavy's TimesheetEffectiveHours is checked against (backend HoursOverviewParityTest), so the
// Timesheets page's Hours Overview and Wavy are verified on identical records and expected results.
const fixture = JSON.parse(readFileSync(
  resolve(process.cwd(), '../backend/src/test/resources/hours-overview/parity-fixture.json'), 'utf-8'));

// The page keeps its rule to itself, so the page's own code is read here and run: if the rule on the page changes, this
// test sees the change and Wavy's calculation has to follow.
const page = readFileSync(resolve(process.cwd(), 'src/pages/myhr/features/timesheets/TimesheetsPage.jsx'), 'utf-8')
  .replaceAll('\r\n', '\n');
const declaration = (start, end) => {
  const from = page.indexOf(start);
  const to = page.indexOf(end, from);
  if (from < 0 || to < 0) throw new Error(`TimesheetsPage.jsx no longer has: ${start}`);
  return page.slice(from, to + end.length);
};
const consolidatePeriodEntries = new Function('daysBetween', 'parseDateKey', [
  declaration('const TIMESHEET_ENTRY_TYPE_OPTIONS = [', '\n];\n'),
  declaration('function normalizeEntryType(', '\n}\n'),
  declaration('function consolidatePeriodEntries(', '\n}\n'),
  'return consolidatePeriodEntries;',
].join('\n'))(daysBetween, parseDateKey);

describe('Hours Overview parity with Wavy', () => {
  it('has the shared cases', () => {
    expect(fixture.cases.length).toBeGreaterThanOrEqual(9);
  });

  it.each(fixture.cases.map((testCase) => [testCase.name, testCase]))('%s', (_name, testCase) => {
    const result = consolidatePeriodEntries(testCase.records, testCase.from, testCase.to);
    expect(result.totalHours).toBeCloseTo(testCase.expect.total, 6);
    expect(result.workedDays).toBe(testCase.expect.workedDays);
    Object.entries(testCase.expect.days).forEach(([date, hours]) => {
      expect(result.entryMap.get(date).hoursWorked).toBeCloseTo(hours, 6);
    });
  });
});
