package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.RuleLayer;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleSet;
import java.util.List;

/**
 * Where routing rules come from. rules returns the layers it holds for owner (the central
 * application, or one tenant's own).
 */
public interface RulesSource {
  List<RuleLayer> rules(Ctx ctx, String owner);

  /** code, config, settings or database. */
  String name();

  /** rules reads egypay's own tables, so it runs with the owner's storage bound. */
  boolean usesStorage();

  /** The layer of rules for owner. */
  static RuleLayer layerFor(String owner, String source, RuleSet rules) {
    return owner.equals(Tenancy.CENTRAL_OWNER)
        ? Merge.centralLayer(source, rules)
        : Merge.tenantLayer(source, rules);
  }
}
