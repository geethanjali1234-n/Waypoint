import { useState } from 'react';
import { fireEvent, render, screen } from '@testing-library/react';
import { expect, it } from 'vitest';
import TextInput from '../components/form/TextInput';

function Form() {
  const [value, setValue] = useState('');
  return <>
    <TextInput name="startDate" label="Start Date" type="date" required value={value}
      onChange={event => setValue(event.target.value)} />
    <output>{value}</output>
  </>;
}

it('accepts month-first typing and calendar selections while keeping ISO form data', () => {
  render(<Form />);
  const field = screen.getByLabelText(/Start Date/);
  expect(field.placeholder).toBe('MM-DD-YYYY');
  fireEvent.change(field, { target: { value: '02302026' } });
  expect(field.checkValidity()).toBe(false);
  fireEvent.change(field, { target: { value: '12152026' } });
  expect(field.value).toBe('12-15-2026');
  expect(screen.getByRole('status').textContent).toBe('2026-12-15');
  fireEvent.change(screen.getByLabelText('Choose date startDate'), { target: { value: '2026-11-02' } });
  expect(field.value).toBe('11-02-2026');
});
