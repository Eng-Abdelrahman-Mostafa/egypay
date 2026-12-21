import { defineConfig } from '@adonisjs/core/bodyparser';

// The default parsers: JSON and form bodies are parsed before egypay's routes run.
export default defineConfig({
  allowedMethods: ['POST', 'PUT', 'PATCH', 'DELETE'],
  form: { convertEmptyStringsToNull: true, types: ['application/x-www-form-urlencoded'] },
  json: { convertEmptyStringsToNull: true, types: ['application/json', 'application/json-patch+json', 'application/vnd.api+json', 'application/csp-report'] },
  multipart: { autoProcess: true, convertEmptyStringsToNull: true, processManually: [], limit: '20mb', types: ['multipart/form-data'] },
});
