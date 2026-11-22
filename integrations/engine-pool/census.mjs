import fs from 'node:fs/promises';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
const exec = promisify(execFile);

// Linux start ticks fence identity, including zombies (which are NOT physically cleaned).
// Darwin supports real local synthetic tests only, never native Linux qualification.
export async function census() {
  if (process.platform === 'linux') {
    const rows = [];
    for (const name of await fs.readdir('/proc')) {
      if (!/^\d+$/.test(name)) continue;
      try {
        const stat = await fs.readFile(`/proc/${name}/stat`, 'utf8');
        const fields = stat.slice(stat.lastIndexOf(')') + 2).trim().split(/\s+/);
        rows.push({ pid: Number(name), ppid: Number(fields[1]), group: Number(fields[2]),
          birth: fields[19], state: fields[0] });
      } catch (error) { if (!['ENOENT', 'ESRCH'].includes(error.code)) throw error; }
    }
    return rows;
  }
  if (process.platform !== 'darwin') throw new Error('UNSUPPORTED_CENSUS');
  const { stdout } = await exec('/bin/ps', ['-axo', 'pid=,ppid=,pgid=,lstart=,stat='],
    { encoding: 'utf8', maxBuffer: 4 * 1024 * 1024, timeout: 2000 });
  return stdout.trim().split('\n').filter(Boolean).map(line => {
    const match = line.trim().match(/^(\d+)\s+(\d+)\s+(\d+)\s+(.{24})\s+(\S+)$/);
    if (!match) throw new Error('CENSUS_PARSE');
    return { pid: Number(match[1]), ppid: Number(match[2]), group: Number(match[3]), birth: match[4], state: match[5] };
  });
}
export const identity = row => `${row.pid}:${row.birth}`;
export function descendants(rows, roots) {
  const found = new Set(roots);
  let changed = true;
  while (changed) {
    changed = false;
    for (const row of rows) if (found.has(row.ppid) && !found.has(row.pid)) {
      found.add(row.pid); changed = true;
    }
  }
  return rows.filter(row => found.has(row.pid));
}
