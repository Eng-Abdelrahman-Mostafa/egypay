/** `node ace configure @eng-abdelrahman-mostafa/egypay-adonis`: writes config/egypay.ts and registers the provider and commands. */
import type ConfigureCommand from '@adonisjs/core/commands/configure';
import { stubsRoot } from './stubs.js';

export async function configure(command: ConfigureCommand): Promise<void> {
  const codemods = await command.createCodemods();
  await codemods.makeUsingStub(stubsRoot, 'config/egypay.stub', {});
  await codemods.updateRcFile((rcFile) => {
    rcFile.addProvider('@eng-abdelrahman-mostafa/egypay-adonis/egypay_provider');
    rcFile.addCommand('@eng-abdelrahman-mostafa/egypay-adonis/commands');
  });
  await codemods.defineEnvVariables({ EGYPAY_DEFAULT: 'paymob', EGYPAY_MODE: 'sandbox' });
}
