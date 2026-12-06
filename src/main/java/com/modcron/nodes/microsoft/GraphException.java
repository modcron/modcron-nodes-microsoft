// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

/** An error answer from Microsoft Graph, with the status, the error code and message it carried. */
final class GraphException extends Exception {
  private final int status;
  private final String code;
  private final String requestId;

  GraphException(int status, String code, String message, String requestId) {
    super(message);
    this.status = status;
    this.code = code;
    this.requestId = requestId;
  }

  int status() {
    return status;
  }

  /** Graph's error code, such as {@code ErrorItemNotFound}; empty if the answer had none. */
  String code() {
    return code;
  }

  String requestId() {
    return requestId;
  }

  /** Text for the error record: the status, code and message Graph gave. */
  String describe() {
    return "Graph answered "
        + status
        + (code == null || code.isEmpty() ? "" : " " + code)
        + ": "
        + getMessage();
  }
}
