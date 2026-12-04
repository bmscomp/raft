package raft.logic

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import raft.state.*
import raft.state.NodeState.*
import raft.message.*
import raft.message.RaftMessage.*
import raft.effect.Effect.*

/** End-to-end pure protocol tests for Linearizable Reads (`ReadIndex`, §6.4).
  */
class ReadIndexSpec extends AnyFlatSpec with Matchers:

  val node1 = NodeId("node-1")
  val node2 = NodeId("node-2")
  val node3 = NodeId("node-3")

  val cluster = ClusterConfig(Set(node1, node2, node3))
  val config = RaftConfig(localId = node1, preVoteEnabled = false)

  private val termAt100: Long => Option[Long] = {
    case 100L => Some(5L)
    case _    => None
  }

  private val leader5 = Leader(
    term = 5,
    nextIndex = Map(node2 -> 101L, node3 -> 101L),
    matchIndex = Map(node2 -> 100L, node3 -> 100L),
    commitIndex = 100L
  )

  private def leaderStep(
      state: NodeState,
      msg: RaftMessage,
      sender: Option[NodeId] = None
  ) =
    RaftLogic.onMessage(
      state,
      msg,
      config,
      lastLogIndex = 100L,
      lastLogTerm = 5L,
      clusterSize = 3,
      getTermAt = termAt100,
      sender = sender,
      clusterOpt = Some(cluster)
    )

  private def followerStep(state: NodeState, msg: RaftMessage) =
    RaftLogic.onMessage(
      state,
      msg,
      RaftConfig(localId = node2, preVoteEnabled = false),
      lastLogIndex = 100L,
      lastLogTerm = 5L,
      clusterSize = 3,
      getTermAt = termAt100
    )

  private def readyIds(effects: List[raft.effect.Effect]): List[String] =
    effects.collect { case ReadIndexReady(id, _) => id }

  "ReadIndex on multi-node Leader" should "probe every voter with the read ctx and emit ReadIndexReady upon a quorum of matching echoes" in {
    val step1 = leaderStep(leader5, ReadIndexRequest("read-123"))

    step1.effects should contain(ConfirmLeadership(5L, "read-123"))
    step1.state.asInstanceOf[Leader].pendingReads should contain key "read-123"

    val probes = step1.effects.collect {
      case SendMessage(peer, p: ReadIndexHeartbeatRequest) => peer -> p
    }.toMap
    probes.keySet shouldBe Set(node2, node3)
    probes(node2) shouldBe ReadIndexHeartbeatRequest(5L, node1, "read-123")

    // Follower node-2 recognises the leader and echoes the ctx, touching no log state.
    val followerAck = followerStep(
      Follower(term = 5, votedFor = Some(node1), leaderId = Some(node1)),
      probes(node2)
    )
    followerAck.effects shouldBe List(
      ResetElectionTimer,
      SendMessage(node1, ReadIndexHeartbeatResponse(5L, "read-123"))
    )

    // node-2 echo -> quorum {node-1, node-2} reached.
    val step2 = leaderStep(
      step1.state,
      ReadIndexHeartbeatResponse(5L, "read-123"),
      Some(node2)
    )

    step2.effects shouldBe List(ReadIndexReady("read-123", 100L))
    step2.state.asInstanceOf[Leader].pendingReads should not contain key(
      "read-123"
    )
  }

  it should "not confirm a pending read from successful AppendEntriesResponses (possibly stale heartbeat acks)" in {
    val step1 = leaderStep(leader5, ReadIndexRequest("read-stale"))
    val staleAck = AppendEntriesResponse(5L, success = true, matchIndex = 100L)

    val step2 = leaderStep(step1.state, staleAck, Some(node2))
    val step3 = leaderStep(step2.state, staleAck, Some(node3))

    readyIds(step2.effects ++ step3.effects) shouldBe empty
    step3.state.asInstanceOf[Leader].pendingReads should contain key
      "read-stale"
  }

  it should "ignore echoes with an unknown ctx or a lower term" in {
    val step1 = leaderStep(leader5, ReadIndexRequest("read-x"))

    val wrongCtx = leaderStep(
      step1.state,
      ReadIndexHeartbeatResponse(5L, "other-read"),
      Some(node2)
    )
    wrongCtx.state shouldBe step1.state
    wrongCtx.effects shouldBe empty

    val lowerTerm = leaderStep(
      step1.state,
      ReadIndexHeartbeatResponse(4L, "read-x"),
      Some(node2)
    )
    lowerTerm.state shouldBe step1.state
    lowerTerm.effects shouldBe empty
  }

  it should "step down and reject the pending read on a higher-term echo" in {
    val step1 = leaderStep(leader5, ReadIndexRequest("read-x"))

    val step2 = leaderStep(
      step1.state,
      ReadIndexHeartbeatResponse(6L, "read-x"),
      Some(node2)
    )

    step2.state shouldBe a[Follower]
    step2.state.term shouldBe 6L
    step2.effects should contain(StopLeader)
    step2.effects should contain(PersistHardState(6L, None))
    step2.effects.collect { case r: ReadIndexRejected => r.id } shouldBe List(
      "read-x"
    )
    readyIds(step2.effects) shouldBe empty
  }

  it should "re-send probes for pending reads on heartbeat timeout so a lost probe cannot strand the read" in {
    val step1 = leaderStep(leader5, ReadIndexRequest("read-retry"))
    // step1 probes are lost in the network.

    val hb = leaderStep(step1.state, HeartbeatTimeout)
    val resent = hb.effects.collect {
      case SendMessage(peer, p: ReadIndexHeartbeatRequest) => peer -> p
    }
    resent.map(_._1).toSet shouldBe Set(node2, node3)
    resent.map(_._2).toSet shouldBe Set(
      ReadIndexHeartbeatRequest(5L, node1, "read-retry")
    )
    hb.effects should contain(ResetHeartbeatTimer)

    val done = leaderStep(
      hb.state,
      ReadIndexHeartbeatResponse(5L, "read-retry"),
      Some(node3)
    )
    done.effects shouldBe List(ReadIndexReady("read-retry", 100L))
  }

  "HeartbeatTimeout on a multi-node Leader" should "send per-peer heartbeats anchored at nextIndex - 1 with leaderCommit clamped to it" in {
    val lagging = Leader(
      term = 5,
      nextIndex = Map(node2 -> 101L, node3 -> 51L),
      commitIndex = 100L
    )
    val hb = RaftLogic.onMessage(
      lagging,
      HeartbeatTimeout,
      config,
      lastLogIndex = 100L,
      lastLogTerm = 5L,
      clusterSize = 3,
      getTermAt = {
        case 100L => Some(5L)
        case 50L  => Some(3L)
        case _    => None
      },
      clusterOpt = Some(cluster)
    )
    val heartbeats = hb.effects.collect {
      case SendMessage(peer, ae: AppendEntriesRequest) => peer -> ae
    }.toMap
    heartbeats(node2) shouldBe AppendEntriesRequest(
      5L,
      node1,
      100L,
      5L,
      Nil,
      100L
    )
    heartbeats(node3) shouldBe AppendEntriesRequest(
      5L,
      node1,
      50L,
      3L,
      Nil,
      50L
    )

    // node-2 verifies the prefix and learns the commit index from the heartbeat.
    followerStep(
      Follower(term = 5, votedFor = Some(node1), leaderId = Some(node1)),
      heartbeats(node2)
    ).effects should contain(CommitEntries(LogIndex.unsafeFrom(100L)))
  }

  "ReadIndexHeartbeatRequest on a non-leader" should "be rejected with the own term when stale and recognise the leader otherwise" in {
    val probe = ReadIndexHeartbeatRequest(5L, node1, "c")

    val newerFollower =
      Follower(term = 6, votedFor = None, leaderId = Some(node3))
    val stale = followerStep(newerFollower, probe)
    stale.state shouldBe newerFollower
    stale.effects shouldBe List(
      SendMessage(node1, ReadIndexHeartbeatResponse(6L, "c"))
    )

    val sameTerm = followerStep(
      Follower(
        term = 5,
        votedFor = Some(node1),
        leaderId = None,
        commitIndex = 7L
      ),
      probe
    )
    sameTerm.state shouldBe Follower(5, Some(node1), Some(node1), 7L)
    sameTerm.effects shouldBe List(
      ResetElectionTimer,
      SendMessage(node1, ReadIndexHeartbeatResponse(5L, "c"))
    )

    val olderCandidate = followerStep(Candidate(4, Set(node2), 7L), probe)
    olderCandidate.state shouldBe Follower(5, None, Some(node1), 7L)
    olderCandidate.effects shouldBe List(
      PersistHardState(5L, None),
      ResetElectionTimer,
      SendMessage(node1, ReadIndexHeartbeatResponse(5L, "c"))
    )
  }

  "ReadIndexHeartbeatRequest on a leader" should "be ignored at the same term and depose an older-term leader" in {
    val sameTermLeader = Leader(term = 5, commitIndex = 7L)
    val ignored =
      followerStep(sameTermLeader, ReadIndexHeartbeatRequest(5L, node1, "c"))
    ignored.state shouldBe sameTermLeader
    ignored.effects shouldBe empty

    val olderLeader = Leader(
      term = 4,
      commitIndex = 7L,
      pendingReads = Map("r" -> PendingRead("r", 7L, Set(node2)))
    )
    val deposed =
      followerStep(olderLeader, ReadIndexHeartbeatRequest(5L, node1, "c"))
    deposed.state shouldBe Follower(5, None, Some(node1), 7L)
    deposed.effects should contain(StopLeader)
    deposed.effects.collect { case r: ReadIndexRejected => r.id } shouldBe List(
      "r"
    )
    deposed.effects.last shouldBe SendMessage(
      node1,
      ReadIndexHeartbeatResponse(5L, "c")
    )
  }

  "ReadIndex on freshly elected Leader with commitIndex == 0 and uncommitted NoOp" should "reject until NoOp commits" in {
    val newLeader = Leader(
      term = 2,
      nextIndex = Map(node2 -> 2L, node3 -> 2L),
      matchIndex = Map(node2 -> 0L, node3 -> 0L),
      commitIndex = 0L
    )

    val trans = RaftLogic.onMessage(
      newLeader,
      ReadIndexRequest("before-noop"),
      config,
      lastLogIndex = 1L,
      lastLogTerm = 2L,
      clusterSize = 3,
      getTermAt = { case 1L => Some(2L); case _ => None },
      clusterOpt = Some(cluster)
    )

    trans.effects.collectFirst { case r: ReadIndexRejected =>
      r.id
    } shouldBe Some("before-noop")
  }

  "ReadIndex on single-node Leader" should "return ReadIndexReady immediately without network round-trip" in {
    val singleCluster = ClusterConfig(Set(node1))
    val leader = Leader(term = 5, commitIndex = 42L)

    val trans = RaftLogic.onMessage(
      leader,
      ReadIndexRequest("single-read"),
      config,
      lastLogIndex = 42L,
      lastLogTerm = 5L,
      clusterSize = 1,
      getTermAt = _ => Some(5L),
      clusterOpt = Some(singleCluster)
    )

    trans.effects should contain(ReadIndexReady("single-read", 42L))
  }

  "ReadIndex on Leader before current-term commit (§5.4.2)" should "reject until current-term entry commits" in {
    val leader = Leader(term = 5, commitIndex = 10L)

    val trans = RaftLogic.onMessage(
      leader,
      ReadIndexRequest("early-read"),
      config,
      lastLogIndex = 10L,
      lastLogTerm = 4L,
      clusterSize = 3,
      getTermAt = { case 10L => Some(4L); case _ => None },
      clusterOpt = Some(cluster)
    )

    val rejected = trans.effects.collectFirst { case r: ReadIndexRejected =>
      r
    }
    rejected shouldBe defined
    rejected.get.id shouldBe "early-read"
  }

  "ReadIndex on Follower" should "reject with known leader hint" in {
    val follower = Follower(term = 5, votedFor = None, leaderId = Some(node2))

    val trans = RaftLogic.onMessage(
      follower,
      ReadIndexRequest("read-456"),
      config,
      lastLogIndex = 10L,
      lastLogTerm = 5L,
      clusterSize = 3
    )

    val rejected = trans.effects.collectFirst { case r: ReadIndexRejected =>
      r
    }
    rejected shouldBe defined
    rejected.get.id shouldBe "read-456"
    rejected.get.leaderHint shouldBe Some(node2)
  }

  "ReadIndex on Candidate" should "reject during election" in {
    val candidate = Candidate(term = 5, votesReceived = Set(node1))

    val trans = RaftLogic.onMessage(
      candidate,
      ReadIndexRequest("read-abc"),
      config,
      lastLogIndex = 10L,
      lastLogTerm = 5L,
      clusterSize = 3
    )

    val rejected = trans.effects.collectFirst { case r: ReadIndexRejected =>
      r
    }
    rejected shouldBe defined
    rejected.get.id shouldBe "read-abc"
    rejected.get.leaderHint shouldBe None
  }
