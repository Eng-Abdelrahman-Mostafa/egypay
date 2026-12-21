/** Port of go/scenarios_pipeline_test.go. */
import { describe, it } from 'vitest';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, settles } from './helpers.js';

describe('pipeline scenarios', () => {
  it('S-PIPE-001 Paymob', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-001');
    await settles('paymob', null);
  });

  it('S-PIPE-002 Paymob legacy', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-002');
    await settles('paymob_legacy', { integration_ids: 'card=4097558', iframe_id: '830123' });
  });

  it('S-PIPE-003 Fawry', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-003');
    await settles('fawry', null);
  });

  it('S-PIPE-004 Kashier', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-004');
    await settles('kashier', null);
  });
});
