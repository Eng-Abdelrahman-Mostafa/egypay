package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.json.Json;

/**
 * One stored setting: its JSON value and, for a central value, whether tenants can't override it.
 */
public record Value(Json value, boolean locked) {}
