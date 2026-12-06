// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.NodeError;

/**
 * Graph's answer was larger than the most the client reads ({@link GraphClient#MAX_ANSWER_BYTES}
 * for JSON). Asking again for the same thing gets the same answer, so a caller that can ask for
 * less (a smaller page) does that, and one that cannot must not just try again later.
 */
final class AnswerTooLarge extends NodeError {
  private static final long serialVersionUID = 1L;

  AnswerTooLarge(String what, Throwable cause) {
    super(what, cause);
  }
}
