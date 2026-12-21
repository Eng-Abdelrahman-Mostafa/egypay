/** Report file I/O used by the global setup and teardown (no vitest imports). */
import { mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { REPO } from './vectors.js';

export const IMPL_VERSION = '0.1.0';
export const FRAGMENTS = process.env.EGYPAY_FRAGMENTS ?? join(REPO, 'node', '.conformance');

interface Fragment {
  passed: string[];
  scenarios_passed: string[];
  failed: { id: string; message: string }[];
  operations?: string[];
}

/** Clear old fragments (global setup). */
export function clearFragments(): void {
  rmSync(FRAGMENTS, { recursive: true, force: true });
}

/** Merge the fragments into the report (global teardown). */
export function writeReport(specVersion: string): string {
  const path = process.env.EGYPAY_REPORT ?? join(REPO, 'node', 'conformance-report.json');
  const passed = new Set<string>();
  const scenarios = new Set<string>();
  const failed: { id: string; message: string }[] = [];
  let ops: string[] | undefined;
  let files: string[] = [];
  try {
    files = readdirSync(FRAGMENTS).filter((f) => f.endsWith('.json') && !f.startsWith('._'));
  } catch {
    files = [];
  }
  for (const f of files) {
    const frag = JSON.parse(readFileSync(join(FRAGMENTS, f), 'utf8')) as Fragment;
    frag.passed.forEach((id) => passed.add(id));
    frag.scenarios_passed.forEach((id) => scenarios.add(id));
    failed.push(...frag.failed);
    if (frag.operations) ops = frag.operations;
  }
  const report: Record<string, unknown> = {
    impl: 'node',
    impl_version: IMPL_VERSION,
    spec: specVersion,
    passed: [...passed].sort(),
    failed,
    scenarios_passed: [...scenarios].sort(),
  };
  if (ops) report.operations = ops;
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, JSON.stringify(report, null, 2) + '\n');
  return path;
}
