/*
 * No mail address in the app's log (#675): logs get pasted into bug reports. The service names its accounts by kind and
 * place itself (LogNames.kt); what is left here is the app's own lines, and what the service's process prints by itself, such
 * as a stack trace. The same pattern as there.
 */
'use strict';

const ADDRESS = /(?:\b(?:gmail|imap|microsoft):)?(?!["'`{=:,]{1,64}(?:@|%40))(?:[\p{L}\p{M}\p{N}.!#$%&'*+=?^_`{|}~-]{1,64}|(?<![\p{L}\p{N}])"(?:[^"\\]|\\.){1,64}")(?:@|%40)(?:(?![0-9a-f]{1,8}(?!\.?[\p{L}\p{M}\p{N}%_-]))(?:(?:[\p{L}\p{M}\p{N}_-]|%[89A-Fa-f][0-9A-Fa-f]){1,63}\.){0,10}(?:\p{L}|%[C-Fc-f][0-9A-Fa-f])(?:[\p{L}\p{M}\p{N}_-]|%[89A-Fa-f][0-9A-Fa-f]){0,62}|\d{1,3}(?:\.\d{1,3}){3}(?![\p{L}\p{N}.-]*[\p{L}\p{N}])|\[[\p{L}\p{N}.:]{1,64}\])/gu;

/** [line] with each address in it said [as]. */
const withoutAddresses = (line, as = 'an address') => (line.includes('@') || line.includes('%40') ? line.replace(ADDRESS, as) : line);

module.exports = { withoutAddresses };
