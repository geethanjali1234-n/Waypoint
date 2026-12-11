import { useEffect, useId, useState } from 'react';
import { Chip } from '../../../../components';
import api from '../../../../api/myHrOrganizationAccessApi';

const MIN_QUERY_LENGTH = 2;
const SELECTION_LIMIT = 250;
const labels = { HR: 'HR', EMPLOYEE: 'Employee' };

function employeeLabel(employee) {
  if (!employee) return 'Unavailable employee';
  const { name, loginId } = employee;
  return name && loginId && name !== loginId ? `${name} · ${loginId}` : (name || loginId || 'Unavailable employee');
}

export default function EmployeeAccessPicker({ accountId, label, selected, employees, onSelect, onRemove }) {
  const id = useId();
  const listId = `${id}-suggestions`;
  const hintId = `${id}-hint`;
  const [query, setQuery] = useState('');
  const [expanded, setExpanded] = useState(false);
  const [activeId, setActiveId] = useState(null);
  const [result, setResult] = useState(null);
  const search = query.trim();
  const canSearch = search.length >= MIN_QUERY_LENGTH;
  const current = result?.query === search ? result : null;
  const options = canSearch ? (current?.employees || []) : [];
  const activeIndex = options.findIndex((employee) => employee.id === activeId);
  const selectionFull = selected.length >= SELECTION_LIMIT;

  useEffect(() => {
    if (!expanded || !canSearch) return undefined;
    const controller = new AbortController();
    const timer = setTimeout(() => {
      api.candidates(search, accountId, controller.signal).then(({ data }) => {
        if (!controller.signal.aborted) setResult({ query: search, employees: data.data, error: false });
      }).catch(() => {
        if (!controller.signal.aborted) setResult({ query: search, employees: [], error: true });
      });
    }, 250);
    return () => { controller.abort(); clearTimeout(timer); };
  }, [search, accountId, expanded, canSearch]);

  useEffect(() => {
    if (expanded && activeIndex >= 0) {
      document.getElementById(`${listId}-${activeIndex}`)?.scrollIntoView?.({ block: 'nearest' });
    }
  }, [expanded, activeIndex, listId]);

  function toggle(employee) {
    if (selected.includes(employee.id)) onRemove(employee.id);
    else if (!selectionFull) onSelect(employee);
  }

  function onKeyDown(event) {
    switch (event.key) {
      case 'ArrowDown':
      case 'ArrowUp': {
        event.preventDefault();
        setExpanded(true);
        if (!options.length) break;
        const next = event.key === 'ArrowDown'
          ? (activeIndex + 1) % options.length
          : (activeIndex <= 0 ? options.length - 1 : activeIndex - 1);
        setActiveId(options[next].id);
        break;
      }
      case 'Enter':
        event.preventDefault();
        if (expanded && options.length) toggle(options[Math.max(activeIndex, 0)]);
        break;
      case 'Escape':
        if (!expanded) break;
        event.preventDefault();
        event.stopPropagation();
        setExpanded(false);
        setActiveId(null);
        break;
      default:
        break;
    }
  }

  let message = '';
  if (!canSearch) message = 'Type at least 2 characters to find employees.';
  else if (!current) message = 'Searching employees…';
  else if (current.error) message = 'Could not load suggestions. Try the search again.';
  else if (!options.length) message = 'No employees match your search.';

  return <div className="access-employee-picker">
    <label className="access-employee-picker__label" htmlFor={id}>Find by employee name or login ID</label>
    <div className="access-employee-picker__search">
      <input id={id} type="text" role="combobox" autoComplete="off" value={query} maxLength={100}
        aria-label={`Find by employee name or login ID for ${label}`}
        aria-expanded={expanded} aria-controls={expanded ? listId : undefined} aria-autocomplete="list"
        aria-activedescendant={expanded && activeIndex >= 0 ? `${listId}-${activeIndex}` : undefined}
        aria-describedby={hintId}
        placeholder="Search by name or login ID"
        onFocus={() => setExpanded(true)}
        onBlur={() => { setExpanded(false); setActiveId(null); }}
        onChange={(event) => { setQuery(event.target.value); setResult(null); setActiveId(null); setExpanded(true); }}
        onKeyDown={onKeyDown} />
      {expanded && <div className="access-employee-picker__popup">
        <ul id={listId} role="listbox" aria-label="Employee suggestions" aria-multiselectable="true">
          {options.map((employee, index) => {
            const checked = selected.includes(employee.id);
            return <li id={`${listId}-${index}`} role="option" aria-selected={checked}
              aria-disabled={selectionFull && !checked} key={employee.id}
              data-highlighted={index === activeIndex}
              onPointerMove={() => setActiveId(employee.id)}
              onMouseDown={(event) => event.preventDefault()}
              onClick={() => toggle(employee)}>
              <span className="access-employee-picker__check" aria-hidden="true">{checked ? '✓' : ''}</span>
              <span>
                <strong>{employee.name || employee.loginId}</strong>
                <small>{[employee.name !== employee.loginId && employee.name && employee.loginId, labels[employee.role]]
                  .filter(Boolean).join(' · ')}</small>
              </span>
            </li>;
          })}
        </ul>
        {message && <p role="status">{message}</p>}
      </div>}
    </div>
    <p id={hintId} className="access-employee-picker__hint" aria-live="polite">
      {selectionFull ? `Selection limit reached (${SELECTION_LIMIT}).` :
        (selected.length ? `${selected.length} selected` : 'Select at least one employee to save this permission.')}
    </p>
    {selected.length > 0 && <ul className="access-employee-picker__selected" aria-label="Selected employees">
      {selected.map((employeeId) => <li key={employeeId}>
        <Chip label={employeeLabel(employees[employeeId])} onRemove={() => onRemove(employeeId)} />
      </li>)}
    </ul>}
  </div>;
}
