// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

/** An error answer from Microsoft Graph, with the status, the error code and message it carried. */
final class GraphException extends Exception {
  private final int status;
  private final String code;
  private final String requestId;

  private final transient java.time.Duration retryAfter;

  GraphException(int status, String code, String message, String requestId) {
    this(status, code, message, requestId, null);
  }

  GraphException(
      int status, String code, String message, String requestId, java.time.Duration retryAfter) {
    super(message);
    this.retryAfter = retryAfter;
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

  /** How long Graph asked to be left alone, or null. */
  java.time.Duration retryAfter() {
    return retryAfter;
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
