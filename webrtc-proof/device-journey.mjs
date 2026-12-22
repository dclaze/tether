// Full hosted journey: all capabilities belong to a disposable emulator and
// separately pre-enrolled synthetic machine. Never point this at an owner device.
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const required = [
  'ANDROID_SERIAL', 'TETHER_TEST_APK', 'TETHER_TEST_APK_SHA256',
  'TETHER_TEST_SIGNER_SHA256', 'TETHER_TEST_SIGNALING_ORIGIN',
  'TETHER_TEST_PERSISTENT_ENROLLMENT_ID', 'TETHER_TEST_PERSISTENT_KEY_FILE'
];
const missing = required.filter(name => !process.env[name]);
if (missing.length) {
  console.error(`Full journey requires: ${missing.join(', ')}`);
  process.exit(1);
}
if (!/^emulator-\d+$/.test(process.env.ANDROID_SERIAL) ||
    !/^15-smoke-[0-9]+$/.test(process.env.TETHER_TEST_PERSISTENT_ENROLLMENT_ID)) {
  console.error('Full journey requires an emulator and isolated synthetic enrollment');
  process.exit(1);
}
const env = {
  ...process.env,
  TETHER_TEST_HOSTED: '1',
  TETHER_TEST_FULL_JOURNEY: '1',
  TETHER_TEST_BACKGROUND_ALERT: 'overlay',
  TETHER_TEST_COLD_PROCESS: '1',
  TETHER_TEST_DISMISS_PENDING: '1',
  TETHER_TEST_DIAGNOSTICS: '1',
  TETHER_TEST_PERSISTENT_ONLY: '0',
  TETHER_TEST_COLD_PROCESS_EXPIRY_ONLY: '0'
};
const script = fileURLToPath(new URL('./device-preview-e2e.mjs', import.meta.url));
console.log('Starting isolated hosted journey: copied invitation, background alert, consent, actions, separate durable enrollment, recovery and revoke');
const child = spawn(process.execPath, [script], { env, stdio: 'inherit' });
child.on('error', () => { console.error('Could not start hosted journey'); process.exitCode = 1; });
child.on('exit', (code, signal) => {
  if (signal) console.error(`Hosted journey interrupted by ${signal}`);
  process.exitCode = code ?? 1;
});
