package io.github.engabdelrahmanmostafa.egypay.settings;

import java.util.ArrayList;
import java.util.List;

/**
 * How one settings group maps to a driver's config: which property fills which credential or
 * option, which are encrypted, and which properties hold the mode and whether the gateway is
 * enabled. No group or property name is hard-coded.
 */
public final class CredentialMap {
  enum Kind {
    OPTION,
    SECRET,
    ENCRYPTED,
    MAYBE_ENCRYPTED
  }

  record Field(String property, String key, Kind kind) {}

  private final String group;
  final List<Field> fields = new ArrayList<>();
  String modeProperty = "";
  String enabledProperty = "";
  String driverName = "";

  public CredentialMap(String group) {
    this.group = group;
  }

  private CredentialMap push(String key, String property, Kind kind) {
    fields.add(new Field(property, key, kind));
    return this;
  }

  /** Read driver option key from property (plain text). */
  public CredentialMap field(String key, String property) {
    return push(key, property, Kind.OPTION);
  }

  /** Read driver secret key from property, stored in plain text. */
  public CredentialMap secret(String key, String property) {
    return push(key, property, Kind.SECRET);
  }

  /**
   * Read driver secret key from property, stored encrypted; a value that doesn't decrypt is an
   * error.
   */
  public CredentialMap encrypted(String key, String property) {
    return push(key, property, Kind.ENCRYPTED);
  }

  /**
   * Read driver secret key from property, decrypted when it is a Crypt envelope, as is otherwise.
   */
  public CredentialMap maybeEncrypted(String key, String property) {
    return push(key, property, Kind.MAYBE_ENCRYPTED);
  }

  /** Read the mode from property (live/production/prod or test/sandbox/staging/testing). */
  public CredentialMap modeField(String property) {
    modeProperty = property;
    return this;
  }

  /** Read whether the gateway is enabled from property. */
  public CredentialMap enabledField(String property) {
    enabledProperty = property;
    return this;
  }

  /** Set the driver behind this config, when the config name isn't the driver's. */
  public CredentialMap driver(String driver) {
    driverName = driver;
    return this;
  }

  /** The settings group. */
  public String group() {
    return group;
  }
}
