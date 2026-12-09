// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.NodeError;

/**
 * Where a node gets a current access token for Microsoft Graph. The engine refreshes tokens; a node
 * only asks. Behind this interface so the plugin can be tested without the engine's services.
 */
interface TokenSource {
  /** A token that is valid now. */
  String accessToken() throws NodeError;

  /**
   * Called after Graph refused the token, before the call is tried once more (see {@link
   * GraphClient}): the next {@link #accessToken} should be a current one, not one kept for the
   * round (see {@link DeltaPoller}). A processing node's source asks the server on every call
   * anyway, so for it this does nothing: the one more try is signed with the server's current
   * token, which is a new one only if the server renewed it meanwhile (Node API 0.7 has no way to
   * ask the server to renew it).
   */
  default void invalidate() {}

  /**
   * Whether a 403 may be fixed by a current token, so the call is worth one more try after {@link
   * #invalidate}. False for a processing node: a 403 means the account lacks the right or the
   * permission, which no token renewal gives it, so the call (a send included) is not repeated.
   * True for a trigger's round token, which signs a whole round with the token its account was
   * checked with: the server's current token may be another account's, which the trigger must find
   * out ({@link DeltaPoller}).
   */
  default boolean mayRenewForAccessDenied() {
    return false;
  }
}
