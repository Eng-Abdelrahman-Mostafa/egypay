import { fileURLToPath } from 'node:url';

/** The package's stubs directory (config/egypay.stub). */
export const stubsRoot = fileURLToPath(new URL('../stubs/', import.meta.url));
