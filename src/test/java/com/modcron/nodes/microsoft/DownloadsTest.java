// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeError;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** The files of one message, read under working memory (on a host that counts none here). */
class DownloadsTest {
  static final Duration WAIT = Duration.ofSeconds(1);

  static Downloads downloads(long total) {
    return new Downloads(NodeMemory.UNCOUNTED, false);
  }

  @Test
  void aFileOfTheLengthItSaysIsReadWhole() throws Exception {
    try (Downloads d = downloads(100)) {
      assertThat(d.read(new ByteArrayInputStream(new byte[10]), 10, 50, WAIT)).hasSize(10);
    }
  }

  @Test
  void anAnswerThatEndsBeforeTheLengthItSaidIsToldInWords() {
    try (Downloads d = downloads(100)) {
      assertThatThrownBy(() -> d.read(new ByteArrayInputStream(new byte[3]), 10, 50, WAIT))
          .isInstanceOf(Downloads.AnswerEnded.class)
          .hasMessage("the answer ended after 3 of the 10 bytes it announced");
    }
    try (Downloads d = downloads(100L << 20)) {
      assertThatThrownBy(
              () ->
                  d.read(new ByteArrayInputStream(new byte[(int) (12.3 * (1 << 20))]), 50L << 20,
                      50L << 20, WAIT))
          .hasMessage("the answer ended after 12.3 MB of the 50.0 MB it announced");
    }
  }

  @Test
  void aFileOfUnknownLengthIsReadInStepsAndJoined() throws Exception {
    int n = Downloads.STEP * 2 + 5;
    byte[] sent = new byte[n];
    sent[n - 1] = 7;
    try (Downloads d = downloads(10L << 20)) {
      byte[] got = d.read(new ByteArrayInputStream(sent), -1, 10L << 20, WAIT);
      assertThat(got).isEqualTo(sent);
    }
  }

  @Test
  void aFileOverTheCapIsRefusedInWordsWhetherItSaysItsLengthOrNot() {
    try (Downloads d = downloads(100L << 20)) {
      assertThatThrownBy(() -> d.read(new ByteArrayInputStream(new byte[0]), (2L << 20) + 1,
              2L << 20, WAIT))
          .isInstanceOf(GraphClient.TooLarge.class)
          .hasMessage("The answer is larger than 2 MB");
      assertThatThrownBy(
              () -> d.read(new ByteArrayInputStream(new byte[(3 << 20)]), -1, 2L << 20, WAIT))
          .isInstanceOf(GraphClient.TooLarge.class)
          .hasMessage("The answer is larger than 2 MB");
    }
  }

  /** Working memory that gives one reservation and refuses every later one or growth. */
  static NodeMemory oneReservation() {
    return new NodeMemory() {
      int given;

      @Override
      public MemoryLease reserve(long bytes) {
        if (given++ > 0) {
          throw new Overloaded("Working memory is full: 2.0 MB of 16.0 MB free");
        }
        return NodeMemory.UNCOUNTED.reserve(bytes);
      }

      @Override
      public MemoryLease reserve(long bytes, Duration wait) {
        return reserve(bytes);
      }
    };
  }

  @Test
  void anotherFileWithNoRoomIsRefusedInWordsThatSayWhatTheMessageHolds() throws Exception {
    try (Downloads d = new Downloads(oneReservation(), false)) {
      byte[] first = d.read(new ByteArrayInputStream(new byte[6 << 20]), 6L << 20, 50L << 20, WAIT);
      d.attach(TestMessage.of("{}"), "a", "application/octet-stream", first);
      assertThatThrownBy(
              () -> d.read(new ByteArrayInputStream(new byte[6 << 20]), 6L << 20, 50L << 20, WAIT))
          .isInstanceOf(NodeError.class)
          .hasMessage(
              "No working memory for another file now: this message's attachments already hold"
                  + " 6.0 MB. Working memory is full: 2.0 MB of 16.0 MB free");
    }
  }

  @Test
  void theFirstFileWithNoRoomIsTheServersOwnRefusal() {
    NodeMemory none = oneReservation();
    none.reserve(1);
    try (Downloads d = new Downloads(none, true)) {
      assertThatThrownBy(() -> d.read(new ByteArrayInputStream(new byte[10]), 10, 50, WAIT))
          .isInstanceOf(Overloaded.class);
    }
  }

  @Test
  void onAHostWithoutAServerTheAttachmentIsAPlainOne() throws Exception {
    try (Downloads d = downloads(100)) {
      byte[] b = d.read(new ByteArrayInputStream(new byte[] {1, 2, 3}), 3, 50, WAIT);
      var m = d.attach(TestMessage.of("{}"), "f.bin", "application/octet-stream", b);
      assertThat(m.attachments().get("f.bin").copyBytes()).containsExactly(1, 2, 3);
    }
  }
}
