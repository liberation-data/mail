/*
 * No mail address in the app's log (#675): logs get pasted into bug reports. The service names its accounts by kind and
 * place itself (LogNames.kt); what is left here is the app's own lines, and what the service's process prints by itself, such
 * as a stack trace. The same pattern as there.
 */
'use strict';

const ADDRESS = /(?:\b(?:gmail|imap|microsoft):)?[\p{L}\p{N}.!#$%&'*+=?^_`{|}~-]{1,64}(?:@|%40)(?:[\p{L}\p{N}-]{1,63}\.){1,10}\p{L}[\p{L}\p{N}-]{0,62}/gu;

/** [line] with each address in it said [as]. */
const withoutAddresses = (line, as = 'an address') => (line.includes('@') || line.includes('%40') ? line.replace(ADDRESS, as) : line);

module.exports = { withoutAddresses };
