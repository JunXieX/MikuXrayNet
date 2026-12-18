package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ChunkReplayCoordinatorTest {

  private static final UUID PLAYER = UUID.randomUUID();
  private static final String HANDLE = "player";

  @Test
  void changedCellsAreWithheldBeforeSendAndSurvivorsKeepTheirCoordinatesAndRevisions() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.journal.open(PLAYER, "world", 0, 0);
    fixture.journal.recordSection(PLAYER, "world", new int[] {1, 2, 3, 2, 2, 3, 3, 2, 3}, 3);
    fixture.journal.record(PLAYER, "world", 4, 17, 3);
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.journal.written(PLAYER, ticket));
    fixture.runPlayer();
    fixture.runRegion();
    fixture.state = "new";
    fixture.journal.record(PLAYER, "world", 1, 2, 3);
    fixture.journal.record(PLAYER, "world", 3, 2, 3);
    fixture.runPlayer();

    assertEquals(List.of(List.of("state@2:2:3", "state@4:17:3")), fixture.sends);
    assertArrayEquals(new int[] {2, 2, 3, 4, 17, 3}, fixture.sentCells.getFirst());
    assertTrue(fixture.journal.isCurrent(PLAYER, ticket));
    fixture.runAll();
    assertEquals(2, fixture.sends.size());
    assertEquals(List.of("new@1:2:3", "new@3:2:3"), fixture.sends.getLast());
    assertArrayEquals(new int[] {1, 2, 3, 3, 2, 3}, fixture.sentCells.getLast());
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
    assertTrue(fixture.refreshes.isEmpty());
  }

  @Test
  void fullySupersededSampleSkipsSendAndChangeDuringNextSendStillNeedsReplay() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.openReady(0, 0);
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    fixture.runPlayer();
    fixture.runRegion();
    fixture.journal.record(PLAYER, "world", 1, 2, 3);
    fixture.runPlayer();
    assertTrue(fixture.sends.isEmpty(), "整批已旧时既不能发旧状态，也不能发空包");
    assertTrue(fixture.journal.hasPending(ticket));

    fixture.state = "new";
    fixture.runPlayer();
    fixture.runRegion();
    fixture.recordOnSend = true;
    fixture.runPlayer();
    assertTrue(fixture.journal.hasPending(ticket), "锁外发送期间的新写入必须保留");
    fixture.state = "latest";
    fixture.runAll();
    assertEquals(List.of(List.of("new@1:2:3"), List.of("latest@1:2:3")), fixture.sends);
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
  }

  @Test
  void returningToSameWorldInNewSessionInvalidatesCapturedStates() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.journal.open(PLAYER, "world", 0, 0, 1L);
    fixture.journal.record(PLAYER, "world", 1, 2, 3);
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.journal.written(PLAYER, ticket));
    fixture.runPlayer();
    fixture.runRegion();
    fixture.sessionId = 2L; // 世界名和实例都相同，仅代次变化。
    fixture.runAll();
    assertTrue(fixture.sends.isEmpty());
    assertTrue(fixture.refreshes.isEmpty());
    assertTrue(fixture.gaps.isEmpty());
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
  }

  @Test
  void oldPlayerRetirementCannotClearRejoinedPlayersJournal() {
    Fixture fixture = new Fixture(1024);
    var old = fixture.openReady(0, 0);
    fixture.coordinator.written(HANDLE, PLAYER, old, fixture.lastWritten);
    fixture.journal.clear(PLAYER);
    fixture.sessionId = 2L;
    var current = fixture.journal.open(PLAYER, "world", 1, 0, 2L);
    fixture.journal.record(PLAYER, "world", 17, 2, 3);
    fixture.coordinator.written(HANDLE, PLAYER, current, fixture.journal.written(PLAYER, current));
    fixture.retireNextPlayer();
    assertTrue(fixture.journal.isCurrent(PLAYER, current));
    fixture.runAll();
    assertEquals(List.of(List.of("state@17:2:3")), fixture.sends);
  }

  @Test
  void successfulRefreshWithoutImmediateReplacementReplaysOnlyPostBarrierChanges() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.openReady(0, 0);
    fixture.failNextPlayer = true;
    fixture.recordOnRefresh = true;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    fixture.runRegion();
    assertTrue(fixture.journal.isCurrent(PLAYER, ticket));
    fixture.runAll();
    assertEquals(List.of("world:0:0"), fixture.refreshes);
    assertEquals(List.of(List.of("state@2:3:4")), fixture.sends);
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
  }

  @Test
  void newTruncationDuringRefreshWithoutReplacementRequiresOneMoreRefresh() {
    Fixture fixture = new Fixture(0);
    var ticket = fixture.openReady(0, 0);
    fixture.recordOnRefresh = true;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    fixture.runAll();
    assertEquals(List.of("world:0:0", "world:0:0"), fixture.refreshes);
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
    assertTrue(fixture.gaps.isEmpty());
  }

  @Test
  void rejectedPlayerRoundWaitsForAllRefreshesBeforeRescheduling() {
    Fixture fixture = new Fixture(1024);
    var first = fixture.openReady(0, 0);
    var firstWritten = fixture.lastWritten;
    fixture.openReady(1, 0);
    fixture.failNextPlayer = true;
    fixture.coordinator.written(HANDLE, PLAYER, first, firstWritten);
    fixture.runRegion();
    assertTrue(fixture.players.isEmpty(), "第二列仍在刷新时不得并发启动取样");
    fixture.runAll();
    assertEquals(2, fixture.refreshes.size());
    assertEquals(List.of(0L), fixture.playerDelays);
    assertTrue(fixture.sends.isEmpty());
  }

  @Test
  void busyRefreshYieldsBeforeRetryingRejectedPlayerScheduling() {
    Fixture fixture = new Fixture(0);
    var ticket = fixture.openReady(0, 0);
    fixture.coordinator.evicted(PLAYER, ticket.column);
    fixture.failNextPlayer = true;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    assertTrue(fixture.playerDelays.isEmpty(), "同列占用时不得在当前调用栈内反复调度玩家");
    assertEquals(1, fixture.regions.size());
    fixture.runAll();
    assertEquals(List.of(0L), fixture.playerDelays);
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
    assertTrue(fixture.gaps.isEmpty());
  }

  @Test
  void rejectedBusyRefreshWaitUsesExistingBackoff() {
    Fixture fixture = new Fixture(0);
    var ticket = fixture.openReady(0, 0);
    fixture.coordinator.evicted(PLAYER, ticket.column);
    fixture.failNextGlobal = true;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    assertEquals(List.of(5L), fixture.playerDelays);
    fixture.runAll();
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
    assertTrue(fixture.gaps.isEmpty());
  }

  @Test
  void chunkLoadedFailuresInBothRefreshPathsReleaseOrRetryTheirSlot() {
    Fixture fixture = new Fixture(0);
    var ticket = fixture.openReady(0, 0);
    fixture.failNextLoadCheck = true;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    fixture.runAll();
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
    assertEquals(List.of(5L), fixture.playerDelays);
    assertEquals(List.of("world:0:0"), fixture.refreshes);

    fixture.failNextLoadCheck = true;
    fixture.coordinator.evicted(PLAYER, ticket.column);
    fixture.runAll();
    assertEquals(2, fixture.refreshes.size());
    assertTrue(fixture.gaps.isEmpty());
  }

  @Test
  void acceptedThenDroppedCaptureTimesOutAndLateCallbackIsInert() {
    Fixture fixture = new Fixture(1024);
    var first = fixture.openReady(0, 0);
    fixture.dropNextRegion = true;
    fixture.coordinator.written(HANDLE, PLAYER, first, fixture.lastWritten);
    fixture.runPlayer();
    assertEquals(1, fixture.droppedRegions.size());
    fixture.runGlobal();
    assertTrue(fixture.journal.isCurrent(PLAYER, first));
    assertEquals(1, fixture.players.size(), "超时必须完成 Round 并重排");

    var second = fixture.openReady(1, 0);
    fixture.coordinator.written(HANDLE, PLAYER, second, fixture.lastWritten);
    fixture.runAll();
    assertEquals(2, fixture.sends.size(), "同 Receiver 新列必须继续调度");
    int sent = fixture.sends.size();
    fixture.run(fixture.droppedRegions.removeFirst());
    assertEquals(sent, fixture.sends.size(), "迟到区域回调不得再次读取或发送");
  }

  @Test
  void acceptedThenDroppedRefreshTimesOutAndLateCallbackIsInert() {
    Fixture fixture = new Fixture(0);
    var ticket = fixture.journal.open(PLAYER, "world", 0, 0);
    fixture.journal.record(PLAYER, "world", 1, 2, 3);
    var written = fixture.journal.written(PLAYER, ticket);
    fixture.dropNextRegion = true;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, written);
    fixture.runGlobal();
    assertTrue(fixture.journal.isCurrent(PLAYER, ticket));
    fixture.runAll();
    assertEquals(1, fixture.refreshes.size());
    fixture.run(fixture.droppedRegions.removeFirst());
    assertEquals(1, fixture.refreshes.size());
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
  }

  @Test
  void sameNameDifferentWorldInstanceNeverSendsCapturedState() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.openReady(0, 0);
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    fixture.runPlayer();
    fixture.runRegion();
    fixture.sessionWorld = "world-new-instance";
    fixture.runPlayer();
    assertTrue(fixture.sends.isEmpty());
    assertTrue(fixture.journal.isCurrent(PLAYER, ticket));
    fixture.runAll();
    assertEquals(2, fixture.regionReads.size(), "实例变化后必须重新取样");
    assertEquals(1, fixture.sends.size());
  }

  @Test
  void nonOwnedColumnReadsInChunkRegionAndReturnsToPlayerWithoutDroppingTicket() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.openReady(0, 0);

    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    fixture.runPlayer();
    assertEquals(1, fixture.regions.size());
    assertTrue(fixture.journal.isCurrent(PLAYER, ticket), "区域跳转之前不得 finish(false)");
    assertEquals(0, fixture.sends.size());

    fixture.runRegion();
    assertEquals(1, fixture.players.size());
    assertEquals(List.of("state@1:2:3"), fixture.regionReads);
    fixture.runPlayer();

    assertEquals(1, fixture.sends.size());
    assertEquals(List.of("state@1:2:3"), fixture.sends.get(0));
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
    assertEquals(0, fixture.refreshes.size());
  }

  @Test
  void playerSchedulingFailureKeepsEveryReadyTicketAndRefreshesEachColumn() {
    Fixture fixture = new Fixture(1024);
    var first = fixture.openReady(0, 0);
    var firstWritten = fixture.lastWritten;
    var second = fixture.openReady(1, 0);
    fixture.failNextPlayer = true;

    fixture.coordinator.written(HANDLE, PLAYER, first, firstWritten);
    assertTrue(fixture.journal.isCurrent(PLAYER, first));
    assertTrue(fixture.journal.isCurrent(PLAYER, second));
    assertEquals(2, fixture.journal.ready(first.receiver).size(), "调度拒收不得清掉 receiver.ready");
    assertEquals(2, fixture.regions.size());

    fixture.runAllRegions();
    assertEquals(2, fixture.refreshes.size());
    assertFalse(fixture.journal.isCurrent(PLAYER, first));
    assertFalse(fixture.journal.isCurrent(PLAYER, second));
    assertTrue(fixture.sends.isEmpty());
  }

  @Test
  void readinessExhaustionUsesWholeColumnRefreshInsteadOfDiscardingDirtyCells() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.openReady(0, 0);
    fixture.chunkSent = false;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);

    for (int i = 0; i < ChunkReplayCoordinator.MAX_WAIT_TICKS; i++) {
      assertTrue(fixture.journal.isCurrent(PLAYER, ticket));
      fixture.runPlayer();
    }
    assertEquals(1, fixture.regions.size());
    fixture.runRegion();
    assertEquals(1, fixture.refreshes.size());
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
    assertTrue(fixture.sends.isEmpty());
  }

  @Test
  void retiredOrStoppedPlayerNeverSendsFromLateCallbacks() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.openReady(0, 0);
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    fixture.retireNextPlayer();
    fixture.runAll();
    assertTrue(fixture.sends.isEmpty());
    assertTrue(fixture.refreshes.isEmpty());
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));

    var stopped = fixture.openReady(2, 0);
    fixture.coordinator.written(HANDLE, PLAYER, stopped, fixture.lastWritten);
    fixture.active = false;
    fixture.runAll();
    assertTrue(fixture.sends.isEmpty());
    assertTrue(fixture.refreshes.isEmpty());
    assertFalse(fixture.journal.isCurrent(PLAYER, stopped));
  }

  @Test
  void evictionAndTruncationBothReachWholeColumnRefresh() {
    Fixture fixture = new Fixture(1024);
    var evicted = fixture.journal.open(PLAYER, "world", 7, 9);
    fixture.journal.record(PLAYER, "world", 113, 2, 145);
    for (int i = 0; i < 256; i++) {
      fixture.journal.open(PLAYER, "world", i + 100, 0);
    }
    assertFalse(fixture.journal.isCurrent(PLAYER, evicted));
    assertEquals(1, fixture.regions.size());
    fixture.runRegion();
    assertEquals(List.of("world:7:9"), fixture.refreshes);

    Fixture truncated = new Fixture(0);
    var ticket = truncated.journal.open(PLAYER, "world", 3, 4);
    truncated.journal.record(PLAYER, "world", 49, 2, 65);
    var written = truncated.journal.written(PLAYER, ticket);
    assertTrue(written.truncated());
    assertTrue(written.dirty(), "即使 dirty 位图放不下，截断票也必须进入 ready");
    truncated.coordinator.written(HANDLE, PLAYER, ticket, written);
    truncated.runRegion();
    assertEquals(List.of("world:3:4"), truncated.refreshes);
    assertFalse(truncated.journal.isCurrent(PLAYER, ticket));
  }

  @Test
  void truncatedTicketSurvivesFalseRefreshAndRetriesWholeColumn() {
    Fixture fixture = new Fixture(0);
    var ticket = fixture.journal.open(PLAYER, "world", 3, 4);
    fixture.journal.record(PLAYER, "world", 49, 2, 65);
    var written = fixture.journal.written(PLAYER, ticket);
    fixture.refreshResult = false;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, written);
    fixture.runRegion();
    assertTrue(fixture.journal.isCurrent(PLAYER, ticket));
    assertEquals(1, fixture.players.size());

    fixture.refreshResult = true;
    fixture.runAll();
    assertEquals(2, fixture.refreshes.size());
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
  }

  @Test
  void lateEvictedMapChunkTriggersAnotherRefreshAfterItsWrite() {
    Fixture fixture = new Fixture(1024);
    var old = fixture.journal.open(PLAYER, "world", 7, 9);
    fixture.journal.record(PLAYER, "world", 113, 2, 145);
    for (int i = 0; i < 256; i++) {
      fixture.journal.open(PLAYER, "world", i + 100, 0);
    }
    fixture.runRegion();
    assertEquals(1, fixture.refreshes.size());

    var late = fixture.journal.written(PLAYER, old);
    assertFalse(late.current());
    fixture.coordinator.written(HANDLE, PLAYER, old, late);
    fixture.runRegion();
    assertEquals(List.of("world:7:9", "world:7:9"), fixture.refreshes);
  }

  @Test
  void refreshSnapshotInheritsOnlyChangesAfterPrepareBarrier() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.openReady(0, 0);
    fixture.chunkSent = false;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    for (int i = 0; i < ChunkReplayCoordinator.MAX_WAIT_TICKS; i++) {
      fixture.runPlayer();
    }
    fixture.openOnRefresh = true;
    fixture.recordOnRefresh = true;
    fixture.runRegion();

    var replacement = fixture.refreshOpened;
    var written = fixture.journal.written(PLAYER, replacement);
    assertTrue(written.dirty());
    assertFalse(written.truncated());
    assertSame(replacement, fixture.journal.poll(replacement.receiver));
    int[] cells = new int[3];
    long[] revisions = new long[1];
    assertEquals(1, fixture.journal.take(replacement, 1, cells, revisions));
    assertEquals(2, cells[0]);
    assertEquals(3, cells[1]);
    assertEquals(4, cells[2]);
  }

  @Test
  void mapChunkProducedByRefreshStartsCleanInsteadOfRefreshingForever() {
    Fixture fixture = new Fixture(0);
    var old = fixture.journal.open(PLAYER, "world", 3, 4);
    fixture.journal.record(PLAYER, "world", 49, 2, 65);
    var truncated = fixture.journal.written(PLAYER, old);
    fixture.openOnRefresh = true;
    fixture.coordinator.written(HANDLE, PLAYER, old, truncated);
    fixture.runRegion();

    assertEquals(1, fixture.refreshes.size());
    var replacement = fixture.refreshOpened;
    var written = fixture.journal.written(PLAYER, replacement);
    assertTrue(written.current());
    assertFalse(written.truncated());
    assertFalse(written.dirty());
    assertTrue(fixture.regions.isEmpty());
  }

  @Test
  void evictedRefreshAlsoBreaksTruncationLoopWhenCurrentTicketExists() {
    Fixture fixture = new Fixture(0);
    var current = fixture.journal.open(PLAYER, "world", 3, 4);
    fixture.journal.record(PLAYER, "world", 49, 2, 65);
    fixture.journal.written(PLAYER, current);
    fixture.openOnRefresh = true;

    fixture.coordinator.evicted(PLAYER, current.column);
    fixture.runRegion();
    var replacement = fixture.refreshOpened;
    var written = fixture.journal.written(PLAYER, replacement);
    assertTrue(written.current());
    assertFalse(written.truncated());
    assertFalse(written.dirty());
    assertTrue(fixture.regions.isEmpty());
  }

  @Test
  void truncationAfterRefreshBarrierIsInherited() {
    Fixture fixture = new Fixture(0);
    var current = fixture.journal.open(PLAYER, "world", 3, 4);
    fixture.journal.record(PLAYER, "world", 49, 2, 65);
    fixture.journal.written(PLAYER, current);
    fixture.openOnRefresh = true;
    fixture.recordOnRefresh = true;

    fixture.coordinator.evicted(PLAYER, current.column);
    fixture.runRegion();
    var written = fixture.journal.written(PLAYER, fixture.refreshOpened);
    assertTrue(written.truncated(), "屏障后的新截断必须继续要求整列兜底");
  }

  @Test
  void replacementSnapshotRejectsOldCaptureAndOnlyNewStateCanBeSent() {
    Fixture fixture = new Fixture(1024);
    var old = fixture.openReady(0, 0);
    fixture.coordinator.written(HANDLE, PLAYER, old, fixture.lastWritten);
    fixture.runPlayer();
    assertEquals(1, fixture.regions.size());

    var newer = fixture.journal.open(PLAYER, "world", 0, 0);
    fixture.state = "new";
    fixture.runRegion(); // 旧 region 回调发现代次已变，不读旧态，也不回玩家发包。
    assertTrue(fixture.regionReads.isEmpty());
    assertTrue(fixture.players.isEmpty());

    var newWritten = fixture.journal.written(PLAYER, newer);
    fixture.coordinator.written(HANDLE, PLAYER, newer, newWritten);
    fixture.runPlayer();
    fixture.runRegion();
    fixture.runPlayer();
    assertEquals(List.of(List.of("new@1:2:3")), fixture.sends);
  }

  @Test
  void falseRefreshResultRetainsTicketAndRetriesInsteadOfAcknowledgingLoss() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.openReady(0, 0);
    fixture.chunkSent = false;
    fixture.refreshResult = false;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, fixture.lastWritten);
    for (int i = 0; i < ChunkReplayCoordinator.MAX_WAIT_TICKS; i++) {
      fixture.runPlayer();
    }
    fixture.chunkSent = true; // false 时仍 loaded + ready，才属于短暂无就绪并重试
    fixture.runRegion();
    assertTrue(fixture.journal.isCurrent(PLAYER, ticket), "refreshChunk=false 表示没有刷新，不能收账");
    assertEquals(1, fixture.players.size(), "失败票必须延迟重排");

    fixture.refreshResult = true;
    fixture.runAll();
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
  }

  @Test
  void unrelatedCellChangeDoesNotStarveBeyondFirstPage() {
    Fixture fixture = new Fixture(4096);
    var ticket = fixture.journal.open(PLAYER, "world", 0, 0);
    for (int i = 0; i < 300; i++) {
      fixture.journal.record(PLAYER, "world", i & 15, i >> 4, 0);
    }
    fixture.journal.written(PLAYER, ticket);
    fixture.journal.poll(ticket.receiver);
    int[] cells = new int[256 * 3];
    long[] revisions = new long[256];
    assertEquals(256, fixture.journal.take(ticket, 256, cells, revisions));
    fixture.journal.record(PLAYER, "world", 0, 0, 0); // 只改变第一页第一格

    fixture.journal.acknowledge(ticket, cells, 256, revisions);
    int[] rest = new int[256 * 3];
    long[] restRevisions = new long[256];
    int count = fixture.journal.take(ticket, 256, rest, restRevisions);
    assertEquals(45, count, "255 个未变格应收账，变更格与 44 个尾部格必须留下");
    boolean sawTail = false;
    for (int i = 0; i < count * 3; i += 3) {
      sawTail |= rest[i + 1] == 18;
    }
    assertTrue(sawTail, "第 299 格必须推进到下一页");
  }

  @Test
  void eachRoundRetainsCellAndColumnBudgets() {
    Fixture fixture = new Fixture(4096);
    ChunkChangeJournal.Ticket firstTicket = null;
    ChunkChangeJournal.Written firstWritten = null;
    for (int column = 0; column < 10; column++) {
      var ticket = fixture.journal.open(PLAYER, "world", column, 0);
      for (int cell = 0; cell < 100; cell++) {
        fixture.journal.record(PLAYER, "world", column * 16 + (cell & 15), (cell >> 4) & 15, 0);
      }
      var written = fixture.journal.written(PLAYER, ticket);
      if (firstTicket == null) {
        firstTicket = ticket;
        firstWritten = written;
      }
    }
    fixture.coordinator.written(HANDLE, PLAYER, firstTicket, firstWritten);
    fixture.runPlayer();
    assertEquals(8, fixture.regions.size());
    fixture.runAllRegions();
    fixture.runAllPlayers();
    assertEquals(256, fixture.sends.stream().mapToInt(List::size).sum());
    assertTrue(fixture.players.size() <= 1, "每轮只应派生一个下一轮玩家任务");
  }

  @Test
  void notWatchingAndUnloadedColumnsCancelWithoutFinalGap() {
    Fixture notWatching = new Fixture(1024);
    var ticket = notWatching.openReady(0, 0);
    notWatching.chunkSent = false;
    notWatching.refreshResult = false;
    notWatching.coordinator.written(HANDLE, PLAYER, ticket, notWatching.lastWritten);
    for (int i = 0; i < ChunkReplayCoordinator.MAX_WAIT_TICKS; i++) {
      notWatching.runPlayer();
    }
    notWatching.runRegion();
    notWatching.runPlayer();
    assertFalse(notWatching.journal.isCurrent(PLAYER, ticket));
    assertTrue(notWatching.gaps.isEmpty());
    assertTrue(notWatching.players.isEmpty());

    Fixture unloaded = new Fixture(0);
    var old = unloaded.journal.open(PLAYER, "world", 0, 0);
    unloaded.journal.record(PLAYER, "world", 1, 2, 3);
    var written = unloaded.journal.written(PLAYER, old);
    unloaded.chunkLoaded = false;
    unloaded.coordinator.written(HANDLE, PLAYER, old, written);
    unloaded.runRegion();
    assertFalse(unloaded.journal.isCurrent(PLAYER, old));
    assertTrue(unloaded.gaps.isEmpty());
    assertTrue(unloaded.players.isEmpty());
  }

  @Test
  void validRefreshFailuresUseBoundedExponentialBackoffThenReportOneGap() {
    Fixture fixture = new Fixture(0);
    var ticket = fixture.journal.open(PLAYER, "world", 0, 0);
    fixture.journal.record(PLAYER, "world", 1, 2, 3);
    var written = fixture.journal.written(PLAYER, ticket);
    fixture.refreshResult = false;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, written);
    fixture.runAll();

    assertEquals(6, fixture.refreshes.size());
    assertEquals(1, fixture.gaps.size());
    assertEquals(List.of(5L, 10L, 20L, 40L, 80L),
        fixture.playerDelays.stream().filter(delay -> delay > 0).toList());
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
  }

  @Test
  void evictedEmptyRetriesAreBoundedAndInvalidSessionCancels() {
    Fixture fixture = new Fixture(1024);
    var column = new ChunkChangeJournal.Column("world", 0, 0, 1L);
    fixture.refreshResult = false;
    fixture.coordinator.evicted(PLAYER, column);
    fixture.runAll();
    assertEquals(6, fixture.refreshes.size());
    assertEquals(1, fixture.gaps.size());

    Fixture rejoined = new Fixture(1024);
    rejoined.sessionId = 2L;
    rejoined.coordinator.evicted(PLAYER, column);
    assertTrue(rejoined.regions.isEmpty());
    assertTrue(rejoined.gaps.isEmpty());
  }

  @Test
  void sameCoordinateNewGenerationDoesNotInheritOldDirtyCells() {
    Fixture fixture = new Fixture(1024);
    var old = fixture.journal.open(PLAYER, "world", 0, 0, 1L);
    fixture.journal.record(PLAYER, "world", 1, 2, 3);
    assertTrue(fixture.journal.hasPending(old));
    var next = fixture.journal.open(PLAYER, "world", 0, 0, 2L);
    assertFalse(fixture.journal.hasPending(next));
    assertFalse(fixture.journal.written(PLAYER, old).current());
  }

  @Test
  void droppedOldGenerationRegionTimeoutCancelsWithoutTouchingNewSession() {
    Fixture fixture = new Fixture(1024);
    var ticket = fixture.journal.open(PLAYER, "world", 0, 0, 1L);
    fixture.journal.record(PLAYER, "world", 1, 2, 3);
    var written = fixture.journal.written(PLAYER, ticket);
    fixture.dropNextRegion = true;
    fixture.coordinator.written(HANDLE, PLAYER, ticket, written);
    fixture.runPlayer();
    fixture.sessionId = 2L;
    fixture.runGlobal();
    assertFalse(fixture.journal.isCurrent(PLAYER, ticket));
    assertTrue(fixture.gaps.isEmpty());
    fixture.run(fixture.droppedRegions.removeFirst());
    assertTrue(fixture.sends.isEmpty());
  }

  @Test
  void perPlayerRefreshColumnsAreDeduplicatedAndBounded() {
    Fixture fixture = new Fixture(1024);
    for (int i = 0; i < 256; i++) {
      fixture.coordinator.evicted(PLAYER, new ChunkChangeJournal.Column("world", i, 0, 1L));
    }
    fixture.coordinator.evicted(PLAYER, new ChunkChangeJournal.Column("world", 0, 0, 1L));
    assertEquals(256, fixture.regions.size(), "同列只保留一个区域刷新");
    fixture.coordinator.evicted(PLAYER, new ChunkChangeJournal.Column("world", 256, 0, 1L));
    assertEquals(256, fixture.regions.size());
    assertEquals(1, fixture.gaps.size(), "超出每玩家列上限必须成为可见最终缺口");
  }

  @Test
  void lateEvictionDuringBackoffDoesNotRefreshAgainAfterRecovery() {
    Fixture fixture = new Fixture(1024);
    var column = new ChunkChangeJournal.Column("world", 3, 4, 1L);
    fixture.refreshResult = false;
    fixture.coordinator.evicted(PLAYER, column);
    fixture.runRegion(); // 第一次失败，已安排延迟重试。
    assertEquals(1, fixture.refreshes.size());

    fixture.refreshResult = true;
    fixture.coordinator.evicted(PLAYER, column); // 同一旧区块包此时才写出。
    fixture.runAll();
    assertEquals(2, fixture.refreshes.size(), "失败后只需一次成功刷新；旧定时器不应再广播一整列");
    assertTrue(fixture.gaps.isEmpty());
  }

  @Test
  void repeatedEvictionDuringBackoffDoesNotRestartTheRetryBudget() {
    Fixture fixture = new Fixture(1024);
    var column = new ChunkChangeJournal.Column("world", 3, 4, 1L);
    fixture.refreshResult = false;
    fixture.coordinator.evicted(PLAYER, column);
    fixture.runRegion();
    fixture.coordinator.evicted(PLAYER, column);
    fixture.runAll();
    assertEquals(6, fixture.refreshes.size(), "一次初始刷新和五次退避重试共用同一份预算");
    assertEquals(1, fixture.gaps.size(), "持续失败的一列只报告一次覆盖缺口");
  }

  @Test
  void rejectedBackoffReleasesTheColumnAndReportsOneGap() {
    Fixture fixture = new Fixture(1024);
    var column = new ChunkChangeJournal.Column("world", 3, 4, 1L);
    fixture.refreshResult = false;
    fixture.coordinator.evicted(PLAYER, column);
    fixture.failNextGlobal = true; // 区域超时任务已登记；被拒的是这次失败后的延时重试。
    fixture.runAll();
    assertEquals(1, fixture.refreshes.size());
    assertEquals(1, fixture.gaps.size());

    fixture.refreshResult = true;
    fixture.coordinator.evicted(PLAYER, column);
    fixture.runAll();
    assertEquals(2, fixture.refreshes.size(), "调度拒收后，同列的新请求仍可执行");
    assertEquals(1, fixture.gaps.size());
  }

  @Test
  void rejoinDuringBackoffDiscardsOnlyTheOldGeneration() {
    Fixture fixture = new Fixture(1024);
    var old = new ChunkChangeJournal.Column("world", 3, 4, 1L);
    fixture.refreshResult = false;
    fixture.coordinator.evicted(PLAYER, old);
    fixture.runRegion();
    fixture.sessionId = 2L;
    fixture.refreshResult = true;
    fixture.coordinator.evicted(PLAYER, new ChunkChangeJournal.Column("world", 3, 4, 2L));
    fixture.runAll();
    assertEquals(2, fixture.refreshes.size(), "旧定时器不向新会话广播；新会话自己的刷新照常发送");
    assertTrue(fixture.gaps.isEmpty());
  }

  @Test
  void latePacketDuringInflightRefreshGetsExactlyOneFollowUp() {
    Fixture fixture = new Fixture(1024);
    var column = new ChunkChangeJournal.Column("world", 0, 0, 1L);
    fixture.coordinator.evicted(PLAYER, column);
    fixture.coordinator.evicted(PLAYER, column);
    fixture.runRegion();
    assertEquals(1, fixture.regions.size());
    fixture.runRegion();
    assertEquals(2, fixture.refreshes.size());
    assertTrue(fixture.regions.isEmpty());
  }

  private static final class Fixture implements ChunkReplayCoordinator.Bridge<String, String, String> {
    private enum Kind { PLAYER, REGION, GLOBAL }
    private record Task(Kind kind, Runnable action, Runnable retired) {
    }

    private final ArrayDeque<Task> players = new ArrayDeque<>();
    private final ArrayDeque<Task> regions = new ArrayDeque<>();
    private final ArrayDeque<Task> globals = new ArrayDeque<>();
    private final ArrayDeque<Task> droppedRegions = new ArrayDeque<>();
    private final List<String> regionReads = new ArrayList<>();
    private final List<List<String>> sends = new ArrayList<>();
    private final List<int[]> sentCells = new ArrayList<>();
    private final List<String> refreshes = new ArrayList<>();
    private final List<Long> playerDelays = new ArrayList<>();
    private final List<String> gaps = new ArrayList<>();
    private final ChunkChangeJournal journal;
    private final ChunkReplayCoordinator<String, String, String> coordinator;
    private ChunkChangeJournal.Written lastWritten;
    private Kind current;
    private boolean active = true;
    private boolean online = true;
    private boolean chunkSent = true;
    private boolean failNextPlayer;
    private boolean failNextGlobal;
    private boolean dropNextRegion;
    private boolean refreshResult = true;
    private boolean chunkLoaded = true;
    private long sessionId = 1L;
    private boolean openOnRefresh;
    private boolean recordOnRefresh;
    private boolean recordOnSend;
    private boolean failNextLoadCheck;
    private ChunkChangeJournal.Ticket refreshOpened;
    private String state = "state";
    private String sessionWorld = "world";

    private Fixture(int maxDirtySections) {
      journal = new ChunkChangeJournal(maxDirtySections, this::evicted);
      coordinator = new ChunkReplayCoordinator<>(journal, this);
    }

    private void evicted(UUID player, ChunkChangeJournal.Column column) {
      coordinator.evicted(player, column);
    }

    private ChunkChangeJournal.Ticket openReady(int x, int z) {
      var ticket = journal.open(PLAYER, "world", x, z);
      journal.record(PLAYER, "world", x * 16 + 1, 2, z * 16 + 3);
      lastWritten = journal.written(PLAYER, ticket);
      return ticket;
    }

    private void runPlayer() {
      run(players.removeFirst());
    }

    private void runRegion() {
      run(regions.removeFirst());
    }

    private void runGlobal() {
      run(globals.removeFirst());
    }

    private void run(Task task) {
      current = task.kind;
      try {
        task.action.run();
      } finally {
        current = null;
      }
    }

    private void runAllRegions() {
      while (!regions.isEmpty()) {
        runRegion();
      }
    }

    private void runAllPlayers() {
      int initial = players.size();
      for (int i = 0; i < initial; i++) {
        runPlayer();
      }
    }

    private void runAll() {
      int guard = 100;
      while ((!players.isEmpty() || !regions.isEmpty() || !globals.isEmpty()) && guard-- > 0) {
        if (!regions.isEmpty()) {
          runRegion();
        } else if (!players.isEmpty()) {
          runPlayer();
        } else {
          run(globals.removeFirst());
        }
      }
      assertTrue(guard > 0, "测试调度器出现不收敛任务");
    }

    private void retireNextPlayer() {
      players.getFirst().retired.run();
    }

    private void require(Kind kind) {
      assertEquals(kind, current, "Bukkit API 落在错误线程");
    }

    @Override
    public boolean active() {
      return active;
    }

    @Override
    public long sessionId(UUID playerId) {
      return online ? sessionId : -1L;
    }

    @Override
    public void coverageGap(ChunkChangeJournal.Column column, String reason) {
      gaps.add(column + ":" + reason);
    }

    @Override
    public ChunkReplayCoordinator.Session<String> session(String player) {
      require(Kind.PLAYER);
      return online ? new ChunkReplayCoordinator.Session<>(sessionWorld, "world") : null;
    }

    @Override
    public String world(UUID playerId, ChunkChangeJournal.Column column) {
      return online && column.world().equals("world") ? sessionWorld : null;
    }

    @Override
    public boolean schedulePlayer(String player, Runnable task, Runnable retired, long delayTicks) {
      playerDelays.add(delayTicks);
      if (failNextPlayer) {
        failNextPlayer = false;
        return false;
      }
      players.addLast(new Task(Kind.PLAYER, task, retired));
      return true;
    }

    @Override
    public void scheduleRegion(String world, ChunkChangeJournal.Column column, Runnable task) {
      Task scheduled = new Task(Kind.REGION, task, null);
      if (dropNextRegion) {
        dropNextRegion = false;
        droppedRegions.addLast(scheduled);
      } else {
        regions.addLast(scheduled);
      }
    }

    @Override
    public boolean scheduleGlobal(Runnable task, long delayTicks) {
      if (failNextGlobal) {
        failNextGlobal = false;
        return false;
      }
      globals.addLast(new Task(Kind.GLOBAL, task, null));
      return true;
    }

    @Override
    public boolean chunkSent(String player, ChunkChangeJournal.Column column) {
      require(Kind.PLAYER);
      return chunkSent;
    }

    @Override
    public boolean chunkLoaded(String world, ChunkChangeJournal.Column column) {
      require(Kind.REGION);
      if (failNextLoadCheck) {
        failNextLoadCheck = false;
        throw new IllegalStateException("区域加载状态暂时不可读");
      }
      return chunkLoaded;
    }

    @Override
    public String blockData(String world, int x, int y, int z) {
      require(Kind.REGION);
      String value = state + "@" + x + ":" + y + ":" + z;
      regionReads.add(value);
      return value;
    }

    @Override
    public void send(String player, ChunkChangeJournal.Column column, int[] cells, int count,
        List<String> states) {
      require(Kind.PLAYER);
      sends.add(List.copyOf(states));
      sentCells.add(Arrays.copyOf(cells, count * 3));
      if (recordOnSend) {
        recordOnSend = false;
        journal.record(PLAYER, column.world(), cells[0], cells[1], cells[2]);
      }
    }

    @Override
    public boolean refresh(String world, ChunkChangeJournal.Column column) {
      require(Kind.REGION);
      refreshes.add(column.world() + ":" + column.x() + ":" + column.z());
      if (recordOnRefresh) {
        recordOnRefresh = false;
        journal.record(PLAYER, column.world(), column.x() * 16 + 2, 3, column.z() * 16 + 4);
      }
      if (openOnRefresh) {
        openOnRefresh = false;
        refreshOpened = journal.open(PLAYER, column.world(), column.x(), column.z());
      }
      return refreshResult;
    }

    @Override
    public void delivered(String player, ChunkChangeJournal.Column column) {
      require(Kind.PLAYER);
    }

    @Override
    public void failed(ChunkChangeJournal.Column column, String stage, Throwable throwable) {
    }

    @Override
    public void retire(UUID playerId) {
      journal.clear(playerId);
    }
  }
}
