// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.NodeError;

/** A setting that cannot be used as it is: only changing it helps, so trying again soon does not. */
final class BadSetting extends NodeError {
  private static final long serialVersionUID = 1L;

  BadSetting(String what) {
    super(what);
  }
}
