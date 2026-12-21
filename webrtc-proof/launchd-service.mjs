import { execFile } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import { dirname, join, isAbsolute } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { promisify } from 'node:util';
import { serviceDirectory } from './durable-client.mjs';
import { readEnrollmentSeed } from './enrollment-key.mjs';
import { verifyPairDirectory } from './pair-store.mjs';
import { harnessDisplayName } from './harness-profile.mjs';

const launchctl = promisify(execFile);
const daemon = fileURLToPath(new URL('./durable-agent.mjs', import.meta.url));
const xml = value => String(value).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&apos;');
const string = value => `<string>${xml(value)}</string>`;
const key = value => `<key>${xml(value)}</key>`;

export async function makeLaunchAgent(name, pairFile, environment = process.env) {
  serviceDirectory(name);
  await verifyPairDirectory(pairFile);
  const label = `org.tether.agent.${name}`;
  const env = Object.fromEntries(['CHROMIUM_PATH', 'TETHER_SIGNALING_ORIGIN', 'TETHER_PAIR_ENROLLMENT_ID', 'TETHER_PAIR_ENROLLMENT_KEY_FILE']
    .filter(name => typeof environment[name] === 'string' && environment[name]).map(name => [name, environment[name]]));
  const nameProfile = harnessDisplayName(environment.TETHER_HARNESS_NAME);
  if (nameProfile) env.TETHER_HARNESS_NAME = nameProfile;
  const avatarPath = environment.TETHER_HARNESS_AVATAR_FILE;
  if (typeof avatarPath === 'string' && avatarPath.length <= 4096 && isAbsolute(avatarPath) && !/[\u0000-\u001f\u007f-\u009f]/.test(avatarPath)) env.TETHER_HARNESS_AVATAR_FILE = avatarPath;
  if (env.TETHER_PAIR_ENROLLMENT_KEY_FILE) await readEnrollmentSeed(env.TETHER_PAIR_ENROLLMENT_KEY_FILE);
  const plist = `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key>${string(label)}
  <key>ProgramArguments</key><array>${[process.execPath, daemon, 'launchd', name, pairFile].map(string).join('')}</array>
  <key>WorkingDirectory</key>${string(dirname(dirname(daemon)))}
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>
  <key>ProcessType</key><string>Background</string>
  <key>StandardOutPath</key><string>/dev/null</string>
  <key>StandardErrorPath</key><string>/dev/null</string>
  <key>EnvironmentVariables</key><dict>${Object.entries(env).map(([name, value]) => key(name) + string(value)).join('')}</dict>
</dict></plist>
`;
  return { label, plist };
}

export async function installLaunchAgent(name, pairFile) {
  if (process.platform !== 'darwin') throw new Error('macOS user LaunchAgent required');
  const { label, plist } = await makeLaunchAgent(name, pairFile);
  const directory = join(homedir(), 'Library', 'LaunchAgents');
  await mkdir(directory, { recursive: true, mode: 0o700 });
  const path = join(directory, `${label}.plist`);
  await writeFile(path, plist, { mode: 0o600, flag: 'wx' });
  // A GUI login may not currently be active on a headless Mac. In that case
  // the written LaunchAgent remains available for its next login.
  let loaded = true;
  try { await launchctl('/bin/launchctl', ['bootstrap', `gui/${process.getuid()}`, path]); }
  catch { loaded = false; }
  return { label, path, loaded };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const [command, name, pairFile] = process.argv.slice(2);
    if (command !== 'install' || !name || !pairFile) throw new Error('Expected install NAME PAIR_FILE');
    process.stdout.write(JSON.stringify(await installLaunchAgent(name, pairFile)) + '\n');
  } catch {
    process.stderr.write('Unable to install Tether LaunchAgent\n');
    process.exitCode = 1;
  }
}
