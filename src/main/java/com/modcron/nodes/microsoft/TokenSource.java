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
   * Called after Graph answered 401 or 403, before the call is tried once more: the next {@link
   * #accessToken} should be a current one, not one kept for the round (see {@link DeltaPoller}).
   */
  default void invalidate() {}
}
