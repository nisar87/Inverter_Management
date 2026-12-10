'use strict';
// Test preload: the spawned production server must never reach the vendor, Tuya or OpenAI. Every outgoing fetch is refused.
globalThis.fetch = async () => { throw new Error('network disabled in tests'); };
