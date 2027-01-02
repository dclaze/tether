import { harnessSessionId } from './harness-profile.mjs';

// Capture the caller's own Codex thread, never the shared daemon's environment.
export function withCallerSession(command, env = process.env) {
  const id = harnessSessionId(env.CODEX_THREAD_ID);
  if (!id || !command || typeof command !== 'object' || Array.isArray(command) ||
      !['connect', 'connect_link', 'connect_persistent', 'resume_persistent'].includes(command.type)) return command;
  const args = command.arguments === undefined ? {} : command.arguments;
  if (!args || typeof args !== 'object' || Array.isArray(args)) return command;
  const harness = args.harness === undefined ? {} : args.harness;
  if (!harness || typeof harness !== 'object' || Array.isArray(harness) || harness.sessionId !== undefined || harness.sessionUrl !== undefined) return command;
  return { ...command, arguments: { ...args, harness: { ...harness, sessionId: id } } };
}
