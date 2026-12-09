// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static com.modcron.nodes.ftp.Nodes.cfg;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.testing.NodeHarness;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** One pool of connections per service's settings: shared, bounded, kept while idle, closed when unused. */
class PoolTest {
  static final Duration WAIT = Duration.ofSeconds(30);

  static FtpService service(Stub stub, int idle, int most) {
    return new FtpService("127.0.0.1", stub.port(), "u", "pw", Settings.PLAIN, 3, idle, most, null);
  }

  /** A node's start runs on its worker: wait until the pools are as many as the test expects. */
  static void awaitPools(int n) throws Exception {
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (Pool.pools() != n && System.nanoTime() < end) Thread.sleep(20);
    assertThat(Pool.pools()).isEqualTo(n);
  }

  @Test
  void nodesWithTheSameSettingsShareOnePoolAndReuseItsConnection() throws Exception {
    try (Stub stub = new Stub()) {
      FtpService svc = service(stub, 30, 3);
      try (NodeHarness a = Nodes.of(FtpDeleteRename.class, svc, cfg("path", "/a"));
          NodeHarness b = Nodes.of(FtpDeleteRename.class, svc, cfg("path", "/b"))) {
        awaitPools(1);
        a.send("{}");
        a.next("out", WAIT);
        b.send("{}");
        b.next("out", WAIT);
        a.send("{}");
        a.next("out", WAIT);
        assertThat(stub.connections.get()).as("one connection served the three deletes").isEqualTo(1);
        assertThat(stub.count("DELE")).isEqualTo(3);
        assertThat(Pool.openFor(Settings.of(svc))).isEqualTo(1);
      }
    }
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (Pool.pools() != 0 && System.nanoTime() < end) Thread.sleep(20);
    assertThat(Pool.pools()).as("the pool goes with its last node").isZero();
  }

  @Test
  void aServiceWithOtherSettingsGetsAPoolOfItsOwn() throws Exception {
    try (Stub stub = new Stub()) {
      try (NodeHarness a = Nodes.of(FtpDeleteRename.class, service(stub, 30, 3), cfg("path", "/a"));
          NodeHarness b = Nodes.of(FtpDeleteRename.class, service(stub, 31, 3), cfg("path", "/b"))) {
        awaitPools(2);
      }
    }
  }

  @Test
  void theMostConnectionsAreNeverExceededAndTheNextWaitsItsTurn() throws Exception {
    try (Stub stub = new Stub()) {
      Settings s = Settings.of(service(stub, 30, 2));
      Pool pool = Pool.attach(s);
      try {
        Session one = pool.borrow(Duration.ofSeconds(5));
        Session two = pool.borrow(Duration.ofSeconds(5));
        assertThatThrownBy(() -> pool.borrow(Duration.ofMillis(500)))
            .isInstanceOf(FtpFailed.class)
            .hasMessageContaining("All 2 FTP connections")
            .hasMessageContaining("Most FTP connections");
        assertThat(stub.connections.get()).isEqualTo(2);
        // a waiter gets the connection that is given back
        Thread giver = Thread.ofVirtual().start(() -> {
          try {
            Thread.sleep(300);
          } catch (InterruptedException e) {
            return;
          }
          pool.release(one);
        });
        Session three = pool.borrow(Duration.ofSeconds(5));
        assertThat(three).isSameAs(one);
        giver.join();
        pool.release(two);
        pool.release(three);
      } finally {
        pool.detach();
      }
    }
  }

  @Test
  void aConnectionInDoubtIsDroppedAndItsPlaceFreed() throws Exception {
    try (Stub stub = new Stub()) {
      Pool pool = Pool.attach(Settings.of(service(stub, 30, 1)));
      try {
        Session one = pool.borrow(Duration.ofSeconds(5));
        pool.discard(one);
        Session two = pool.borrow(Duration.ofSeconds(5));
        assertThat(two).isNotSameAs(one);
        pool.release(two);
      } finally {
        pool.detach();
      }
    }
  }

  @Test
  void aSpareConnectionIsClosedAfterTheIdleTimeLimit() throws Exception {
    try (Stub stub = new Stub()) {
      FtpService svc = service(stub, 1, 3);
      try (NodeHarness a = Nodes.of(FtpDeleteRename.class, svc, cfg("path", "/a"))) {
        a.send("{}");
        a.next("out", WAIT);
        assertThat(Pool.openFor(Settings.of(svc))).isEqualTo(1);
        long end = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (Pool.openFor(Settings.of(svc)) > 0 && System.nanoTime() < end) Thread.sleep(100);
        assertThat(Pool.openFor(Settings.of(svc))).as("closed when idle").isZero();
        // and made again when needed
        a.send("{}");
        a.next("out", WAIT);
        assertThat(stub.connections.get()).isEqualTo(2);
      }
    }
  }

  @Test
  void aFailedConnectFreesItsPlace() throws Exception {
    try (Stub stub = new Stub().on("USER", Stub.Do.DROP)) {
      Pool pool = Pool.attach(Settings.of(service(stub, 5, 1)));
      try {
        for (int i = 0; i < 3; i++) assertThatThrownBy(() -> pool.borrow(Duration.ofSeconds(5))).isInstanceOf(FtpFailed.class).hasMessageContaining("closed the FTP connection");
        assertThat(Pool.openFor(Settings.of(service(stub, 5, 1)))).isZero();
      } finally {
        pool.detach();
      }
    }
  }
}
