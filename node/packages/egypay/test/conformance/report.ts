/**
 * Conformance report fragments. Every test file records what it proved into its own fragment
 * under node/.conformance/; the global teardown merges them into the report
 * (EGYPAY_REPORT, default node/conformance-report.json).
 */
import { onTestFinished } from 'vitest';
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { FRAGMENTS } from './report-io.js';

interface Fragment {
  passed: string[];
  scenarios_passed: string[];
  failed: { id: string; message: string }[];
  operations?: string[];
}

const fragment: Fragment = { passed: [], scenarios_passed: [], failed: [] };
let fragmentName = `${process.pid}-${Math.random().toString(36).slice(2)}`;

function flush(): void {
  mkdirSync(FRAGMENTS, { recursive: true });
  writeFileSync(join(FRAGMENTS, fragmentName + '.json'), JSON.stringify(fragment));
}

/** Name this file's fragment (default: random). */
export function fragmentFor(name: string): void {
  fragmentName = `${name}-${process.pid}`;
}

export function pass(id: string): void {
  fragment.passed.push(id);
  flush();
}

export function fail(id: string, message: string): void {
  fragment.failed.push({ id, message });
  flush();
}

export function operations(list: string[]): void {
  fragment.operations = [...list].sort();
  flush();
}

/**
 * Claim scenario ids for the running test: recorded when the test passes.
 */
export function scenario(...ids: string[]): void {
  onTestFinished((context) => {
    const state = context.task.result?.state;
    if (state === 'pass') {
      fragment.scenarios_passed.push(...ids);
      flush();
    }
  });
}

