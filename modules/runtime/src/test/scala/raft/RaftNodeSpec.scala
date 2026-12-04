package raft

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

import cats.effect.{Deferred, IO, Ref}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import fs2.{Chunk, Stream}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import raft.impl.{
  DefaultTimerService,
  InMemLogStore,
  InMemSnapshotStore,
  InMemStableStore,
  InMemTransport
}
import raft.message.RaftMessage.{
  AppendEntriesRequest,
  AppendEntriesResponse,
  InstallSnapshotRequest,
  ReadIndexHeartbeatRequest,
  RequestVoteRequest,
  RequestVoteResponse,
  TimeoutNowRequest
}
import raft.spi.{CompactionPolicy, LogStore, StateMachine}
import raft.state.*
import raft.state.NodeState.*

class RaftNodeSpec extends AnyFlatSpec with Matchers:

  private final class KvStateMachine(ref: Ref[IO, Map[String, String]])
      extends StateMachine[IO, Unit]:
    def apply(log: Log): IO[Unit] =
      val s = new String(log.data, StandardCharsets.UTF_8)
      s.split("=", 2) match
        case Array(k, v) => ref.update(_.updated(k, v))
        case _           => IO.unit

    def snapshot: IO[Stream[IO, Byte]] =
      ref.get.map { m =>
        val raw = m.toSeq
          .sortBy(_._1)
          .map { case (k, v) => s"$k=$v" }
          .mkString("\n")
          .getBytes(StandardCharsets.UTF_8)
        Stream.chunk(Chunk.array(raw)).covary[IO]
      }

    def restore(data: Stream[IO, Byte]): IO[Unit] =
      data.compile.to(Array).flatMap { bytes =>
        val str = new String(bytes, StandardCharsets.UTF_8)
        val parsed =
          if str.isEmpty then Map.empty[String, String]
          else
            str
              .split("\n")
              .toList
              .flatMap { line =>
                line.split("=", 2) match
                  case Array(k, v) => Some(k -> v)
                  case _           => None
              }
              .toMap
        ref.set(parsed)
      }

    def currentMap: IO[Map[String, String]] = ref.get

  private def awaitLeader[R](
      nodes: List[(NodeId, RaftNode[IO, R])],
      retries: Int = 300
  ): IO[(NodeId, RaftNode[IO, R])] =
    nodes
      .traverse { case (id, n) => n.getState.map(st => (id, n, st)) }
      .flatMap { states =>
        states.collectFirst { case (id, n, _: Leader) => (id, n) } match
          case Some(found) => IO.pure(found)
          case None        =>
            if retries <= 0 then
              IO.raiseError(new RuntimeException("No leader elected"))
            else IO.sleep(20.millis) *> awaitLeader(nodes, retries - 1)
      }

  private def awaitCondition(
      cond: IO[Boolean],
      retries: Int = 300
  ): IO[Unit] =
    cond.flatMap {
      case true  => IO.unit
      case false =>
        if retries <= 0 then
          IO.raiseError(new RuntimeException("Condition timed out"))
        else IO.sleep(20.millis) *> awaitCondition(cond, retries - 1)
    }

  // n1 campaigns via TimeoutNow and wins `term` with the fake voters' grants
  private def winElection(
      transport: InMemTransport[IO],
      term: Long,
      voters: List[NodeId]
  ): IO[Unit] =
    transport.inbox.offer(
      voters.head -> TimeoutNowRequest(term - 1L, voters.head)
    ) *> voters.traverse_(id =>
      transport.inbox.offer(id -> RequestVoteResponse(term, voteGranted = true))
    )

  "InMemStableStore" should "atomically read and persist HardState" in {
    val prog = for
      store <- InMemStableStore[IO]()
      init <- store.hardState
      _ = init shouldBe HardState.Empty
      _ <- store.setHardState(Term.unsafeFrom(7L), Some(NodeId("node-2")))
      after <- store.hardState
      term <- store.currentTerm
      vf <- store.votedFor
    yield {
      after shouldBe HardState(7L, Some(NodeId("node-2")))
      term.value shouldBe 7L
      vf shouldBe Some(NodeId("node-2"))
    }
    prog.unsafeRunSync()
  }

  "RaftNode" should "drop a RequestVote whose candidateId differs from the transport sender" in {
    val n1 = NodeId("n1")
    val n2 = NodeId("n2")
    val n3 = NodeId("n3")
    val cfg = RaftConfig(
      localId = n1,
      electionTimeoutMin = 10.seconds,
      electionTimeoutMax = 20.seconds
    )

    val prog = for
      transport <- InMemTransport[IO](n1)
      timerSvc <- DefaultTimerService[IO]
      sm <- Ref
        .of[IO, Map[String, String]](Map.empty)
        .map(new KvStateMachine(_))
      logStore <- InMemLogStore[IO]()
      stableStore <- InMemStableStore[IO]()
      votedFor <- RaftNode[IO](
        cfg,
        ClusterConfig(Set(n1, n2, n3)),
        transport,
        logStore,
        stableStore,
        sm,
        timerSvc
      ).use { node =>
        for
          _ <- node.start
          // n2 impersonating n3, then a genuine vote request from n2 in the same term
          _ <- transport.inbox.offer(n2 -> RequestVoteRequest(5L, n3, 0L, 0L))
          _ <- transport.inbox.offer(n2 -> RequestVoteRequest(5L, n2, 0L, 0L))
          _ <- awaitCondition(stableStore.votedFor.map(_.isDefined))
          vf <- stableStore.votedFor
        yield vf
      }
    yield votedFor shouldBe Some(n2)

    prog.unsafeRunSync()
  }

  it should "drop AppendEntries, InstallSnapshot, TimeoutNow and ReadIndexHeartbeat whose leaderId differs from the transport sender" in {
    val n1 = NodeId("n1")
    val n2 = NodeId("n2")
    val n3 = NodeId("n3")
    val cfg = RaftConfig(
      localId = n1,
      electionTimeoutMin = 10.seconds,
      electionTimeoutMax = 20.seconds
    )
    // each would move n1 to term >= 9 if processed
    val spoofed = List(
      AppendEntriesRequest(9L, n3, 0L, 0L, Nil, 0L),
      InstallSnapshotRequest(9L, n3, 5L, 9L, 0L, Bytes.empty, done = true),
      TimeoutNowRequest(9L, n3),
      ReadIndexHeartbeatRequest(9L, n3, "spoofed-read")
    )

    spoofed.foreach { msg =>
      val prog = for
        transport <- InMemTransport[IO](n1)
        timerSvc <- DefaultTimerService[IO]
        sm <- Ref
          .of[IO, Map[String, String]](Map.empty)
          .map(new KvStateMachine(_))
        logStore <- InMemLogStore[IO]()
        stableStore <- InMemStableStore[IO]()
        term <- RaftNode[IO](
          cfg,
          ClusterConfig(Set(n1, n2, n3)),
          transport,
          logStore,
          stableStore,
          sm,
          timerSvc
        ).use { node =>
          for
            _ <- node.start
            _ <- transport.inbox.offer(n2 -> msg)
            // genuine marker processed after the spoofed message (FIFO inbox)
            _ <- transport.inbox.offer(n2 -> RequestVoteRequest(5L, n2, 0L, 0L))
            _ <- awaitCondition(stableStore.currentTerm.map(_.value >= 5L))
            t <- stableStore.currentTerm
          yield t.value
        }
      yield withClue(msg.getClass.getSimpleName)(term shouldBe 5L)

      prog.unsafeRunSync()
    }
  }

  it should "snapshot the applied config, not an uncommitted appended one, and not regress to an applied older config" in {
    val n1 = NodeId("n1")
    val n2 = NodeId("n2")
    val n3 = NodeId("n3")
    val n4 = NodeId("n4")
    val oldCfg = ClusterConfig(Set(n1, n2, n3))
    val jointCfg =
      oldCfg.beginJointConsensus(oldCfg.members.updated(n4, NodeRole.Voter))
    val newCfg = jointCfg.completeJointConsensus
    val cfg = RaftConfig(
      localId = n1,
      electionTimeoutMin = 10.seconds,
      electionTimeoutMax = 20.seconds,
      compaction = CompactionConfig(
        level = CompactionLevel.Custom,
        policy = Some(CompactionPolicy.threshold[IO](1L))
      )
    )
    val entries = List(
      Log.command(1L, 1L, "k=v".getBytes(StandardCharsets.UTF_8)),
      Log.configuration(2L, 1L, jointCfg),
      Log.configuration(3L, 1L, newCfg)
    )

    val prog = for
      transport <- InMemTransport[IO](n1)
      timerSvc <- DefaultTimerService[IO]
      sm <- Ref
        .of[IO, Map[String, String]](Map.empty)
        .map(new KvStateMachine(_))
      logStore <- InMemLogStore[IO]()
      stableStore <- InMemStableStore[IO]()
      snapStore <- InMemSnapshotStore[IO]()
      result <- RaftNode[IO](
        cfg,
        oldCfg,
        transport,
        logStore,
        stableStore,
        sm,
        timerSvc,
        snapshotStoreOpt = Some(snapStore)
      ).use { node =>
        def snapAt(idx: Long) = awaitCondition(
          snapStore.loadLatest.map(_.exists(_.lastIncludedIndex >= idx))
        ) *> snapStore.loadLatest.map(_.flatMap(_.config))
        for
          _ <- node.start
          // joint@2 and new@3 appended but only index 1 committed
          _ <- transport.inbox.offer(
            n2 -> AppendEntriesRequest(1L, n2, 0L, 0L, entries, 1L)
          )
          snap1Cfg <- snapAt(1L)
          // commit joint@2 while new@3 is still the latest config in the log
          _ <- transport.inbox.offer(
            n2 -> AppendEntriesRequest(1L, n2, 3L, 1L, Nil, 2L)
          )
          snap2Cfg <- snapAt(2L)
          current <- node.getClusterConfig
        yield (snap1Cfg, snap2Cfg, current)
      }
    yield
      val (snap1Cfg, snap2Cfg, current) = result
      snap1Cfg shouldBe Some(oldCfg)
      snap2Cfg shouldBe Some(jointCfg)
      current shouldBe newCfg

    prog.unsafeRunSync()
  }

  it should "re-commit a joint config known only from a snapshot before appending C_new" in {
    val n1 = NodeId("n1")
    val n2 = NodeId("n2")
    val n3 = NodeId("n3")
    val n4 = NodeId("n4")
    val oldCfg = ClusterConfig(Set(n1, n2, n3))
    val jointCfg =
      oldCfg.beginJointConsensus(oldCfg.members.updated(n4, NodeRole.Voter))
    val newCfg = jointCfg.completeJointConsensus
    val cfg = RaftConfig(
      localId = n1,
      electionTimeoutMin = 10.seconds,
      electionTimeoutMax = 20.seconds
    )

    val prog = for
      transport <- InMemTransport[IO](n1)
      timerSvc <- DefaultTimerService[IO]
      sm <- Ref
        .of[IO, Map[String, String]](Map.empty)
        .map(new KvStateMachine(_))
      logStore <- InMemLogStore[IO]()
      stableStore <- InMemStableStore[IO]()
      _ <- stableStore.setHardState(Term.unsafeFrom(1L), None)
      snapStore <- InMemSnapshotStore[IO]()
      // older releases snapshotted the latest appended config, so this joint one may never have committed
      _ <- snapStore.save(Snapshot[IO](1L, 1L, Stream.empty, Some(jointCfg)))
      result <- RaftNode[IO](
        cfg,
        oldCfg,
        transport,
        logStore,
        stableStore,
        sm,
        timerSvc,
        snapshotStoreOpt = Some(snapStore)
      ).use { node =>
        val firstCfgAfterSnapshot = logStore.lastIndex.flatMap { last =>
          if last.value < 2L then IO.pure(None)
          else
            logStore
              .getRange(LogIndex.unsafeFrom(2L), last)
              .map(_.find(_.logType == LogType.Configuration))
        }
        for
          _ <- node.start
          _ <- winElection(transport, 2L, List(n2, n3))
          _ <- awaitCondition(firstCfgAfterSnapshot.map(_.isDefined))
          first <- firstCfgAfterSnapshot
          uncommitted <- node.getClusterConfig
          // a joint quorum acks it, so it commits and C_new follows
          _ <- List(n2, n3).traverse_(id =>
            transport.inbox.offer(id -> AppendEntriesResponse(2L, true, 2L))
          )
          _ <- awaitCondition(node.getClusterConfig.map(_ == newCfg))
        yield (
          first.flatMap(e => ClusterConfig.decodeBytes(e.payload).toOption),
          uncommitted
        )
      }
    yield result shouldBe (Some(jointCfg), jointCfg)

    prog.unsafeRunSync()
  }

  it should "fail a direct proposal whose append overlaps shutdown instead of leaving it hanging" in {
    val n1 = NodeId("n1")
    val n2 = NodeId("n2")
    val n3 = NodeId("n3")
    val cfg = RaftConfig(
      localId = n1,
      electionTimeoutMin = 10.seconds,
      electionTimeoutMax = 20.seconds
    )

    val prog = for
      transport <- InMemTransport[IO](n1)
      timerSvc <- DefaultTimerService[IO]
      sm <- Ref
        .of[IO, Map[String, String]](Map.empty)
        .map(new KvStateMachine(_))
      inner <- InMemLogStore[IO]()
      armed <- Ref.of[IO, Boolean](false)
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      // a slow fsync: once armed, the next append parks until released
      logStore = new LogStore[IO]:
        export inner.{get, getRange, lastIndex, termAt, isEmpty}
        export inner.{truncateFrom, clear, discardBefore}
        def append(entries: Seq[Log]): IO[Unit] =
          armed.getAndSet(false).flatMap { park =>
            if park then entered.complete(()) *> release.get else IO.unit
          } *> inner.append(entries)
      stableStore <- InMemStableStore[IO]()
      result <- RaftNode[IO](
        cfg,
        ClusterConfig(Set(n1, n2, n3)),
        transport,
        logStore,
        stableStore,
        sm,
        timerSvc
      ).use { node =>
        for
          _ <- node.start
          _ <- winElection(transport, 1L, List(n2))
          // leader's own no-op is in the log
          _ <- awaitCondition(inner.lastIndex.map(_.value >= 1L))
          _ <- armed.set(true)
          proposal <- node
            .proposeAndCommit("k=v".getBytes(StandardCharsets.UTF_8))
            .timeout(5.seconds)
            .attempt
            .start
          _ <- entered.get
          _ <- node.shutdown.start
          // give a shutdown that ignores the in-flight append time to finish first
          _ <- IO.sleep(300.millis)
          _ <- release.complete(())
          res <- proposal.joinWithNever
        yield res
      }
    yield result shouldBe Left(RaftError.ProposalDropped("Node shutting down"))

    prog.unsafeRunSync()
  }

  it should "fail batched proposals the batcher holds at shutdown instead of leaving them hanging" in {
    val n1 = NodeId("n1")
    val n2 = NodeId("n2")
    val n3 = NodeId("n3")
    val cfg = RaftConfig(
      localId = n1,
      electionTimeoutMin = 10.seconds,
      electionTimeoutMax = 20.seconds,
      batching = BatchConfig(enabled = true, maxWait = 1.second)
    )

    val prog = for
      transport <- InMemTransport[IO](n1)
      timerSvc <- DefaultTimerService[IO]
      sm <- Ref
        .of[IO, Map[String, String]](Map.empty)
        .map(new KvStateMachine(_))
      logStore <- InMemLogStore[IO]()
      stableStore <- InMemStableStore[IO]()
      result <- RaftNode[IO](
        cfg,
        ClusterConfig(Set(n1, n2, n3)),
        transport,
        logStore,
        stableStore,
        sm,
        timerSvc
      ).use { node =>
        for
          _ <- node.start
          _ <- winElection(transport, 1L, List(n2))
          _ <- awaitCondition(node.getState.map(_.isInstanceOf[Leader]))
          proposal <- node
            .proposeAndCommit("k=v".getBytes(StandardCharsets.UTF_8))
            .timeout(5.seconds)
            .attempt
            .start
          // the batcher has taken it and is waiting out maxWait for more
          _ <- IO.sleep(200.millis)
          _ <- node.shutdown
          res <- proposal.joinWithNever
        yield res
      }
    yield result shouldBe Left(RaftError.ProposalDropped("Node shutting down"))

    prog.unsafeRunSync()
  }

  "RaftNode (3-node cluster)" should "commit proposeAndCommit, serve readIndex & leaseRead, and reject follower writes" in {
    val n1 = NodeId("n1")
    val n2 = NodeId("n2")
    val n3 = NodeId("n3")
    val ids = List(n1, n2, n3)
    val cluster = ClusterConfig(ids.toSet)

    val prog = for
      transports <- InMemTransport.createCluster[IO](ids)
      timerSvc <- DefaultTimerService[IO]
      sms <- ids
        .traverse(id =>
          Ref
            .of[IO, Map[String, String]](Map.empty)
            .map(r => id -> new KvStateMachine(r))
        )
        .map(_.toMap)
      resources = ids.map { id =>
        val cfg = RaftConfig(
          localId = id,
          electionTimeoutMin = 300.millis,
          electionTimeoutMax = 600.millis,
          heartbeatInterval = 40.millis,
          leaderLeaseDuration = 400.millis,
          leaseReadEnabled = true,
          checkQuorumEnabled = true
        )
        for
          logStore <- cats.effect.Resource.eval(InMemLogStore[IO]())
          stableStore <- cats.effect.Resource.eval(InMemStableStore[IO]())
          node <- RaftNode[IO](
            cfg,
            cluster,
            transports(id),
            logStore,
            stableStore,
            sms(id),
            timerSvc
          )
        yield id -> node
      }
      _ <- resources.sequence.use { nodes =>
        for
          _ <- nodes.traverse_(_._2.start)
          leaderPair <- awaitLeader(nodes)
          leaderId = leaderPair._1
          leaderNode = leaderPair._2
          // Wait for initial NoOp to commit so readIndex/leaseRead are ready
          logId1 <- leaderNode.proposeAndCommit(
            "alpha=1".getBytes(StandardCharsets.UTF_8)
          )
          logId2 <- leaderNode.proposeAndCommit(
            "beta=2".getBytes(StandardCharsets.UTF_8)
          )
          _ = logId2.index should be > logId1.index

          // Follower should reject proposeAndCommit, proposeConfChange, readIndex, and leaseRead with NotLeader
          followerNode = nodes.find(_._1 != leaderId).get._2
          followerAttempt <- followerNode
            .proposeAndCommit("bad=write".getBytes(StandardCharsets.UTF_8))
            .attempt
          _ = followerAttempt.left.toOption.get shouldBe a[RaftError.NotLeader]
          followerConfAttempt <- followerNode
            .proposeConfChange(cluster)
            .attempt
          _ = followerConfAttempt.left.toOption.get shouldBe a[
            RaftError.NotLeader
          ]
          followerReadAttempt <- followerNode.readIndex.attempt
          _ = followerReadAttempt.left.toOption.get shouldBe a[
            RaftError.NotLeader
          ]
          followerLeaseAttempt <- followerNode.leaseRead.attempt
          _ = followerLeaseAttempt.left.toOption.get shouldBe a[
            RaftError.NotLeader
          ]

          // Quorum ReadIndex
          rIdx <- leaderNode.readIndex
          _ = rIdx should be >= logId2.index

          // Fast LeaseRead
          leaseIdxOpt <- leaderNode.leaseRead
          _ = leaseIdxOpt shouldBe defined
          _ = leaseIdxOpt.get should be >= logId2.index

          // Verify all 3 state machines converge
          _ <- awaitCondition(
            ids.forallM(id =>
              sms(id).currentMap.map(_ == Map("alpha" -> "1", "beta" -> "2"))
            )
          )
        yield ()
      }
    yield ()

    prog.unsafeRunSync()
  }

  it should "auto-finalize Joint Consensus (C_old,new -> C_new), transfer leadership, and stream snapshots to lagging peers" in {
    val n1 = NodeId("n1")
    val n2 = NodeId("n2")
    val n3 = NodeId("n3")
    val n4 = NodeId("n4")
    val allIds = List(n1, n2, n3, n4)
    val initialCluster = ClusterConfig(Set(n1, n2, n3))

    val prog = for
      transports <- InMemTransport.createCluster[IO](allIds)
      timerSvc <- DefaultTimerService[IO]
      sms <- allIds
        .traverse(id =>
          Ref
            .of[IO, Map[String, String]](Map.empty)
            .map(r => id -> new KvStateMachine(r))
        )
        .map(_.toMap)
      snapStores <- allIds
        .traverse(id => InMemSnapshotStore[IO]().map(id -> _))
        .map(_.toMap)
      logStores <- allIds
        .traverse(id => InMemLogStore[IO]().map(id -> _))
        .map(_.toMap)
      stableStores <- allIds
        .traverse(id => InMemStableStore[IO]().map(id -> _))
        .map(_.toMap)
      mkNode = (id: NodeId, cl: ClusterConfig) =>
        val cfg = RaftConfig(
          localId = id,
          electionTimeoutMin = 300.millis,
          electionTimeoutMax = 600.millis,
          heartbeatInterval = 40.millis,
          compaction = CompactionConfig(
            level = CompactionLevel.Custom,
            snapshotChunkSize = 32,
            retainedEntries = 0L,
            policy = Some(CompactionPolicy.threshold[IO](10L))
          )
        )
        RaftNode[IO](
          cfg,
          cl,
          transports(id),
          logStores(id),
          stableStores(id),
          sms(id),
          timerSvc,
          snapshotStoreOpt = Some(snapStores(id))
        )
      _ <- List(n1, n2, n3)
        .traverse(id => mkNode(id, initialCluster).map(id -> _))
        .use { initialNodes =>
          for
            // Start only n1, n2, n3 initially; write 15 entries to trigger compaction!
            _ <- initialNodes.traverse_(_._2.start)
            leaderPair <- awaitLeader(initialNodes)
            leaderId = leaderPair._1
            leaderNode = leaderPair._2
            _ <- (1 to 15).toList.traverse_ { i =>
              leaderNode.proposeAndCommit(
                s"k$i=v$i".getBytes(StandardCharsets.UTF_8)
              )
            }
            // Verify leader took a snapshot via CompactionManager
            leaderSnaps <- snapStores(leaderId).list
            _ = leaderSnaps should not be empty

            // Now start n4 and expand cluster to {n1, n2, n3, n4} via Joint Consensus!
            expandedCluster = ClusterConfig(Set(n1, n2, n3, n4))
            _ <- mkNode(n4, expandedCluster).use { node4 =>
              for
                _ <- node4.start
                confLogId <- leaderNode.proposeConfChange(expandedCluster)
                _ = confLogId.index should be > 15L
                finalCfg <- leaderNode.getClusterConfig
                _ = finalCfg.isInJointConsensus shouldBe false
                _ = finalCfg.voters shouldBe Set(n1, n2, n3, n4)

                // Verify n4 received the compacted snapshot via SnapshotTransfer + post-snapshot entries!
                _ <- leaderNode.proposeAndCommit(
                  "afterSnap=ok".getBytes(StandardCharsets.UTF_8)
                )
                _ <- awaitCondition(
                  sms(n4).currentMap.map { m =>
                    m.get("k1").contains("v1") &&
                    m.get("k15").contains("v15") &&
                    m.get("afterSnap").contains("ok")
                  }
                )

                // Transfer leadership to another voter
                targetId = (Set(n1, n2, n3) - leaderId).head
                _ <- leaderNode.transferLeadership(targetId)
                _ <- awaitCondition(
                  initialNodes.find(_._1 == targetId).get._2.getState.map {
                    case _: Leader => true
                    case _         => false
                  }
                )
              yield ()
            }
          yield ()
        }
    yield ()

    prog.unsafeRunSync()
  }
