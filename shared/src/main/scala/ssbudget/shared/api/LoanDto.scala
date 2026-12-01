package ssbudget.shared.api

import io.circe.Codec

/** A change of a loan by hand on the Accounts page: its name, its payment text and its full credit amount. Rates and statements are recorded over
  * MCP.
  */
final case class UpdateLoan(name: String, paymentText: String, amountCents: Option[Long]) derives Codec.AsObject
