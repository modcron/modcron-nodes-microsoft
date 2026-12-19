// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on the smallest server (a 128 MB heap, working memory as a server sizes it),
 * Microsoft Files' download, which puts the file on the message as an attachment: a file of the 50
 * MB a download may be, alone and two at once, given at once or by a redirect to storage, ends in
 * the file or in words, never an exit; one of 30 MB is delivered whole. Each runs in a JVM of its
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

  static void run(String... args) throws Exception {
    SmallHeap.Result r = SmallHeap.run(DownloadsAtTheLimit.class, args);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
