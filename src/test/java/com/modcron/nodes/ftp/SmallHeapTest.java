// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The FTP nodes at the smallest heap a server is supported with (128 MB), in a JVM of its own that
 * ends at once if it runs out of memory: two nodes at once with their default settings. Each
 * answer is a result or a refusal in words; the JVM never exits for want of memory.
 */
class SmallHeapTest {
  static List<String> run(String kind, int answers, int minutes, int heapMb) throws Exception {
    String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
    Process p =
        new ProcessBuilder(
                List.of(java, "-Xmx" + heapMb + "m", "-XX:+ExitOnOutOfMemoryError", "-cp", System.getProperty("java.class.path"), SmallHeapMain.class.getName(), kind, "" + heapMb))
            .redirectErrorStream(true)
            .start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(p.waitFor(minutes, TimeUnit.MINUTES)).as("finished").isTrue();
    assertThat(p.exitValue()).as(kind + ", two at once at " + heapMb + " MB: exit code; output:\n" + out).isZero();
    assertThat(out).contains("answers: " + answers);
    List<String> lines = out.lines().filter(l -> !l.startsWith("answers: ") && (l.equals("read") || l.equals("once each") || l.startsWith("sent ") || l.equals("put") || l.equals("drained") || l.startsWith("refused: ") || l.startsWith("wrong") || l.startsWith("short"))).toList();
    System.out.println("SMALLHEAP " + kind + ": " + lines);
    return lines;
  }

  @Test
  void twoGetsIntoAnAttachmentAtTheSixteenMbDefaultAt512MbReadOrRefuseInWords() throws Exception {
    List<String> lines = run("get", 2, 4, 512);
    assertThat(lines).hasSize(2);
    assertThat(lines).contains("read");
    for (String l : lines) {
      assertThat(l).satisfiesAnyOf(x -> assertThat(x).isEqualTo("read"), x -> assertThat(x).startsWith("refused: ").contains("memory"));
    }
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void twoGetsIntoAnAttachmentAtTheSixteenMibDefaultAt128MbReadOrRefuseInWords() throws Exception {
    List<String> lines = run("get", 2, 4, 128);
    assertThat(lines).hasSize(2);
    assertThat(lines).contains("read");
    for (String l : lines) {
      assertThat(l).satisfiesAnyOf(x -> assertThat(x).isEqualTo("read"), x -> assertThat(x).startsWith("refused: ").contains("memory"));
    }
  }

  @Test
  void twoFtpInNodesDownloadingTheDefaultLargestFileAt512MbEachDeliverItOnce() throws Exception {
    List<String> lines = run("in", 2, 4, 512);
    assertThat(lines).containsExactly("read", "read", "once each");
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void twoFtpInNodesDownloadingTheDefaultLargestFileAt128MbEachDeliverItOnce() throws Exception {
    List<String> lines = run("in", 2, 4, 128);
    assertThat(lines).containsExactly("read", "read", "once each");
  }

  @Test
  void twoStreamsOf192MbPutAtOnceAndReadBackAtOnceAt512MbAreWholeAndNeverHeldWhole() throws Exception {
    List<String> lines = run("streams", 4, 10, 512);
    assertThat(lines).containsExactly("put", "put", "drained", "drained");
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void twoStreamsOf192MibPutAtOnceAndReadBackAtOnceAt128MbAreWholeAndNeverHeldWhole() throws Exception {
    List<String> lines = run("streams", 4, 10, 128);
    assertThat(lines).containsExactly("put", "put", "drained", "drained");
  }
}
