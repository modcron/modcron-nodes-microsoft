// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on the smallest server (a 128 MB heap, working memory as a server sizes it),
 * Microsoft Files' download, which puts the file on the message as an attachment: a file of the 50
 * MB a download may be, alone and two at once, given at once or by a redirect to storage, ends in
 * the file or in words, never an exit; one of 30 MB is delivered whole. And
 * Microsoft Mail's get-attachment of every attachment of a mail (7 MB each, near the most one
 * Graph answer carries): ten on a 1 GB heap are all attached; at 128 MB a later one with no room
 * is refused in words, never an exit. Each runs in a JVM of its
 * own ({@link DownloadsAtTheLimit}), on the image's collector for that heap.
 */
class LimitTest {
  @Test
  void oneDownloadOfFiftyMegabytesOnA128MbHeapEndsInTheFileOrWords() throws Exception {
    run("direct", "a", "either");
  }

  @Test
  void twoDownloadsOfFiftyMegabytesAtOnceOnA128MbHeapEndInTheFileOrWords() throws Exception {
    run("direct", "a,b", "either");
  }

  @Test
  void twoRedirectedDownloadsOfFiftyMegabytesAtOnceOnA128MbHeapEndInTheFileOrWords()
      throws Exception {
    run("redirect", "a,b", "either");
  }

  @Test
  void twoDownloadsOfThirtyMegabytesAtOnceOnA128MbHeapEndInTheFileOrWords() throws Exception {
    run("redirect", "a,b", "either", "30");
  }

  @Test
  void aDownloadOfThirtyMegabytesOnA128MbHeapIsTheFile() throws Exception {
    run("redirect", "a", "file", "30");
  }

  // Microsoft Mail's get-attachment of every attachment of a mail: each is read into working
  // memory reserved for it first and attached without a copy; a mail's attachments are bounded
  // by working memory, a later one with no room refused in words.

  @Test
  void aMailsTenAttachmentsOfSevenMegabytesOnA128MbHeapEndInThemOrWords() throws Exception {
    mail("a", "10", "7", "words:No working memory for another attachment now");
  }

  @Test
  void twoMailsOfThreeAttachmentsOfSevenMegabytesAtOnceOnA128MbHeapEndInThemOrWords()
      throws Exception {
    mail("a,b", "3", "7", "either");
  }

  @Test
  void aMailsTwoAttachmentsOfSevenMegabytesOnA128MbHeapAreBothAttached() throws Exception {
    mail("a", "2", "7", "file");
  }

  @Test
  void aMailsTenAttachmentsOfSevenMegabytesOnA1GbHeapAreAllAttached() throws Exception {
    onAHeapOf("-Xmx1g", MailAttachmentsAtTheLimit.class, "a", "10", "7", "file");
  }

  static void mail(String... args) throws Exception {
    SmallHeap.Result r = SmallHeap.run(MailAttachmentsAtTheLimit.class, args);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  static void run(String... args) throws Exception {
    SmallHeap.Result r = SmallHeap.run(DownloadsAtTheLimit.class, args);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
  /**
   * The same in a JVM of a large heap ({@code heap}, such as {@code -Xmx1g}), with the collector
   * the image runs at that heap ({@code ServerJvm.collectorFor}).
   */
  static void onAHeapOf(String heap, Class<?> main, String... args) throws Exception {
    java.util.List<String> command = new java.util.ArrayList<>();
    command.add(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add(heap);
    command.addAll(
        com.modcron.testing.ServerJvm.collectorFor(com.modcron.testing.ServerJvm.heapOf(heap)));
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(main.getName());
    command.addAll(java.util.List.of(args));
    Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
    String out;
    try (java.io.InputStream in = p.getInputStream()) {
      out = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    } finally {
      if (!p.waitFor(300, java.util.concurrent.TimeUnit.SECONDS)) {
        p.destroyForcibly();
      }
    }
    System.out.println(out);
    assertThat(out).doesNotContain("OutOfMemoryError");
    assertThat(p.exitValue()).as(out).isZero();
  }
}
