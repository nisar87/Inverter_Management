'use strict';
// Usage: node hash.js 123456   -> prints the value for PASSCODE_HASH
const { hashPasscode } = require('./auth');
if (!process.argv[2] || process.argv[2].length < 6) { console.error('Give a passcode of at least 6 characters.'); process.exit(1); }
console.log(hashPasscode(process.argv[2]));
