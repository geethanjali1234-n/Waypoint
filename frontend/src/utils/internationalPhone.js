import { AsYouType, isPossiblePhoneNumber } from 'libphonenumber-js/min';

export function hasNationalDigits(value, count) {
  const formatter = new AsYouType();
  formatter.input(value);
  const code = formatter.getCallingCode();
  return Boolean(code) && value.length === 1 + code.length + count;
}

export function isInternationalPhone(value) {
  return /^\+[1-9][0-9]{6,14}$/.test(value) && isPossiblePhoneNumber(value);
}
