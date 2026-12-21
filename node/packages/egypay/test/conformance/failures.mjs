// Print a conformance report's counts and failures: node test/conformance/failures.mjs [report.json] [id-prefix]
import { readFileSync } from 'node:fs';
const path = process.argv[2] ?? new URL('../../../../conformance-report.json', import.meta.url).pathname;
const prefix = process.argv[3] ?? '';
const r = JSON.parse(readFileSync(path, 'utf8'));
const passed = r.passed.filter((id) => id.startsWith(prefix));
const failed = r.failed.filter((f) => f.id.startsWith(prefix));
console.log(`passed ${passed.length}, failed ${failed.length}, scenarios ${r.scenarios_passed.length}`);
for (const f of failed) console.log(`\n✗ ${f.id}\n  ${f.message.slice(0, 1500)}`);
