import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { clearFragments, writeReport } from './report-io.js';
import { SPEC } from './vectors.js';

export function setup(): void {
  clearFragments();
}

export function teardown(): void {
  const path = writeReport(readFileSync(join(SPEC, 'SPEC_VERSION'), 'utf8').trim());
  console.log(`conformance report: ${path}`);
}
