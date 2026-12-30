// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The FTP connections of one service's settings, shared by every node that uses them: at most the
 * service's Most connections, each used by one node at a time. A spare connection is kept for the
 * service's idle time limit, checked with NOOP when it has been still a while, and closed when no
 * node uses the settings any more.
 */
final class Pool {
  private static final Map<String, Pool> POOLS = new HashMap<>();

  /** A connection still for this long is asked whether it is alive (NOOP) before it is used; a test may change it. */
  static volatile Duration checkAfter = Duration.ofSeconds(1);

  final Settings settings;
  private final boolean shared;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition freed = lock.newCondition();
  private final Deque<Session> idle = new ArrayDeque<>();
  private int open; // idle, in use, and being opened
  private int refs; // guarded by POOLS
  private boolean closed;
  private Thread reaper;

  private Pool(Settings settings, boolean shared) {
    this.settings = settings;
    this.shared = shared;
  }

  /** The pool for these settings, one for all that ask; give it back with {@link #detach}. */
  static Pool attach(Settings s) {
    synchronized (POOLS) {
      Pool p = POOLS.get(s.key());
      if (p == null) {
        p = new Pool(s, true);
        POOLS.put(s.key(), p);
      }
      p.refs++;
      return p;
    }
  }

  /** A pool of its own, shared with nobody (a simulated run). */
  static Pool alone(Settings s) {
    Pool p = new Pool(s, false);
    p.refs = 1;
    return p;
  }

  /** Pools in this JVM, for tests. */
  static int pools() {
    synchronized (POOLS) {
      return POOLS.size();
    }
  }

  /** Open connections of the pool for these settings, for tests (-1 when there is none). */
  static int openFor(Settings s) {
    Pool p;
    synchronized (POOLS) {
      p = POOLS.get(s.key());
    }
    if (p == null) return -1;
    p.lock.lock();
    try {
      return p.open;
    } finally {
      p.lock.unlock();
    }
  }

  void detach() {
    boolean last;
    synchronized (POOLS) {
      last = --refs <= 0;
      if (last && shared) POOLS.remove(settings.key(), this);
    }
    if (!last) return;
    List<Session> toClose = new ArrayList<>();
    lock.lock();
    try {
      closed = true;
      if (reaper != null) reaper.interrupt();
      toClose.addAll(idle);
      open -= idle.size();
      idle.clear();
      freed.signalAll();
    } finally {
      lock.unlock();
    }
    toClose.forEach(Session::close);
  }

  /**
   * A signed-in connection for one use: a spare one, or a new one while there is room, or the next
   * one to come back, within {@code wait}. Give it back with {@link #release}.
   */
  Session borrow(Duration wait) throws FtpFailed {
    long deadline = System.nanoTime() + wait.toNanos();
    while (true) {
      Session s = null;
      boolean mayOpen = false;
      lock.lock();
      try {
        if (closed) throw new FtpFailed(FtpFailed.Kind.OTHER, "The node is not running.");
        s = idle.pollLast();
        if (s == null && open < settings.mostConnections()) {
          open++;
          mayOpen = true;
        }
        if (s == null && !mayOpen) {
          long left = deadline - System.nanoTime();
          if (left <= 0) {
            throw new FtpFailed(
                FtpFailed.Kind.BUSY,
                "All " + settings.mostConnections() + " FTP connections to " + settings.address()
                    + " are busy and none came free within " + Math.max(1, wait.toSeconds())
                    + " s: raise the service's Most FTP connections, or wait for the transfers running.");
          }
          try {
            freed.awaitNanos(left);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FtpFailed(FtpFailed.Kind.OTHER, "Interrupted while waiting for an FTP connection.");
          }
          continue;
        }
      } finally {
        lock.unlock();
      }
      if (mayOpen) {
        try {
          Session made = Session.open(settings);
          made.pool = this;
          return made;
        } catch (FtpFailed | RuntimeException e) {
          gone();
          throw e;
        }
      }
      // a spare one: still good?
      Duration still = s.idleFor();
      if (still.compareTo(Duration.ofSeconds(settings.idleSeconds())) > 0
          || (still.compareTo(checkAfter) > 0 && !s.alive())
          || s.broken()) {
        s.kill();
        gone();
        continue;
      }
      return s;
    }
  }

  private void gone() {
    lock.lock();
    try {
      open--;
      freed.signal();
    } finally {
      lock.unlock();
    }
  }

  /** Gives a connection back: kept if it is sound, closed if it is in doubt or nobody needs it. */
  void release(Session s) {
    boolean keep;
    lock.lock();
    try {
      keep = !s.broken() && !closed;
      if (keep) {
        s.touch();
        idle.addLast(s);
        startReaper();
      } else {
        open--;
      }
      freed.signal();
    } finally {
      lock.unlock();
    }
    if (!keep) s.close();
  }

  /** Drops a connection that is in doubt (its transfer was cut short), freeing its place. */
  void discard(Session s) {
    s.kill();
    gone();
  }

  private void startReaper() { // under lock
    if (reaper != null) return;
    reaper =
        Thread.ofVirtual()
            .name("ftp-idle-reaper")
            .unstarted(
                () -> {
                  long step = Math.max(1, Math.min(5, settings.idleSeconds()));
                  while (true) {
                    try {
                      Thread.sleep(step * 1000);
                    } catch (InterruptedException e) {
                      return;
                    }
                    List<Session> old = new ArrayList<>();
                    lock.lock();
                    try {
                      for (var it = idle.iterator(); it.hasNext(); ) {
                        Session x = it.next();
                        if (x.idleFor().compareTo(Duration.ofSeconds(settings.idleSeconds())) > 0) {
                          it.remove();
                          open--;
                          old.add(x);
                        }
                      }
                      freed.signalAll();
                      if (idle.isEmpty()) {
                        reaper = null;
                        old.forEach(Session::close);
                        return;
                      }
                    } finally {
                      lock.unlock();
                    }
                    old.forEach(Session::close);
                  }
                });
    reaper.start();
  }
}
