package ssbudget.backend.service

import ssbudget.shared.model.*

import java.time.LocalDate

/** Finds the regular payments in the bank entries: the proposals for the list of subscriptions. Pure, as [[SubscriptionMath]]. */
object RegularPayments {

  /** The regular payments that no subscription holds and that came in the last year: the proposals for the list.
    *
    * Two payments belong together when two of these three are the same: the title, the amount, the account. Alone that says nothing (each second
    * purchase in the same shop fits), so the days must also be regular: a month apart, or a year. The steps go from the strongest sign to the
    * weakest, and a payment is in one proposal only:
    *
    *   1. title and account, when the price changed: most payments have the price of the one before (this leaves out the bills, whose amount is
    *      always different);
    *   1. title and amount, on any account. Titles with one word in common are the same (`GOOGLE *Google One`, `Google GOOGLE*ONE 18M`); when that is
    *      not regular, each exact title alone;
    *   1. amount and account, with any titles: monthly, and three payments at least.
    *
    * @param free
    *   the payments that nothing accounts for ([[ChargeOwner]])
    * @param all
    *   all payments, to see if a text needs its amount
    */
  def proposals(free: List[Charge], all: List[Charge], today: LocalDate): List[UnlistedCharge] = {
    type Group = List[Charge]

    def cadence(g: Group): Option[SubscriptionCadence] = cadenceOf(g.map(_.day))
    def regular(g: Group): Boolean                     = cadence(g).isDefined

    val changedPrice: List[Charge] => List[Group] = _.groupBy(c => (c.title, c.accountUid, c.currency)).values.toList
      .filter(g => g.size >= 3 && g.map(_.amountCents).distinct.size > 1 && regular(g) && mostlySamePrice(g))

    val sameAmount: List[Charge] => List[Group] = _.groupBy(c => (c.amountCents, c.currency)).values.toList
      .filter(_.size > 1)
      .flatMap(byWords)
      .flatMap(g => if regular(g) then List(g) else g.groupBy(_.title).values.toList.filter(regular))

    val sameAmountAndAccount: List[Charge] => List[Group] = _.groupBy(c => (c.amountCents, c.currency, c.accountUid)).values.toList
      .filter(g => g.map(_.day).distinct.size >= 3 && cadence(g).contains(SubscriptionCadence.Monthly))

    val (groups, _) = List(changedPrice, sameAmount, sameAmountAndAccount).foldLeft((List.empty[Group], free.filterNot(_.refund))) {
      case ((found, left), step) =>
        val next = step(left)
        val used = next.flatten.map(_.id).toSet
        (found ++ next, left.filterNot(c => used(c.id)))
    }

    val payments = all.filterNot(_.refund)
    groups
      .flatMap(g => cadence(g).flatMap(proposal(g, _, payments)))
      .filter(p => p.days.head.isAfter(today.minusDays(365)))
      // Two payments that did not go on are no sign of a subscription.
      .filter(p => p.proved || !p.stopped(today))
      .sortBy(p => (p.stopped(today), !p.proved, p.cadence.ordinal, -p.days.head.toEpochDay, p.text))
  }

  /** None = no filter can hold these payments (their text is too short), or they are regular by chance: the same price twice, a year apart, in a shop
    * that has other payments.
    */
  private def proposal(group: List[Charge], cadence: SubscriptionCadence, all: List[Charge]): Option[UnlistedCharge] = {
    val newest               = group.sortBy(-_.day.toEpochDay)
    val inGroup              = group.map(_.id).toSet
    val texts                = newest.distinctBy(_.title)
    // A title that holds another title of the group adds nothing.
    val needed               = texts.filterNot(t => texts.exists(o => o.title != t.title && t.title.contains(o.title)))
    // Titles that differ only at their end (a date, the number of a payment) need one filter: the start that they share.
    val shared               = Option.when(needed.size > 1)(needed.map(_.merchant).reduce(sharedStart)).filter { start =>
      val folded = Charge.fold(start)
      // One word alone ("Google") would also take later payments of another kind.
      longWords(folded).size >= 2 && wordsOf(folded).nonEmpty && !all.exists(c => c.foldedText.contains(folded) && !inGroup(c.id))
    }
    // The shop has other payments: the text alone would take them too.
    def hasOthers(t: Charge) = all.exists(c => c.foldedText.contains(t.title) && !inGroup(c.id))
    val inBusyShop           = shared.isEmpty && needed.forall(hasOthers)
    val filters              = shared
      .map(start => List(PaymentFilter(start, None)))
      .getOrElse(needed.flatMap { t =>
        // Another payment with this text: the filter needs the amount.
        if hasOthers(t) then newest
          .filter(_.foldedText.contains(t.title))
          .map(_.amountCents)
          .distinct
          .map(a => PaymentFilter(t.merchant, Some(a)))
        else List(PaymentFilter(t.merchant, None))
      })
    PaymentFilters
      .of(filters)
      .toOption
      .map(UnlistedCharge(newest.head.merchant, _, newest.map(_.amountCents).distinct, newest.head.currency, newest.map(_.day).distinct, cadence))
      .filterNot(p => !p.proved && p.cadence == SubscriptionCadence.Yearly && inBusyShop)
  }

  /** The start that two texts share, in full words. */
  private def sharedStart(a: String, b: String): String = {
    val same = a.zip(b).takeWhile { case (x, y) => x.toLower == y.toLower }.size
    val cut  = List(a, b).exists(t => t.length > same && !t.charAt(same).isWhitespace)
    val head = a.take(same)
    (if cut then head.take(head.lastIndexOf(' ') + 1) else head).trim
  }

  /** At least half of the payments have the price of the one before. */
  private def mostlySamePrice(g: List[Charge]): Boolean = {
    val byDay = g.sortBy(_.day.toEpochDay)
    byDay.zip(byDay.drop(1)).count { case (a, b) => a.amountCents == b.amountCents } * 2 >= g.size - 1
  }

  /** Splits charges into groups whose titles are equal or have a word in common, directly or through another title of the group. */
  private def byWords(charges: List[Charge]): List[List[Charge]] =
    charges
      .foldLeft(List.empty[(Set[String], List[Charge])]) { (groups, c) =>
        val keys            = wordsOf(c.title) + c.title
        val (joined, apart) = groups.partition(_._1.exists(keys))
        (joined.flatMap(_._1).toSet ++ keys, c :: joined.flatMap(_._2)) :: apart
      }
      .map(_._2)

  // Words that name the way of the payment and not the merchant.
  private val notAMerchant = Set("paypal", "payment", "card", "cardpayment", "transfer", "polska", "http", "https")

  private def longWords(folded: String): Set[String] = folded.split("[^a-z]+").filter(_.length >= 4).toSet
  private def wordsOf(title: String): Set[String]    = longWords(title) -- notAMerchant

  /** None = the days are not regular. */
  private[backend] def cadenceOf(days: List[LocalDate]): Option[SubscriptionCadence] = {
    val sorted                        = days.distinct.sortBy(_.toEpochDay)
    val steps                         = sorted.zip(sorted.drop(1))
    def count(c: SubscriptionCadence) = steps.count { case (from, to) => c.follows(from, to) }
    if steps.isEmpty then None
    else if count(SubscriptionCadence.Yearly) == steps.size then Some(SubscriptionCadence.Yearly)
    // One pause in a long row, or one extra payment, does not make it irregular.
    else if count(SubscriptionCadence.Monthly) * 3 >= steps.size * 2 then Some(SubscriptionCadence.Monthly)
    else None
  }
}
