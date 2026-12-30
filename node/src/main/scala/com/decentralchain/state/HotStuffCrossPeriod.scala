package com.decentralchain.state

import com.decentralchain.block.FinalizationVoting
import com.decentralchain.consensus.hotstuff.HotStuffEquivocationProof
import com.decentralchain.crypto.bls.BlsPublicKey

/** Equivocation evidence that crosses a generation-period boundary (AUD-106).
  *
  * A proof names its offender by position in the committee of the period whose epoch the votes signed. Penalties and
  * exclusions are recorded against positions in the committee of the period that carries the proof. In the first blocks
  * of a period, and from `hot-stuff-cross-period-evidence-height`, a block may also carry a proof from the period just
  * before; the offender is then found by address in the carrying period's committee.
  */
object HotStuffCrossPeriod {

  /** The most blocks at the start of a period that accept the previous period's proofs. */
  val MaxWindow = 100

  /** `MaxWindow`, or half the period for periods shorter than twice that. */
  def windowLength(periodLength: Int): Int = math.max(1, math.min(MaxWindow, periodLength / 2))

  /** Whether the block at `height`, which belongs to `period`, may carry proofs from the period before it. */
  def acceptsPreviousPeriod(activationHeight: Int, period: GenerationPeriod, height: Height): Boolean =
    height.toInt >= activationHeight && period.index > 0 && height.toInt - period.start.toInt < windowLength(period.length)

  /** The offender's position in `period`'s committee and the BLS key its votes must verify against, for a proof carried
    * by the block at `height`. Used by both block validation and block production.
    */
  def resolve(
      blockchain: Blockchain,
      period: GenerationPeriod,
      height: Height,
      proof: HotStuffEquivocationProof
  ): Either[String, (index: GeneratorIndex, blsPublicKey: BlsPublicKey)] = {
    val committee = blockchain.committedGenerators(period)
    val voter     = proof.voterIndex

    def outside(size: Int) = s"Equivocation proof voter index $voter outside committee (size $size)"

    val previous = period.prev.filter { p =>
      proof.committeeEpoch == p.index &&
      acceptsPreviousPeriod(blockchain.settings.functionalitySettings.hotStuffCrossPeriodEvidenceHeight, period, height)
    }

    if (proof.committeeEpoch == period.index)
      committee.lift(voter).map { case (_, key) => (index = GeneratorIndex(voter), blsPublicKey = key) }.toRight(outside(committee.size))
    else
      previous match {
        case None =>
          Left(s"Equivocation proof epoch ${proof.committeeEpoch} does not match block generation period ${period.index}")
        case Some(prev) =>
          val prevCommittee = blockchain.committedGenerators(prev)
          for {
            offender <- prevCommittee.lift(voter).toRight(outside(prevCommittee.size))
            _        <- Either.cond(
              !blockchain.conflictGenerators(prev).all.contains(GeneratorIndex(voter)),
              (),
              s"Voter $voter was already excluded as a conflict generator in the previous period"
            )
            index = committee.indexWhere(_._1 == offender._1)
            _ <- Either.cond(index >= 0, (), s"Previous-period voter $voter is not committed to the current period, no deposit to forfeit")
          } yield (index = GeneratorIndex(index), blsPublicKey = offender._2)
      }
  }
}

/** Translates the voter index of a previous-period proof to the carrying period's committee. Proofs of any other epoch
  * keep their own index, so [[ConflictIndexMapping.Identity]] is what every block without such a proof gets.
  */
case class ConflictIndexMapping(previousEpoch: Int, previousToCurrent: Map[Int, GeneratorIndex]) {
  def indexOf(proof: HotStuffEquivocationProof): Option[GeneratorIndex] =
    if (proof.committeeEpoch == previousEpoch) previousToCurrent.get(proof.voterIndex)
    else Some(GeneratorIndex(proof.voterIndex))

  /** Same order as `FinalizationVoting.allConflictGeneratorIndexes`, which is persisted. */
  def conflictIndexes(voting: FinalizationVoting): Seq[GeneratorIndex] =
    voting.conflict.map(_.endorserIndex) ++ voting.hotstuffConflicts.flatMap(indexOf)
}

object ConflictIndexMapping {
  val Identity: ConflictIndexMapping = ConflictIndexMapping(-1, Map.empty)

  def apply(blockchain: Blockchain, period: GenerationPeriod): ConflictIndexMapping =
    period.prev.fold(Identity) { prev =>
      val current = blockchain.committedGenerators(period).iterator.map(_._1).zipWithIndex.toMap
      val mapped  = blockchain.committedGenerators(prev).iterator.zipWithIndex.flatMap { case ((address, _), i) =>
        current.get(address).map(c => i -> GeneratorIndex(c))
      }
      ConflictIndexMapping(prev.index, mapped.toMap)
    }

  /** Conflict generators of a block of `period`, as positions in that period's committee. */
  def conflictIndexes(blockchain: Blockchain, period: GenerationPeriod, voting: FinalizationVoting): Seq[GeneratorIndex] =
    if (voting.hotstuffConflicts.forall(_.committeeEpoch == period.index)) voting.allConflictGeneratorIndexes
    else apply(blockchain, period).conflictIndexes(voting)
}
