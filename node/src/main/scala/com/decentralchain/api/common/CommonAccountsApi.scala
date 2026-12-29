package com.decentralchain.api.common

import com.google.common.collect.AbstractIterator
import com.decentralchain.account.{Address, Alias}
import com.decentralchain.api.common.AddressPortfolio.{assetBalanceIterator, nftIterator}
import com.decentralchain.api.common.lease.AddressLeaseInfo
import com.decentralchain.common.state.ByteStr
import com.decentralchain.database.{AddressId, DBExt, DBResource, KeyTag, Keys, RDB}
import com.decentralchain.features.BlockchainFeatures
import com.decentralchain.lang.ValidationError
import com.decentralchain.state.{AccountScriptInfo, AssetDescription, Blockchain, DataEntry, SnapshotBlockchain}
import com.decentralchain.transaction.Asset.IssuedAsset
import monix.eval.Task
import monix.reactive.Observable
import org.rocksdb.RocksIterator

import java.nio.charset.StandardCharsets
import java.util.regex.Pattern
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*

trait CommonAccountsApi {
  import CommonAccountsApi.*

  def balance(address: Address, confirmations: Int = 0): Long

  def effectiveBalance(address: Address, confirmations: Int = 0): Long

  def balanceDetails(address: Address): Either[String, BalanceDetails]

  def assetBalance(address: Address, asset: IssuedAsset): Long

  def portfolio(address: Address): Observable[Seq[(IssuedAsset, Long)]]

  def nftList(address: Address, after: Option[IssuedAsset]): Observable[Seq[(IssuedAsset, AssetDescription)]]

  def script(address: Address): Option[AccountScriptInfo]

  def data(address: Address, key: String): Option[DataEntry[?]]

  def dataStream(address: Address, regex: Option[String]): Observable[DataEntry[?]]

  def activeLeases(address: Address): Observable[LeaseInfo]

  def leaseInfo(leaseId: ByteStr): Option[LeaseInfo]

  def resolveAlias(alias: Alias): Either[ValidationError, Address]
}

object CommonAccountsApi {
  final case class BalanceDetails(regular: Long, generating: Long, available: Long, effective: Long, leaseIn: Long, leaseOut: Long)

  def apply(
      compositeBlockchain: () => SnapshotBlockchain,
      rdb: RDB,
      blockchain: Blockchain
  ): CommonAccountsApi = new CommonAccountsApi {

    override def balance(address: Address, confirmations: Int = 0): Long =
      blockchain.regularBalance(address, blockchain.height, confirmations)

    override def effectiveBalance(address: Address, confirmations: Int = 0): Long = {
      blockchain.effectiveBalance(address, confirmations)
    }

    override def balanceDetails(address: Address): Either[String, BalanceDetails] = {
      val portfolio = blockchain.dccPortfolio(address)
      val isBanned  = blockchain.hasBannedEffectiveBalance(address)
      portfolio
        .effectiveBalance(isBanned)
        .map(effectiveBalance =>
          BalanceDetails(
            portfolio.balance,
            blockchain.generatingBalance(address),
            portfolio.balance - portfolio.generationDeposit - portfolio.lease.out,
            effectiveBalance,
            portfolio.lease.in,
            portfolio.lease.out
          )
        )
    }

    override def assetBalance(address: Address, asset: IssuedAsset): Long = blockchain.balance(address, asset)

    override def portfolio(address: Address): Observable[Seq[(IssuedAsset, Long)]] = {
      val featureNotActivated                       = !blockchain.isFeatureActivated(BlockchainFeatures.ReduceNFTFee)
      val compBlockchain                            = compositeBlockchain()
      def includeNft(assetId: IssuedAsset): Boolean =
        featureNotActivated || !compBlockchain.assetDescription(assetId).exists(_.nft)

      rdb.db.resourceObservable.flatMap { resource =>
        Observable.fromIterator(Task(assetBalanceIterator(resource, address, compBlockchain.snapshot, includeNft)))
      }
    }

    override def nftList(address: Address, after: Option[IssuedAsset]): Observable[Seq[(IssuedAsset, AssetDescription)]] = {
      rdb.db.resourceObservable(rdb.apiHandle.handle).flatMap { resource =>
        Observable
          .fromIterator(Task(nftIterator(resource, address, compositeBlockchain().snapshot, after, blockchain.assetDescription)))
      }
    }

    override def script(address: Address): Option[AccountScriptInfo] = blockchain.accountScript(address)

    override def data(address: Address, key: String): Option[DataEntry[?]] =
      blockchain.accountData(address, key)

    override def dataStream(address: Address, regex: Option[String]): Observable[DataEntry[?]] = Observable.defer {
      val pattern         = regex.map(_.r.pattern)
      val entriesFromDiff = compositeBlockchain().snapshot.accountData
        .get(address)
        .fold(Array.empty[DataEntry[?]])(_.filter { case (k, _) => keyMatches(pattern, k) }.values.toArray.sortBy(_.key))

      rdb.db.resourceObservable.flatMap { dbResource =>
        dbResource.get(Keys.addressId(address)).fold(Observable.fromIterable(entriesFromDiff)) { addressId =>
          Observable
            .fromIterator(
              Task(new AddressDataIterator(dbResource, addressId, entriesFromDiff, pattern).asScala)
            )
            .filterNot(_.isEmpty)
        }
      }
    }

    override def resolveAlias(alias: Alias): Either[ValidationError, Address] = blockchain.resolveAlias(alias)

    override def activeLeases(address: Address): Observable[LeaseInfo] =
      AddressLeaseInfo.activeLeases(rdb, compositeBlockchain().snapshot, address)

    def leaseInfo(leaseId: ByteStr): Option[LeaseInfo] =
      blockchain.leaseDetails(leaseId).map(LeaseInfo.fromLeaseDetails(leaseId, _))
  }

  // The pattern comes from the API caller, and a backtracking regex can take exponential time on a short key.
  // The regex engine reads its input through charAt, so limiting the reads per key bounds the work.
  private val MaxReadsPerKey = 1000000

  private final class BoundedCharSequence(value: String) extends CharSequence {
    private var reads = 0

    override def length(): Int = value.length

    override def charAt(index: Int): Char = {
      reads += 1
      if (reads > MaxReadsPerKey) throw new IllegalStateException("Key pattern is too expensive to evaluate")
      value.charAt(index)
    }

    override def subSequence(start: Int, end: Int): CharSequence = value.subSequence(start, end)
    override def toString: String                                = value
  }

  private def keyMatches(pattern: Option[Pattern], key: String): Boolean =
    pattern.forall(_.matcher(new BoundedCharSequence(key)).matches())

  private class AddressDataIterator(
      db: DBResource,
      addressId: AddressId,
      entriesFromDiff: Array[DataEntry[?]],
      pattern: Option[Pattern]
  ) extends AbstractIterator[DataEntry[?]] {
    private val prefix: Array[Byte] = KeyTag.Data.prefixBytes ++ addressId.toByteArray

    private val length: Int = entriesFromDiff.length

    db.withSafePrefixIterator(_.seek(prefix))(())

    private var nextIndex                         = 0
    private var nextDbEntry: Option[DataEntry[?]] = None

    @tailrec
    private def doComputeNext(iter: RocksIterator): DataEntry[?] =
      nextDbEntry match {
        case Some(dbEntry) =>
          if (nextIndex < length) {
            val entryFromDiff = entriesFromDiff(nextIndex)
            if (entryFromDiff.key < dbEntry.key) {
              nextIndex += 1
              entryFromDiff
            } else if (entryFromDiff.key == dbEntry.key) {
              nextIndex += 1
              nextDbEntry = None
              entryFromDiff
            } else {
              nextDbEntry = None
              dbEntry
            }
          } else {
            nextDbEntry = None
            dbEntry
          }
        case None =>
          if (!iter.isValid) {
            if (nextIndex < length) {
              nextIndex += 1
              entriesFromDiff(nextIndex - 1)
            } else {
              endOfData()
            }
          } else {
            val dataKey = new String(iter.key().drop(prefix.length), StandardCharsets.UTF_8)
            if (keyMatches(pattern, dataKey)) {
              nextDbEntry = Option(iter.value()).map { arr =>
                Keys.data(addressId, dataKey).parse(arr).entry
              }
            }
            iter.next()
            doComputeNext(iter)
          }
      }

    override def computeNext(): DataEntry[?] =
      db.withSafePrefixIterator(doComputeNext)(endOfData())
  }
}
