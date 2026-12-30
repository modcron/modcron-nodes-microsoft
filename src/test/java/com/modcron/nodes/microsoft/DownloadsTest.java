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

  /** Larger arrays take up to twice their size on the server's heap. */
  @Test
  void aFileOfUnknownLengthIsCountedInPiecesOfAtMost256Kb() throws Exception {
    var asks = new java.util.ArrayList<Long>();
    var memory =
        new NodeMemory() {
          @Override
          public com.modcron.node.MemoryLease reserve(long bytes) {
            asks.add(bytes);
            return new com.modcron.node.MemoryLease() {
              @Override
              public long bytes() {
                return bytes;
              }

              @Override
              public void grow(long more) {
                asks.add(more);
              }

              @Override
              public com.modcron.node.Attachment attachment(String n, String t, byte[] b) {
                throw new UnsupportedOperationException();
              }

              @Override
              public void close() {}
            };
          }

          @Override
          public com.modcron.node.MemoryLease reserve(long bytes, java.time.Duration wait) {
            return reserve(bytes);
          }
        };
    int size = 2 * 1024 * 1024;
    try (var downloads = new Downloads(memory, false)) {
      var file = new java.io.ByteArrayInputStream(new byte[size]);
      assertThat(downloads.read(file, -1, 50L * 1024 * 1024, java.time.Duration.ZERO)).hasSize(size);
    }
    // the one large ask is the joined array
    assertThat(asks)
        .filteredOn(ask -> ask > com.modcron.node.MemoryEstimate.bytes(256 * 1024))
        .containsExactly(com.modcron.node.MemoryEstimate.bytes(size));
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
              "No working memory for another attachment now: this message already holds 6.0 MB"
                  + " of attachments. Working memory is full: 2.0 MB of 16.0 MB free");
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

  static ByteArrayInputStream answer(String json) {
    return new ByteArrayInputStream(json.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
  }

  @Test
  void graphsBase64IsDecodedAndTheOtherTextFieldsKept() throws Exception {
    byte[] sent = {(byte) 0xfb, (byte) 0xff, 1, 2};
    String json =
        "{\"id\":\"a1\",\"name\":\"r.pdf\",\"size\":9,\"x\":[1,{\"y\":2}],\"contentBytes\":\""
            + java.util.Base64.getEncoder().encodeToString(sent)
            + "\"}";
    java.util.Map<String, String> fields = new java.util.HashMap<>();
    try (Downloads d = downloads(100)) {
      assertThat(d.readBase64(answer(json), json.length(), 1000, "contentBytes", 9, fields, WAIT))
          .isEqualTo(sent);
    }
    assertThat(fields).containsEntry("id", "a1").containsEntry("name", "r.pdf");
  }

  @Test
  void anAttachmentWithoutBytesIsNull() throws Exception {
    String json = "{\"id\":\"a1\",\"@odata.type\":\"#microsoft.graph.itemAttachment\"}";
    try (Downloads d = downloads(100)) {
      assertThat(
              d.readBase64(
                  answer(json), json.length(), 1000, "contentBytes", 0, new java.util.HashMap<>(),
                  WAIT))
          .isNull();
    }
  }

  @Test
  void anAnswerOverTheCapIsRefusedInTheWordsOfARead() {
    String json = "{\"contentBytes\":\"" + "A".repeat(4000) + "\"}";
    try (Downloads d = downloads(100_000)) {
      assertThatThrownBy(
              () ->
                  d.readBase64(
                      answer(json), -1, 1000, "contentBytes", 3000, new java.util.HashMap<>(),
                      WAIT))
          .isInstanceOf(GraphClient.TooLarge.class)
          .hasMessage("The answer is larger than 1,000 bytes");
    }
  }

  /** Working memory that gives everything and notes the most it held at once. */
  static final class Counting implements NodeMemory {
    long held;
    long peak;

    @Override
    public MemoryLease reserve(long bytes) {
      add(bytes);
      long[] mine = {bytes};
      return new MemoryLease() {
        @Override
        public long bytes() {
          return mine[0];
        }

        @Override
        public void grow(long more) {
          mine[0] += more;
          add(more);
        }

        @Override
        public com.modcron.node.Attachment attachment(String name, String type, byte[] b) {
          throw new UnsupportedOperationException("no server");
        }

        @Override
        public void close() {
          held -= mine[0];
          mine[0] = 0;
        }
      };
    }

    @Override
    public MemoryLease reserve(long bytes, Duration wait) {
      return reserve(bytes);
    }

    void add(long bytes) {
      held += bytes;
      peak = Math.max(peak, held);
    }
  }

  /**
   * A file of unknown length is read in steps and joined: for the moment of the join the steps and
   * the joined array are both held, so twice its length is counted, and all of it is given back
   * when the read ends.
   */
  @Test
  void aFileOfUnknownLengthCountsTwiceItsLengthForTheJoin() throws Exception {
    int n = Downloads.STEP * 3 + 5;
    Counting memory = new Counting();
    try (Downloads d = new Downloads(memory, false)) {
      assertThat(d.read(new ByteArrayInputStream(new byte[n]), -1, 10L << 20, WAIT)).hasSize(n);
      assertThat(memory.peak).isGreaterThanOrEqualTo(2L * n);
    }
    assertThat(memory.held).isZero();
  }

  /**
   * A mail attachment whose size Graph does not give gets room for three quarters of its answer;
   * what it decodes to is less, and the shorter copy is counted beside the first array.
   */
  @Test
  void anAttachmentOfUnknownSizeCountsItsShorterCopy() throws Exception {
    byte[] sent = new byte[300_000];
    String json =
        "{\"contentBytes\":\""
            + java.util.Base64.getEncoder().encodeToString(sent)
            + "\",\"name\":\""
            + "y".repeat(100_000)
            + "\"}";
    Counting memory = new Counting();
    try (Downloads d = new Downloads(memory, false)) {
      long room = (long) json.length() / 4 * 3 + 3;
      assertThat(
              d.readBase64(
                  answer(json), json.length(), 10L << 20, "contentBytes", 0,
                  new java.util.HashMap<>(), WAIT))
          .hasSize(sent.length);
      assertThat(memory.peak).isGreaterThanOrEqualTo(room + sent.length);
    }
    assertThat(memory.held).isZero();
  }
}
