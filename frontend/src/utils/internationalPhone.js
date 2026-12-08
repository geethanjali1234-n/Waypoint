import { isPossiblePhoneNumber } from 'libphonenumber-js/min';

export function isInternationalPhone(value) {
  return /^\+[1-9][0-9]{6,14}$/.test(value) && isPossiblePhoneNumber(value);
}
