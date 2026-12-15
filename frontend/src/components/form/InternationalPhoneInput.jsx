import { useState } from 'react';
import { AsYouType, getCountries, getCountryCallingCode, parseIncompletePhoneNumber } from 'libphonenumber-js/min';
import FormLabel from './FormLabel';
import ValidationMessage from './ValidationMessage';

const regionNames = typeof Intl.DisplayNames === 'function' ? new Intl.DisplayNames(['en'], { type: 'region' }) : null;
const countries = getCountries().map((country) => ({
  country, name: regionNames?.of(country) ?? country, code: getCountryCallingCode(country),
})).sort((left, right) => left.name.localeCompare(right.name));
const countryOptions = countries.map(({ country, name, code }) =>
  <option key={country} value={country}>{name} (+{code})</option>);

function parseInput(raw, country) {
  const input = parseIncompletePhoneNumber(raw);
  const international = input.startsWith('+');
  const formatter = new AsYouType(international ? undefined : country);
  const formatted = formatter.input(input);
  const code = formatter.getCallingCode();
  const nextCountry = international && code ? formatter.getCountry()
    ?? (code === getCountryCallingCode(country) ? country : countries.find((option) => option.code === code)?.country)
    ?? country : country;
  return {
    country: nextCountry,
    display: international && code ? new AsYouType(nextCountry).input(formatter.getNationalNumber()) : formatted,
    value: input ? formatter.getNumberValue() ?? '' : '',
  };
}

export default function InternationalPhoneInput({
  name, label, value = '', onChange, placeholder, required, disabled, error, hint, className = '',
  countryLabel = 'Country calling code', maxNationalDigits,
}) {
  const [draft, setDraft] = useState(() => ({ ...parseInput(value, 'US'), value }));
  const shown = draft.value === value ? draft : parseInput(value, 'US');
  const code = getCountryCallingCode(shown.country);

  function update(raw, country) {
    if (maxNationalDigits) {
      const input = parseIncompletePhoneNumber(raw);
      if (input.startsWith('+')) {
        const formatter = new AsYouType();
        formatter.input(input);
        const prefix = formatter.getCallingCode();
        if (prefix) raw = input.slice(0, 1 + prefix.length + maxNationalDigits);
      } else {
        raw = input.slice(0, maxNationalDigits);
      }
    }
    const next = parseInput(raw, country);
    setDraft(next);
    onChange?.({ target: { name, value: next.value } });
  }

  return <div className={['wp-field', className].filter(Boolean).join(' ')}>
    {label && <FormLabel htmlFor={name} required={required}>{label}</FormLabel>}
    <div className="wp-phone-input__international">
      <div className="wp-phone-input__picker">
        <span aria-hidden="true">+{code} <span className="wp-phone-input__chevron" /></span>
        <select aria-label={countryLabel} value={shown.country} disabled={disabled}
          onChange={(event) => update(shown.display, event.target.value)}>
          {countryOptions}
        </select>
      </div>
      <input id={name} name={name} type="tel" inputMode="tel" autoComplete="tel-national"
        value={shown.display} onChange={(event) => update(event.target.value, shown.country)}
        placeholder={placeholder ?? (code === '1' ? '(555) 123-4567' : 'Phone number')}
        required={required} disabled={disabled} aria-invalid={Boolean(error)}
        className={`wp-field__control${error ? ' wp-field__control--error' : ''}`} />
    </div>
    <ValidationMessage message={error || hint} variant={error ? 'error' : 'hint'} />
  </div>;
}
