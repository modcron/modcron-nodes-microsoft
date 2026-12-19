// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.Attachment;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeMemory;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The files one message gets from Microsoft 365 as attachments, read under the node's working memory: room
 * for a file is reserved before it is read, the file is read into that room, and the attachment is
 * made from it without a copy ({@link MemoryLease#attachment}). The files of one message are bounded by
 * working memory alone: a file for which there is no room is refused in words that say how much
 * the message's attachments hold already.
 *
 * <p>A file of known length is read into one array of that length. A file of unknown length is
 * read a step at a time, each step counted as it comes, then joined: twice its length is counted
 * for the moment of the join. Only the first file of a message may wait for room (up to the call's
 * time limit; a simulated node does not wait), as the node holds none then; a later one gets its
 * room at once or is refused in words. Not for use by two threads at once; close it when done
 * (try-with-resources).
 */
final class Downloads implements AutoCloseable {
  /** How much of a file of unknown length is read, and counted, at a time. */
  static final int STEP = 1024 * 1024;

  private final NodeMemory memory;
  private final boolean simulating;
  private long attached;
  private MemoryLease lease;

  /** For the files of one message. */
  Downloads(NodeMemory memory, boolean simulating) {
    this.memory = memory;
    this.simulating = simulating;
  }

  /**
   * Reads one file of {@code length} bytes (-1: not said) of at most {@code cap}, into room
   * reserved for it first. What an earlier read held and never attached (a try that broke off) is
   * given back first.
   *
   * @throws GraphClient.TooLarge in words if the file is larger than {@code cap}
   * @throws NodeError in words if there is no room for it while the message holds files already
   * @throws com.modcron.node.Overloaded in the server's words if there is no room for it
   * @throws AnswerEnded if the answer ends before the length it said
   */
  byte[] read(InputStream in, long length, long cap, Duration wait)
      throws IOException, NodeError {
    giveBack();
    if (length > cap) {
      throw new GraphClient.TooLarge("The answer is larger than " + megabytes(cap));
    }
    if (length >= 0) {
      reserve(length, wait);
      byte[] data = new byte[(int) length];
      int got = in.readNBytes(data, 0, data.length);
      if (got < length) {
        throw new AnswerEnded(got, length);
      }
      return data;
    }
    reserve(STEP, wait);
    List<byte[]> steps = new ArrayList<>();
    long read = 0;
    while (true) {
      byte[] step = in.readNBytes(STEP);
      read += step.length;
      if (read > cap) {
        throw new GraphClient.TooLarge("The answer is larger than " + megabytes(cap));
      }
      if (!steps.isEmpty() && step.length > 0) {
        grow(step.length);
      }
      if (step.length > 0) {
        steps.add(step);
      }
      if (step.length < STEP) {
        break;
      }
    }
    if (steps.size() == 1) {
      return steps.getFirst();
    }
    grow(read); // the joined array beside the steps
    byte[] data = new byte[(int) read];
    int at = 0;
    for (byte[] s : steps) {
      System.arraycopy(s, 0, data, at, s.length);
      at += s.length;
    }
    return data;
  }

  /**
   * The message with the file just read as an attachment, without a copy: the bytes are given up
   * (never change them after) and the room held for them passes to the message. On a host without
   * a server (a hand-written test host) it is a plain attachment, copied onto the message.
   */
  Message attach(Message message, String name, String contentType, byte[] bytes) {
    Message out;
    if (lease == null) {
      out = message.withAttachment(name, contentType, bytes);
    } else {
      Attachment a;
      try {
        a = lease.attachment(name, contentType, bytes);
        out = message.withAttachment(a);
      } catch (UnsupportedOperationException noServer) {
        out = message.withAttachment(name, contentType, bytes);
      }
    }
    attached += bytes.length;
    giveBack();
    return out;
  }

  private void reserve(long bytes, Duration wait) throws NodeError {
    long estimate = MemoryEstimate.bytes(bytes);
    try {
      lease = memory.reserve(estimate);
    } catch (com.modcron.node.Overloaded noRoomNow) {
      if (attached > 0) {
        throw full(noRoomNow); // the message already holds files: never wait while holding
      }
      if (simulating) {
        throw noRoomNow;
      }
      lease = memory.reserve(estimate, wait);
    }
  }

  /** Grows the room held for the file being read by {@code bytes}. */
  private void grow(long bytes) throws NodeError {
    try {
      lease.grow(MemoryEstimate.bytes(bytes));
    } catch (com.modcron.node.Overloaded noRoom) {
      if (attached > 0) {
        throw full(noRoom);
      }
      throw noRoom;
    }
  }

  /**
   * No room for another file of a message that holds some already: how much they hold, and the
   * server's words on what was free.
   */
  private NodeError full(com.modcron.node.Overloaded noRoom) {
    return new NodeError(
        "No working memory for another file now: this message's attachments already hold "
            + size(attached)
            + ". "
            + noRoom.getMessage());
  }

  private void giveBack() {
    if (lease != null) {
      lease.close();
      lease = null;
    }
  }

  @Override
  public void close() {
    giveBack();
  }

  /** A size in words: exact bytes below 1 KB, else KB, MB or GB with one decimal ("30.0 MB"). */
  static String size(long bytes) {
    if (bytes < 1024) {
      return String.format(Locale.ROOT, "%,d bytes", bytes);
    }
    int unit = 0;
    double scale = 1024;
    while (bytes / scale >= 1024 && unit < 2) {
      scale *= 1024;
      unit++;
    }
    return String.format(
        Locale.ROOT, "%.1f %s", bytes / scale, new String[] {"KB", "MB", "GB"}[unit]);
  }

  /** A whole number of MB as "50 MB", else bytes. */
  static String megabytes(long bytes) {
    if (bytes % (1024 * 1024) == 0) {
      return bytes / (1024 * 1024) + " MB";
    }
    return String.format(Locale.ROOT, "%,d bytes", bytes);
  }

  /**
   * Two sizes in words, "812 of the 4,096 bytes" or "12.3 MB of the 50.0 MB": exact bytes below 1
   * KB, else KB, MB or GB with one decimal, the unit of the larger one for both.
   */
  static String sizes(long part, long whole) {
    if (whole < 1024) {
      return String.format(Locale.ROOT, "%,d of the %,d bytes", part, whole)
          .replace(" of the 1 bytes", " of the 1 byte");
    }
    int unit = 0;
    double scale = 1024;
    while (whole / scale >= 1024 && unit < 2) {
      scale *= 1024;
      unit++;
    }
    String name = new String[] {"KB", "MB", "GB"}[unit];
    return String.format(
        Locale.ROOT, "%.1f %s of the %.1f %s", part / scale, name, whole / scale, name);
  }

  /** The answer ended before the length it said: the connection broke off. */
  static final class AnswerEnded extends IOException {
    private static final long serialVersionUID = 1L;

    AnswerEnded(long got, long announced) {
      super("the answer ended after " + sizes(got, announced) + " it announced");
    }
  }
}
