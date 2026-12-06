// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

/** Help texts the node types share. */
final class Help {
  private Help() {}

  static final String SERVICE =
      "The Microsoft 365 service to use: a signed-in account of your own registered app (see the"
          + " README). Create it first under services.";

  static final String RESULT_PATH =
      "Where the result is written. Must be under payload, or the payload itself.";
}
