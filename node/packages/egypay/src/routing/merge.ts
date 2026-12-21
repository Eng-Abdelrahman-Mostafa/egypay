/**
 * Layering merges central and tenant rules into one ordered list:
 *
 *   1. Central rules, every source: later sources replace earlier ones by id.
 *   2. The tenant's rules: replace unlocked central rules of the same id, or switch them off with
 *      {"id": "x", "enabled": false}; a tenant rule naming a locked central rule is ignored
 *      (locked_override_ignored).
 *   3. Order: (layer, -priority, source order, position), layer 0 = central locked, 1 = tenant,
 *      2 = central unlocked.
 *
 * A central layer marked locked as a whole (a settings row's own lock) locks every rule in it and
 * keeps tenants from adding rules at all.
 */
import { createHash } from 'node:crypto';
import { canonical, asObject, decodeRuleSet, enumOf, ruleSetJsonValue } from './rules_json.js';
import { UseSettingsRoute, newDefaultRoute, newRuleSet, ruleEntryId, type DefaultRoute, type Rule, type RuleSet } from './rules.js';

/** Whose rules a layer holds. */
export type LayerOwner = 'central' | 'tenant';

/** The platform's. */
export const OwnerCentral: LayerOwner = 'central';
/** The tenant's (only inside a tenant scope). */
export const OwnerTenant: LayerOwner = 'tenant';

/** The rules one source holds for one owner. */
export interface RuleLayer {
  owner: LayerOwner;
  /** The source's name (code, config, settings, database). */
  source: string;
  rules: RuleSet;
  /** Every rule in it is locked, and tenants can't add rules (central layers only). */
  locked: boolean;
}

/** A central layer. */
export function centralLayer(source: string, rules: RuleSet): RuleLayer {
  return { owner: OwnerCentral, source, rules, locked: false };
}

/** A tenant layer. */
export function tenantLayer(source: string, rules: RuleSet): RuleLayer {
  return { owner: OwnerTenant, source, rules, locked: false };
}

/** The layer, locked as a whole. */
export function layerWithLock(l: RuleLayer): RuleLayer {
  return { ...l, locked: true };
}

/** Reads a layer: owner, source and rules are required, locked defaults to false. */
export function ruleLayerFromValue(value: unknown): RuleLayer {
  const o = asObject(value, 'layer');
  const owner = enumOf(o, 'owner', [OwnerCentral, OwnerTenant]);
  const source = o.str('source');
  if (!o.has('rules')) throw new Error('layer: missing field `rules`');
  const rules = decodeRuleSet(o.m.rules);
  const locked = o.boolOr('locked', false);
  return { owner, source, rules, locked };
}

/** A rule in the merged order. */
export interface MergedRule {
  rule: Rule;
  /** 0 = central locked, 1 = tenant, 2 = central unlocked. */
  layer_rank: number;
  /** The source's index in the layer list. */
  source_order: number;
  /** The rule's index in its source. */
  position: number;
  /** The source's name. */
  source: string;
}

/** The merged, ordered rules and the default route. */
export interface MergedRules {
  /** In evaluation order. */
  rules: MergedRule[];
  default: DefaultRoute;
}

/** A note from merging or validation. */
export interface Diagnostic {
  /** The code (locked_override_ignored, duplicate_id, …). */
  code: string;
  /** The rule it concerns. */
  rule: string | null;
  /** A message for people. */
  message: string;
}

/** A diagnostic ('' rule: none). */
export function newDiagnostic(code: string, rule: string, message: string): Diagnostic {
  return { code, rule: rule === '' ? null : rule, message };
}

/** No rules at all and the 0.2 default route. */
export function mergedRulesIsLegacy(m: MergedRules): boolean {
  return m.rules.length === 0 && m.default.use === UseSettingsRoute && m.default.picker === null;
}

/** The merged rules as one rule set (for export and display). */
export function mergedRulesToRuleSet(m: MergedRules): RuleSet {
  const set = newRuleSet();
  for (const r of m.rules) set.rules.push({ rule: r.rule, patch: null });
  set.default = m.default;
  return set;
}

/** The rule set document with keys sorted, no white space, every integer as a string, defaults written out. */
export function mergedRulesCanonicalJson(m: MergedRules): string {
  return canonical(ruleSetJsonValue(mergedRulesToRuleSet(m)));
}

/** The SHA-256 of the canonical JSON, hex. */
export function mergedRulesHash(m: MergedRules): string {
  return createHash('sha256').update(Buffer.from(mergedRulesCanonicalJson(m), 'utf8')).digest('hex');
}

interface Slot {
  rule: Rule;
  locked: boolean;
  sourceOrder: number;
  position: number;
  source: string;
  tenant: boolean;
}

const cloneRule = (r: Rule): Rule => ({ ...r });

/** Merges layers (in source order) into one ordered list, with diagnostics. */
export function merge(layers: readonly RuleLayer[]): [MergedRules, Diagnostic[]] {
  const diagnostics: Diagnostic[] = [];
  const slots = new Map<string, Slot>();
  const order: string[] = [];
  let centralDefault: DefaultRoute | null = null;
  let tenantDefault: DefaultRoute | null = null;
  let centralLocked = false;
  for (const [sourceOrder, layer] of layers.entries()) {
    if (layer.owner !== OwnerCentral) continue;
    centralLocked = centralLocked || layer.locked;
    if (layer.rules.default) centralDefault = layer.rules.default;
    for (const [position, entry] of layer.rules.rules.entries()) {
      if (entry.rule) {
        const rule = cloneRule(entry.rule);
        if (!slots.has(rule.id)) order.push(rule.id);
        slots.set(rule.id, {
          rule,
          locked: rule.locked || layer.locked,
          sourceOrder,
          position,
          source: layer.source,
          tenant: false,
        });
      } else if (entry.patch) {
        const s = slots.get(entry.patch.id);
        if (s) s.rule.enabled = entry.patch.enabled;
      }
    }
  }
  for (const [sourceOrder, layer] of layers.entries()) {
    if (layer.owner !== OwnerTenant) continue;
    if (layer.rules.default && !centralLocked) tenantDefault = layer.rules.default;
    for (const [position, entry] of layer.rules.rules.entries()) {
      const id = ruleEntryId(entry);
      const existing = slots.get(id);
      if (existing && existing.locked && !existing.tenant) {
        diagnostics.push(
          newDiagnostic('locked_override_ignored', id, `rule \`${id}\` is locked centrally; the tenant's version is ignored`),
        );
        continue;
      }
      if (centralLocked) {
        diagnostics.push(newDiagnostic('locked_override_ignored', id, "the central rules are locked; tenants can't add rules"));
        continue;
      }
      if (entry.patch) {
        if (existing) existing.rule.enabled = entry.patch.enabled;
      } else if (entry.rule) {
        if (!existing) order.push(id);
        // locked means something on central rules only.
        const rule = { ...cloneRule(entry.rule), locked: false };
        slots.set(id, { rule, locked: false, sourceOrder, position, source: layer.source, tenant: true });
      }
    }
  }
  const rules: MergedRule[] = [];
  for (const id of order) {
    const s = slots.get(id);
    if (!s) continue;
    slots.delete(id);
    const rank = !s.tenant && s.locked ? 0 : s.tenant ? 1 : 2;
    const rule = s.tenant ? s.rule : { ...s.rule, locked: s.locked };
    rules.push({ rule, layer_rank: rank, source_order: s.sourceOrder, position: s.position, source: s.source });
  }
  rules.sort((a, b) => {
    if (a.layer_rank !== b.layer_rank) return a.layer_rank - b.layer_rank;
    if (a.rule.priority !== b.rule.priority) return a.rule.priority > b.rule.priority ? -1 : 1;
    if (a.source_order !== b.source_order) return a.source_order - b.source_order;
    return a.position - b.position;
  });
  const def: DefaultRoute = tenantDefault ?? centralDefault ?? newDefaultRoute();
  return [{ rules, default: def }, diagnostics];
}

/** Merges a single rule set as the only (central) layer. */
export function single(rules: RuleSet): MergedRules {
  return merge([centralLayer('code', rules)])[0];
}
