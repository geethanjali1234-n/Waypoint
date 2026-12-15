import { useRef, useState } from 'react';
import FormLabel from '../../../../components/form/FormLabel';
import { ValidationMessage } from '../../../../components';
import { STATE_OPTIONS } from '../../../jobPostingOptions';

const states = [...STATE_OPTIONS, { value: 'District of Columbia', abbreviation: 'DC' }]
  .sort((a, b) => a.value.localeCompare(b.value));

export default function StateInput({ value, onChange, error }) {
  const [open, setOpen] = useState(false);
  const [active, setActive] = useState(-1);
  const list = useRef(null);
  const query = value.trim().toUpperCase();
  const matches = states.filter(state => state.value.toUpperCase().startsWith(query)
    || state.abbreviation.startsWith(query));
  const expanded = open && matches.length > 0;

  function close() {
    setOpen(false);
    setActive(-1);
  }

  function select(state) {
    onChange({ target: { value: state.value } });
    close();
  }

  function handleKey(event) {
    if (event.key === 'Escape' && expanded) {
      event.preventDefault();
      event.stopPropagation();
      close();
    } else if (event.key === 'Enter' && expanded && matches[active]) {
      event.preventDefault();
      select(matches[active]);
    } else if (matches.length && ['ArrowDown', 'ArrowUp'].includes(event.key)) {
      event.preventDefault();
      setOpen(true);
      const next = event.key === 'ArrowDown' ? (active + 1) % matches.length
        : active <= 0 ? matches.length - 1 : active - 1;
      setActive(next);
      list.current?.children[next]?.scrollIntoView?.({ block: 'nearest' });
    }
  }

  return <div className="wp-field">
    <FormLabel htmlFor="state" required>State</FormLabel>
    <div className="employee-management__state">
      <input id="state" name="state" role="combobox" autoComplete="off" required maxLength={100}
        className={'wp-field__control' + (error ? ' wp-field__control--error' : '')}
        placeholder="Type a state or abbreviation" value={value}
        aria-autocomplete="list" aria-expanded={expanded} aria-controls={expanded ? 'state-options' : undefined}
        aria-activedescendant={expanded && matches[active] ? 'state-' + matches[active].abbreviation : undefined}
        onFocus={() => setOpen(true)} onClick={() => setOpen(true)} onBlur={close} onKeyDown={handleKey}
        onChange={event => {
          onChange({ target: { value: event.target.value.replace(/[^\p{L}\p{M} ]/gu, '') } });
          setActive(-1);
          setOpen(true);
          if (list.current) list.current.scrollTop = 0;
        }} />
      {expanded && <ul ref={list} id="state-options" role="listbox" aria-label="States"
        className="employee-management__address-suggestions">
        {matches.map((state, index) => <li key={state.abbreviation} id={'state-' + state.abbreviation}
          role="option" aria-selected={index === active} onMouseDown={event => event.preventDefault()}
          onClick={() => select(state)}>
          {state.value} ({state.abbreviation})
        </li>)}
      </ul>}
    </div>
    <ValidationMessage message={error} variant="error" />
  </div>;
}
