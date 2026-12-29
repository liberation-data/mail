// zone.cjs: this computer's zone by a name Chromium and Java read rightly, where TZ is a bare offset (#589). TZ=GMT+10 is
// ten hours behind UTC (POSIX counts them westward): Chromium runs its pages ten ahead, and Java takes it so too;
// AEST-10 leaves a page at UTC, and <-03>3 or IST-5:30 at the zone of /etc/localtime. Set in main.cjs before the app is
// ready, the window reads it, and the service is started with it.
'use strict';

/** A name of letters, or anything in angle brackets, then the hours west of UTC, and perhaps minutes: no summer time. */
const PLAIN = /^:?(?:[A-Za-z]{3,}|<[A-Za-z0-9+-]{3,}>)([+-]?)(\d{1,2})(?::(\d\d)(?::00)?)?$/;

/** No zone is named for an offset with part of an hour: a place's that keeps it all year, by its minutes ahead of UTC. */
const PLACES = {
  [-570]: 'Pacific/Marquesas',
  210: 'Asia/Tehran',
  270: 'Asia/Kabul',
  330: 'Asia/Kolkata',
  345: 'Asia/Kathmandu',
  390: 'Asia/Yangon',
  525: 'Australia/Eucla',
  570: 'Australia/Darwin',
};

/**
 * The zone to set in place of [tz], this computer's TZ, when it is a bare offset: Etc/GMT+10, named by the hours west as
 * POSIX has them, for whole hours; undefined for anything else, which stays as it is: a zone's name, none at all, one
 * with a summer time of its own, an offset no zone has.
 */
function zoneFor(tz) {
  const m = PLAIN.exec(tz ?? '');
  if (!m) return undefined;
  const [hours, minutes] = [Number(m[2]), Number(m[3] ?? 0)];
  const ahead = (m[1] === '-' ? 1 : -1) * (hours * 60 + minutes);
  if (minutes) return PLACES[ahead];
  if (hours === 0) return 'UTC';
  // Etc has these alone, from twelve behind to fourteen ahead.
  return ahead >= -12 * 60 && ahead <= 14 * 60 ? `Etc/GMT${ahead > 0 ? '-' : '+'}${hours}` : undefined;
}

module.exports = { zoneFor };
