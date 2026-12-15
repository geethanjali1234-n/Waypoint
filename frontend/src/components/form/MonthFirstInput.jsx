import { useState } from 'react';
import { formatDateOnly } from '../../utils/dateFormat';

// The browser controls native date field order. Keep its calendar alongside
// a month-first editor and send ISO values to the existing form handlers.
export function MonthFirstInput({ value = '', onChange, min, max, ...props }) {
  const [draft, setDraft] = useState('');
  const display = value ? formatDateOnly(value) : draft;
  const invalid = display && (!value || (min && value < min) || (max && value > max));

  function commit(iso, text = '') {
    setDraft(text);
    const target = { name: props.name, id: props.id, type: 'date', value: iso };
    onChange?.({ target, currentTarget: target });
  }

  function edit(event) {
    const raw = event.target.value;
    const digits = raw.replace(/\D/g, '').slice(0, 8);
    const text = /^\d{4}-\d\d-\d\d$/.test(raw) ? raw.slice(5) + '-' + raw.slice(0, 4)
      : digits.replace(/^(\d\d)(\d)/, '$1-$2').replace(/^(\d\d-\d\d)(\d)/, '$1-$2');
    const iso = text.slice(6) + '-' + text.slice(0, 5);
    const valid = text.length === 10 && Number(text.slice(6)) > 0 && formatDateOnly(iso) === text
      && (!min || iso >= min) && (!max || iso <= max);
    commit(valid ? iso : '', valid ? '' : text);
  }

  return (
    <span style={{ position: 'relative', display: 'block', width: '100%' }}>
      <input {...props} type="text" min={min} max={max} inputMode="numeric" placeholder="MM-DD-YYYY"
        value={display} onChange={edit} maxLength={10} autoComplete="off"
        style={{ width: '100%', paddingRight: '2.5rem' }}
        pattern={invalid ? '(?!)' : undefined} aria-invalid={invalid ? true : undefined}
        title={['MM-DD-YYYY', min && 'From ' + formatDateOnly(min), max && 'Through ' + formatDateOnly(max)].filter(Boolean).join(' ')} />
      <span style={{ position: 'absolute', right: 10, top: '50%', transform: 'translateY(-50%)', width: 22, height: 22 }}>
        <svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7">
          <rect x="3" y="5" width="18" height="16" rx="2" />
          <path d="M7 2v6m10-6v6M3 11h18" />
        </svg>
        <input type="date" aria-label={'Choose date ' + (props.name || props.id || '')}
          disabled={props.disabled} min={min} max={max} value={value || ''}
          onChange={event => commit(event.target.value)}
          onClick={event => event.currentTarget.showPicker?.()}
          style={{ position: 'absolute', inset: 0, opacity: 0, width: '100%', height: '100%', padding: 0, cursor: 'pointer' }} />
      </span>
    </span>
  );
}
